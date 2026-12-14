package com.milan.music.data.media

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.milan.music.data.model.Track
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

private val Context.libraryCacheStore: DataStore<Preferences> by
    preferencesDataStore(
        name = "milan_library_cache",
        // Read failures already degrade to an empty list, but without this the broken
        // file survives and `save()` can never rebuild it: every launch would rescan
        // the whole provider and every write would fail, forever.
        corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
    )

/**
 * Persists the last scanned library so app launches do not hit MediaStore.
 *
 * ## Why the rows moved out of DataStore
 *
 * The rows used to live as one JSON string inside a Preferences DataStore. At 5 000
 * tracks that is a ~1 MB string: every launch paid a JSON tokenizer plus ~130 000
 * short-lived strings before the first frame, and every scan re-encoded it. The
 * payload now lives in a fixed-layout binary file ([LibraryCacheCodec]) and the
 * DataStore holds only the watermark, a revision and — until the first launch after
 * an upgrade — the legacy JSON for migration. A DataStore read is now a few hundred
 * bytes instead of a megabyte, and decoding a snapshot is a single byte-array read
 * plus five strings per row.
 *
 * ## Atomicity across two files
 *
 * The binary file is written to a temp file, fsynced and renamed before the DataStore
 * revision is committed. That order has one failure mode and it is the recoverable one:
 * a crash in between leaves a file whose revision is ahead of the store. [snapshot]
 * recognizes that as an uncommitted write, adopts the complete file and commits its
 * revision, so the rows survive without a rescan. The reverse order — commit the stamp
 * first — could pair a current stamp with yesterday's rows and skip the scan that would
 * have noticed.
 *
 * The legacy JSON key is deleted in the same edit that publishes the revision, so a
 * migrated install stops carrying two copies of the library.
 */
class LibraryCacheStore(private val context: Context) {

    private val tracksKey = stringPreferencesKey("tracks")
    private val generationKey = longPreferencesKey("index_generation")
    private val countKey = longPreferencesKey("index_count")
    private val newestKey = longPreferencesKey("index_newest")
    private val revisionKey = longPreferencesKey("snapshot_revision")
    private val json = Json { ignoreUnknownKeys = true }
    private val legacySerializer = ListSerializer(CacheRow.serializer())

    /** The binary payload. Internal storage, so it survives cache eviction. */
    private val cacheFile = File(context.filesDir, "library_snapshot.bin")

    /** Rows and watermark exactly as they stood in a single read. */
    data class Snapshot(val tracks: List<Track>, val stamp: IndexStamp?)

    suspend fun load(): List<Track> = snapshot().tracks

    /**
     * Rows and watermark from one read, so the "rescan or not" decision cannot straddle
     * a concurrent [save].
     *
     * The watermark is read first: after migration the Preferences file no longer
     * contains the library, so this is a small read followed by one binary file read.
     * A file whose revision is ahead of the store is adopted (the file is written first,
     * so this can only be a failed stamp edit), not mistaken for a half-written cache.
     */
    suspend fun snapshot(): Snapshot = withContext(Dispatchers.Default) {
        val stored = preferences()
        val stamp = stored.stamp()
        val revision = stored[revisionKey]

        val decoded = readCacheFile()?.let(LibraryCacheCodec::decode)
        if (decoded != null) {
            val storedRevision = revision
            if (storedRevision == decoded.revision) {
                return@withContext Snapshot(decoded.rows.map { it.toTrack() }, stamp)
            }
            // A binary file whose revision is ahead of the store can only be a write
            // whose stamp edit failed: the file is written first. Adopt it instead of
            // letting the older legacy JSON win — that would silently replace a complete
            // scan with pre-upgrade rows.
            if (storedRevision == null || decoded.revision > storedRevision) {
                commitRevision(decoded.revision)
                return@withContext Snapshot(decoded.rows.map { it.toTrack() }, stamp)
            }
            Log.w(TAG, "snapshot ${decoded.revision} is older than stored $storedRevision")
            return@withContext Snapshot(tracks = emptyList(), stamp = stamp)
        }

        // A committed revision with no readable file cannot be repaired from the
        // legacy key: that key belongs to an older generation. Force a scan.
        if (revision != null) {
            Log.w(TAG, "snapshot missing after a committed revision; forcing a scan")
            return@withContext Snapshot(tracks = emptyList(), stamp = stamp)
        }

        // First launch after the binary format shipped. Decode the old key, publish it
        // in the new format, and keep going even if the migration write fails: the rows
        // in hand are valid, and the next scan will retry the write.
        val legacyRows = stored[tracksKey]?.let(::decodeLegacy).orEmpty()
        if (legacyRows.isNotEmpty()) {
            migrateLegacy(legacyRows, revision)
            return@withContext Snapshot(legacyRows.map { it.toTrack() }, stamp)
        }

        Snapshot(tracks = emptyList(), stamp = stamp)
    }

    /**
     * Writes the snapshot and the watermark in one logical step.
     *
     * The binary file has to land first. A failed file write leaves the previous
     * snapshot authoritative; a failed Preferences write leaves the new file with a
     * revision ahead of the store, which [snapshot] adopts and commits on the next
     * launch. Neither case can make the app skip a needed scan or lose the rows.
     */
    suspend fun save(tracks: List<Track>, stamp: IndexStamp) = withContext(Dispatchers.Default) {
        val revision = nextRevision(preferences()[revisionKey] ?: -1L)
        val bytes = LibraryCacheCodec.encode(revision, tracks.map { it.toRow() })
        if (!writeCacheFile(bytes)) return@withContext

        try {
            context.libraryCacheStore.edit { preferences ->
                preferences[revisionKey] = revision
                val generation = stamp.generation
                if (generation != null) {
                    preferences[generationKey] = generation
                } else {
                    preferences.remove(generationKey)
                }
                preferences[countKey] = stamp.count
                preferences[newestKey] = stamp.newestModified
                // Migration is complete: stop carrying a second copy of the library.
                preferences.remove(tracksKey)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "snapshot stamp write failed; next launch adopts the file", e)
        }
    }

    private suspend fun migrateLegacy(rows: List<CacheRow>, currentRevision: Long?) {
        val revision = nextRevision(currentRevision ?: -1L)
        if (!writeCacheFile(LibraryCacheCodec.encode(revision, rows))) return
        try {
            context.libraryCacheStore.edit { preferences ->
                preferences[revisionKey] = revision
                preferences.remove(tracksKey)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The file is ahead of the store, so the next launch reads the legacy key
            // again and retries. Nothing is lost; the migration just costs one more read.
            Log.w(TAG, "legacy cache migrated but its revision was not committed", e)
        }
    }

    /**
     * Publishes a revision that a previous [save] wrote but failed to stamp.
     *
     * The file is complete (CRC-validated before this call); only its pointer in
     * DataStore is missing. Committing the revision keeps the rows instead of forcing
     * a scan, and removes the legacy key in the same edit. Failure is not fatal: the
     * next launch sees the same mismatch and tries again, and the rows stay usable
     * because [snapshot] prefers a complete file over the legacy key.
     */
    private suspend fun commitRevision(revision: Long) {
        try {
            context.libraryCacheStore.edit { preferences ->
                preferences[revisionKey] = revision
                preferences.remove(tracksKey)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "snapshot revision $revision could not be committed", e)
        }
    }

    private fun decodeLegacy(raw: String): List<CacheRow> =
        runCatching { json.decodeFromString(legacySerializer, raw) }
            .onFailure { Log.w(TAG, "cached library payload unreadable; falling back to a scan", it) }
            .getOrDefault(emptyList())

    private fun readCacheFile(): ByteArray? = runCatching {
        if (cacheFile.isFile) cacheFile.readBytes() else null
    }.getOrNull()

    private fun writeCacheFile(bytes: ByteArray): Boolean = runCatching {
        val temp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
        FileOutputStream(temp).use { out ->
            out.write(bytes)
            // A cache that survives a power loss is worth a few milliseconds once per
            // scan. Without the sync, a crash can leave a file whose length is right
            // but whose tail is zeroes — the CRC would reject it, forcing a rescan.
            out.fd.sync()
        }
        moveReplacing(temp, cacheFile)
    }.onFailure {
        Log.w(TAG, "library snapshot write failed; the previous snapshot stays authoritative", it)
    }.isSuccess

    private fun moveReplacing(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /**
     * Monotonic revision: wall clock normally, a counter when the clock moves backwards.
     *
     * The value only has to differ between two snapshots. Equality is what pairs the
     * file with its stamp, so a reused value after an NTP correction would let an old
     * file validate against a new stamp.
     */
    private fun nextRevision(previous: Long): Long {
        val now = System.currentTimeMillis()
        return if (now > previous) now else previous + 1
    }

    private fun Preferences.stamp(): IndexStamp? {
        if (!contains(generationKey) && !contains(countKey)) return null
        return IndexStamp(
            generation = this[generationKey],
            count = this[countKey] ?: -1L,
            newestModified = this[newestKey] ?: -1L,
        )
    }

    private suspend fun preferences(): Preferences = context.libraryCacheStore.data
        .catch { throwable ->
            if (throwable is IOException) emit(emptyPreferences()) else throw throwable
        }
        .first()

    private fun CacheRow.toTrack(): Track = Track(
        id = id,
        uri = uri.toUri(),
        title = title,
        artist = artist,
        album = album,
        albumId = albumId,
        duration = duration,
        sizeBytes = sizeBytes,
        year = year,
        trackNumber = trackNumber,
        dateAdded = dateAdded,
        dateModified = dateModified,
        albumArtist = albumArtist,
    )

    private fun Track.toRow(): CacheRow = CacheRow(
        id = id,
        uri = uri.toString(),
        title = title,
        artist = artist,
        album = album,
        albumId = albumId,
        duration = duration,
        sizeBytes = sizeBytes,
        year = year,
        trackNumber = trackNumber,
        dateAdded = dateAdded,
        dateModified = dateModified,
        albumArtist = albumArtist,
    )

    private companion object {
        const val TAG = "LibraryCache"
    }
}

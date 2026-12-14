package com.milan.music.data.media

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlinx.serialization.Serializable

/**
 * One row of the persisted library snapshot, with `Uri` kept as a string so the codec
 * stays a plain JVM class (no Android types, no serialization plugin).
 */
@Serializable
internal data class CacheRow(
    val id: Long = 0L,
    val uri: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumId: Long = 0L,
    val duration: Long = 0L,
    val sizeBytes: Long = 0L,
    val year: Int = 0,
    val trackNumber: Int = 0,
    val dateAdded: Long = 0L,
    val dateModified: Long = 0L,
    val albumArtist: String = "",
)

internal class DecodedCache(
    val revision: Long,
    val rows: List<CacheRow>,
)

/**
 * Compact binary format for the library cache.
 *
 * Why not JSON: the previous store put a ~1 MB JSON string inside a Preferences
 * DataStore. Every launch parsed it on the way to the first frame and every scan
 * re-encoded it. `kotlinx.serialization` is a fine general-purpose format, but here it
 * allocates a tokenizer, a char buffer and one string per key and value — roughly
 * 130 000 short-lived objects for a 5 000-track library — to reconstruct 13 columns
 * whose types never change. A fixed-layout binary row reads the same primitives
 * straight out of one byte array and allocates only the five strings that actually
 * belong to a [CacheRow].
 *
 * Layout (big-endian, 24-byte header):
 *
 * ```
 * magic: int      "MLC1"
 * version: int    1
 * revision: long  monotonic snapshot id, paired with the DataStore stamp
 * crc32: int      over the payload
 * count: int      row count
 * payload         count × row
 * ```
 *
 * A row is `long id`, five length-prefixed UTF-8 strings (uri, title, artist, album,
 * albumArtist), then `long albumId`, `long duration`, `long sizeBytes`, `int year`,
 * `int trackNumber`, `long dateAdded`, `long dateModified`.
 *
 * The CRC is not ceremony: the file lives beside the DataStore rather than inside it,
 * so DataStore's corruption handler cannot see it. A truncated write or a bad sector
 * must decode as "no cache" (and trigger a rescan), never as a half library.
 */
internal object LibraryCacheCodec {

    private const val MAGIC = 0x4D4C4331 // "MLC1"
    private const val VERSION = 1
    private const val HEADER_BYTES = 24
    private const val MAX_ROWS = 1_000_000
    private const val MAX_STRING_BYTES = 1 shl 20

    /** Smallest possible row: five zero-length strings plus all fixed-width fields. */
    private const val MIN_ROW_BYTES = 8 + 5 * 4 + 8 + 8 + 8 + 4 + 4 + 8 + 8

    fun encode(revision: Long, rows: List<CacheRow>): ByteArray {
        val payload = ByteArrayOutputStream((rows.size * 96).coerceAtMost(16 shl 20))
        DataOutputStream(payload).use { out ->
            for (row in rows) {
                out.writeLong(row.id)
                out.writeString(row.uri)
                out.writeString(row.title)
                out.writeString(row.artist)
                out.writeString(row.album)
                out.writeString(row.albumArtist)
                out.writeLong(row.albumId)
                out.writeLong(row.duration)
                out.writeLong(row.sizeBytes)
                out.writeInt(row.year)
                out.writeInt(row.trackNumber)
                out.writeLong(row.dateAdded)
                out.writeLong(row.dateModified)
            }
        }
        val body = payload.toByteArray()
        val checksum = CRC32().apply { update(body) }.value.toInt()

        return ByteArrayOutputStream(body.size + HEADER_BYTES).also { sink ->
            DataOutputStream(sink).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(VERSION)
                out.writeLong(revision)
                out.writeInt(checksum)
                out.writeInt(rows.size)
                out.write(body)
            }
        }.toByteArray()
    }

    fun decode(bytes: ByteArray): DecodedCache? {
        if (bytes.size < HEADER_BYTES) return null
        return try {
            val header = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            if (header.int != MAGIC || header.int != VERSION) return null
            val revision = header.long
            val expectedChecksum = header.int
            val count = header.int
            if (count < 0 || count > MAX_ROWS) return null

            val payloadBytes = bytes.size - HEADER_BYTES
            if (count > payloadBytes / MIN_ROW_BYTES) return null
            val checksum = CRC32()
                .apply { update(bytes, HEADER_BYTES, payloadBytes) }
                .value
                .toInt()
            if (checksum != expectedChecksum) return null

            val reader = RowReader(bytes)
            val rows = ArrayList<CacheRow>(count)
            repeat(count) {
                rows += CacheRow(
                    id = reader.long(),
                    uri = reader.string(),
                    title = reader.string(),
                    artist = reader.string(),
                    album = reader.string(),
                    albumArtist = reader.string(),
                    albumId = reader.long(),
                    duration = reader.long(),
                    sizeBytes = reader.long(),
                    year = reader.int(),
                    trackNumber = reader.int(),
                    dateAdded = reader.long(),
                    dateModified = reader.long(),
                )
            }
            if (reader.remaining != 0) return null
            DecodedCache(revision = revision, rows = rows)
        } catch (e: RuntimeException) {
            // BufferUnderflowException, IllegalArgumentException from the length checks,
            // or a UTF-8 failure in a corrupt row: all mean "this file is not a snapshot".
            null
        }
    }

    private fun DataOutputStream.writeString(value: String) {
        val encoded = value.toByteArray(Charsets.UTF_8)
        writeInt(encoded.size)
        write(encoded)
    }

    private class RowReader(private val bytes: ByteArray) {
        private val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).apply {
            position(HEADER_BYTES)
        }

        val remaining: Int get() = buffer.remaining()

        fun int(): Int = buffer.int

        fun long(): Long = buffer.long

        fun string(): String {
            val length = buffer.int
            require(length in 0..MAX_STRING_BYTES && length <= buffer.remaining()) {
                "invalid string length $length"
            }
            val start = buffer.position()
            val value = String(bytes, start, length, Charsets.UTF_8)
            buffer.position(start + length)
            return value
        }
    }
}

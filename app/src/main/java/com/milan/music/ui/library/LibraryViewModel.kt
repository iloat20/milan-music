package com.milan.music.ui.library

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.milan.music.data.media.LibraryCacheStore
import com.milan.music.data.media.LibraryRevision
import com.milan.music.data.media.MediaStoreRepository
import com.milan.music.data.media.SCAN_DEFER_TIMEOUT_MS
import com.milan.music.data.media.ScanMode
import com.milan.music.data.media.scanPlanFor
import com.milan.music.data.model.SortMode
import com.milan.music.data.model.Track
import com.milan.music.data.prefs.SettingsStore
import com.milan.music.data.userdata.UserData
import com.milan.music.data.userdata.UserDataStore
import com.milan.music.di.AppContainer
import com.milan.music.play.PlaybackStartGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class LibraryUiState(
    val tracks: List<Track> = emptyList(),
    val favorites: List<Track> = emptyList(),
    val sortMode: SortMode = SortMode.TITLE,
    val loading: Boolean = true,
)

/** Intermediate carrier so user-data changes never re-enter the sort pipeline. */
private data class SortedLibrary(
    val tracks: List<Track> = emptyList(),
    val sortMode: SortMode = SortMode.TITLE,
)

/**
 * A track with its lowercase search/sort keys materialised once.
 *
 * The previous implementation called `lowercase()` inside the comparator, which TimSort
 * invokes O(n log n) times, and `contains(ignoreCase = true)` folded case again on
 * every character of every field for every keystroke. At 5 000 tracks that is hundreds
 * of thousands of throwaway strings per query. Keys are now computed once per library
 * change; filtering and sorting only read them.
 */
private class IndexedTrack(
    val track: Track,
    val titleKey: String,
    val artistKey: String,
    val albumKey: String,
) {
    val id: Long get() = track.id

    /**
     * One field scan instead of three. NUL cannot be typed into the search box, so a
     * needle can never span the separator and match across two fields.
     */
    val searchKey: String = titleKey + '\u0000' + artistKey + '\u0000' + albumKey
}

private fun indexOf(tracks: List<Track>): List<IndexedTrack> = tracks.map { track ->
    IndexedTrack(
        track = track,
        titleKey = track.title.lowercase(),
        artistKey = track.artist.lowercase(),
        albumKey = track.album.lowercase(),
    )
}

/** Sentinel that sorts missing fields last without depending on the UI language. */
private const val LastSortKey = "\uFFFF"

private fun String.orLast(): String = if (isBlank()) LastSortKey else this

private val TitleOrder: Comparator<IndexedTrack> =
    compareBy { it.titleKey.orLast() }

/**
 * Artist order subsumes the old "sort by title, then by artist" pair.
 *
 * Two stable sorts produced artist-major/title-minor; one comparator gives the same
 * order and walks the list once instead of twice.
 */
private val ArtistOrder: Comparator<IndexedTrack> =
    compareBy<IndexedTrack> { it.artistKey.orLast() }
        .thenBy { it.titleKey.orLast() }

/** Album order subsumes "sort by track number, then by album". */
private val AlbumOrder: Comparator<IndexedTrack> =
    compareBy<IndexedTrack> { it.albumKey.orLast() }
        .thenBy { it.track.trackNumber }

private val DateOrder: Comparator<IndexedTrack> =
    compareByDescending { it.track.dateAdded }

private val DurationOrder: Comparator<IndexedTrack> =
    compareByDescending { it.track.duration }

/**
 * The library and its precomputed keys, published as one immutable value.
 *
 * The active sort order is materialised once; other modes are built on the (rare)
 * sort-mode change. A query filters an already-ordered list, which preserves order,
 * so the keystroke path does no sorting at all. The old pipeline sorted the whole
 * library on every debounced query and materialised lowercase keys inside the
 * comparator.
 */
private class LibraryIndex(
    val tracks: List<Track> = emptyList(),
    private val entries: List<IndexedTrack> = emptyList(),
    initialMode: SortMode = SortMode.TITLE,
) {
    private val orders = HashMap<SortMode, List<IndexedTrack>>(2)

    init {
        if (entries.isNotEmpty()) {
            orders[initialMode] = entries.sortedWith(comparatorFor(initialMode))
        }
    }

    fun ordered(mode: SortMode): List<IndexedTrack> =
        orders.getOrPut(mode) { entries.sortedWith(comparatorFor(mode)) }

    companion object {
        fun of(tracks: List<Track>, initialMode: SortMode): LibraryIndex =
            if (tracks.isEmpty()) {
                LibraryIndex()
            } else {
                LibraryIndex(tracks = tracks, entries = indexOf(tracks), initialMode = initialMode)
            }
    }
}

private fun comparatorFor(mode: SortMode): Comparator<IndexedTrack> = when (mode) {
    SortMode.TITLE -> TitleOrder
    SortMode.ARTIST -> ArtistOrder
    SortMode.ALBUM -> AlbumOrder
    SortMode.DATE_ADDED -> DateOrder
    SortMode.DURATION -> DurationOrder
}

class LibraryViewModel(
    private val mediaStore: MediaStoreRepository,
    private val libraryCache: LibraryCacheStore,
    private val userData: UserDataStore,
    private val settings: SettingsStore,
    private val libraryRevision: LibraryRevision,
    private val playbackStartGate: PlaybackStartGate,
) : ViewModel() {

    private val library = MutableStateFlow(LibraryIndex())
    private val queryInput = MutableStateFlow("")
    private val loading = MutableStateFlow(true)
    private var cacheLoaded = false

    /** The scan currently in flight, if any. See [launchScan] for why it exists. */
    private var scanJob: Job? = null

    /** A refresh arrived while a scan was running; run it once that scan finishes. */
    private var pendingRefresh = false

    /** Immediate text, used by the search field so typing never feels laggy. */
    val query: StateFlow<String> = queryInput.asStateFlow()

    /**
     * Filtering runs off the debounced value: without it every keystroke would
     * re-filter and re-sort the whole library.
     */
    @OptIn(FlowPreview::class)
    private val debouncedQuery: StateFlow<String> = queryInput
        .debounce(QUERY_DEBOUNCE_MS)
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    private val userDataFlow = userData.data
        .stateIn(viewModelScope, SharingStarted.Eagerly, UserData())

    private val sortModeFlow = settings.sortMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, SortMode.TITLE)

    /**
     * Filter + sort pipeline, isolated from user data.
     *
     * Toggling a favorite only changes [userDataFlow]; keeping the sort in its own
     * flow means a like tap re-runs a single O(n) favorite filter instead of the
     * full filter-and-sort over the whole library.
     */
    private val sortedLibrary: StateFlow<SortedLibrary> = combine(
        library,
        debouncedQuery,
        sortModeFlow,
    ) { index, currentQuery, sort ->
        // Fold the needle once. `contains(ignoreCase = true)` used to fold every
        // character of every field on every comparison; the fields are already folded.
        val needle = currentQuery.lowercase()
        val ordered = index.ordered(sort)
        val filtered = if (needle.isBlank()) {
            ordered
        } else {
            ordered.filter { entry ->
                entry.searchKey.contains(needle)
            }
        }

        // Filtering preserves the order, so no sort runs on the query path.
        SortedLibrary(filtered.map { it.track }, sort)
    }
        // `viewModelScope` runs on Dispatchers.Main: without this, a 5k-track
        // filter + sort would block the UI thread on every keystroke that survives
        // the debounce and on every sort-mode change.
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SortedLibrary())

    val state: StateFlow<LibraryUiState> = combine(
        sortedLibrary,
        userDataFlow,
        loading,
    ) { sorted, user, isLoading ->
        val favoriteIds = user.favorites.toHashSet()
        LibraryUiState(
            tracks = sorted.tracks,
            favorites = sorted.tracks.filter { it.id in favoriteIds },
            sortMode = sorted.sortMode,
            loading = isLoading,
        )
    }
        // Favouriting a track rebuilds a HashSet and re-filters the whole library;
        // keep that off the main thread as well.
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LibraryUiState())

    /**
     * Paints the cached snapshot instantly, then reconciles it against the media
     * index — but only when the index actually changed.
     *
     * The reconciliation used to run on every cold start, so the cache only saved the
     * first frame, not the scan: a 5k-track library paid 200-800 ms of cursor work on
     * each launch even when nothing had been added. Comparing the provider's
     * generation counter makes the common case (nothing changed) cost one binder
     * call.
     */
    fun ensureLoaded() {
        if (cacheLoaded) return
        launchScan {
            // Rows and watermark from a single read: two separate reads can straddle a
            // concurrent save, which would pair the rows of one generation with the
            // watermark of another.
            val snapshot = libraryCache.snapshot()
            val cached = snapshot.tracks

            // Publish the cached rows before the generation call. They are already in
            // memory and identical to what the UI would show after a matching stamp;
            // waiting for a binder round trip only delays the first content frame.
            if (cached.isNotEmpty()) {
                publishTracks(cached)
                loading.value = false
            }

            // Taken once, before any row is read, then reused for the write below.
            //
            // Two reasons the *pre-read* value is the correct one to store. First
            // cost: a second `stamp()` after the scan is another binder call, and on
            // API 26-29 it degrades to a full-table aggregate, so the old code paid
            // the most expensive query twice. Second, and the actual bug: a stamp
            // taken after the read labels the snapshot with an index state it may
            // not contain. If a track were added while the cursor walked, the stored
            // generation would already include it while `fresh` does not, so the
            // next launch would match and skip — the new track invisible until a
            // manual refresh. Storing the earlier stamp makes that launch rescan
            // instead, which heals in one pass.
            val stamp = mediaStore.stamp()

            if (cached.isNotEmpty()) {
                // The stamp is written in the same commit as the rows, so a match
                // means the snapshot still describes what the provider has indexed.
                val stored = snapshot.stamp
                if (stamp.sameAs(stored)) {
                    Log.i(TAG, "library unchanged (${stored?.describe()}), rescan skipped")
                    return@launchScan
                }
            }

            // The cached rows are already on screen, so what follows is invisible work
            // that would otherwise open a second stream of binder and flash traffic
            // while the first track is still filling its buffer. [ScanPlan] decides how
            // far it steps back; with no cache it does not step back at all, because
            // then the scan *is* the first paint.
            val plan = scanPlanFor(hasCachedRows = cached.isNotEmpty())
            if (plan.waitForPlayback) {
                val audible = playbackStartGate.awaitAudible(SCAN_DEFER_TIMEOUT_MS)
                Log.i(TAG, "reconcile scan deferred audible=$audible")
            }
            var scan = mediaStore.scanTracks(plan.mode)

            // With no cache there is nothing to compare against: an interrupted cursor
            // and a genuinely empty library both look like zero rows. Retry a couple of
            // times before publishing "empty" and declaring the load finished, otherwise
            // a transient provider answer leaves the app on an empty screen with no
            // automatic way back (ensureLoaded is keyed on the permission grant, which
            // does not change again).
            var attempt = 0
            while (
                cached.isEmpty() &&
                !shouldApplyScan(scan.tracks.size, scan.complete, cached.size) &&
                attempt < EMPTY_SCAN_RETRIES
            ) {
                attempt++
                Log.w(TAG, "first scan incomplete; retrying attempt=$attempt")
                delay(EMPTY_SCAN_RETRY_DELAY_MS)
                scan = mediaStore.scanTracks(plan.mode)
            }

            // Two cases must leave the cached library alone: an interrupted cursor
            // (partial rows) and a transiently empty provider. Both are indistinguishable
            // from a real library change by row count alone; `complete` is what tells
            // them apart. See [shouldApplyScan].
            if (!shouldApplyScan(scan.tracks.size, scan.complete, cached.size)) {
                Log.w(
                    TAG,
                    "rescan incomplete=${!scan.complete} read=${scan.tracks.size} " +
                        "cached=${cached.size}; keeping the cache and retrying next launch",
                )
                loading.value = false
                // Let a later ensureLoaded (permission resume, future caller) try again
                // instead of treating this failed load as final.
                if (cached.isEmpty()) cacheLoaded = false
                return@launchScan
            }

            val fresh = scan.tracks
            // Compare whole rows, not id sets. Re-tagging a file rewrites title,
            // artist and album in place: the ids — and the row count — stay identical,
            // so an id comparison reads "nothing changed" and throws away the very
            // metadata the generation check just sent us here to fetch. Worse, the
            // save below still runs, stamping the *old* rows as current, so the next
            // launch matches and skips too: the change never surfaces without a manual
            // refresh. `Track` is a data class over the same columns the cache
            // serialises, so list equality is exactly "what the user sees differs".
            if (cached != fresh) {
                publishTracks(fresh)
            }
            // Saved even when the rows match: the payload also carries the stamp, and
            // this is what lets the next launch skip the scan. A cache written before
            // the stamp existed has none, so it fails the comparison exactly once and
            // heals here.
            libraryCache.save(fresh, stamp)
            libraryRevision.bump()

            loading.value = false
        }
    }

    /** Forces a fresh MediaStore scan and rewrites the cache. */
    fun refresh() {
        if (scanJob?.isActive == true) {
            pendingRefresh = true
            return
        }
        launchScan { scan() }
    }

    /**
     * Runs [block] as *the* scan for this moment, or drops it if one is already in
     * flight.
     *
     * The dedupe is not cosmetic. `HomeScreen` has two independent triggers for the
     * first library read — the permission callback calls `refresh()`, and the
     * `LaunchedEffect` keyed on the grant calls `ensureLoaded()`. Both fire on the
     * same frame, so the first launch walked the whole MediaStore twice, and the
     * first launch is the one the user waits on.
     */
    private fun launchScan(block: suspend () -> Unit) {
        cacheLoaded = true
        if (scanJob?.isActive == true) return
        scanJob = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Put the flag back: it is set before the work starts, so a throwing
                // read used to leave this device convinced the library was loaded and
                // every later `ensureLoaded()` would no-op until the process died.
                cacheLoaded = false
                loading.value = false
                Log.w(TAG, "library scan failed; the next request retries", e)
            } finally {
                scanJob = null
                // A refresh requested while this scan ran was dropped by the dedupe.
                // Run it now: the toast already told the user a rescan was happening,
                // and an import made after the scan started would otherwise stay
                // invisible until they tapped again.
                if (pendingRefresh) {
                    pendingRefresh = false
                    refresh()
                }
            }
        }
    }

    /**
     * Publishes rows and their keys as one value, with the folding off the main thread.
     *
     * `lowercase()` has to walk all three fields of every row; doing that on the UI
     * thread is the one part of this pipeline that cannot be hidden behind the 180 ms
     * query debounce.
     */
    private suspend fun publishTracks(tracks: List<Track>) {
        if (tracks.isEmpty()) {
            library.value = LibraryIndex()
            return
        }
        // Fold keys and materialise the active order once, off the main thread. This is
        // the only place a query's order is built; a keystroke just filters it.
        val index = withContext(Dispatchers.Default) {
            LibraryIndex.of(tracks, sortModeFlow.value)
        }
        library.value = index
    }

    private suspend fun scan() {
        loading.value = true
        // Same ordering rule as [ensureLoaded]: stamp before the rows, so a change
        // that lands mid-scan forces the next launch to rescan rather than going
        // unnoticed.
        val stamp = mediaStore.stamp()
        // Always interactive: the user asked for this one and is watching the list, so
        // neither the lower priority nor the wait for playback applies.
        val scan = mediaStore.scanTracks(ScanMode.INTERACTIVE)
        // The explicit-refresh path needs the same guard as [ensureLoaded], and it is
        // the path that runs when the user already believes something is wrong. Neither
        // a partial cursor nor a provider that answers with zero rows while it rebuilds
        // may empty the library *and* stamp that state as current.
        if (!shouldApplyScan(scan.tracks.size, scan.complete, library.value.tracks.size)) {
            Log.w(
                TAG,
                "refresh incomplete=${!scan.complete} read=${scan.tracks.size} " +
                    "cached=${library.value.tracks.size}; keeping the library",
            )
            loading.value = false
            return
        }
        publishTracks(scan.tracks)
        libraryCache.save(scan.tracks, stamp)
        libraryRevision.bump()
        loading.value = false
    }

    fun setQuery(value: String) {
        queryInput.value = value
    }

    fun setSortMode(mode: SortMode) {
        viewModelScope.launch { settings.setSortMode(mode) }
    }

    fun toggleFavorite(trackId: Long) {
        viewModelScope.launch { userData.toggleFavorite(trackId) }
    }

    companion object {
        private const val QUERY_DEBOUNCE_MS = 180L
        private const val EMPTY_SCAN_RETRIES = 2
        private const val EMPTY_SCAN_RETRY_DELAY_MS = 1_200L
        private const val TAG = "LibraryViewModel"

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                LibraryViewModel(
                    container.mediaStore,
                    container.libraryCache,
                    container.userData,
                    container.settings,
                    container.libraryRevision,
                    container.playbackStartGate,
                )
            }
        }
    }
}

/**
 * Whether a scan result may replace the library and its persisted stamp.
 *
 * Two refusals, for two different provider behaviours:
 *
 * - **Incomplete**: the cursor threw after some rows. A partial list looks exactly
 *   like a successful scan to a count check, so it used to be published, persisted
 *   and stamped as current. The missing tracks then stayed invisible until
 *   MediaStore's generation changed again.
 * - **Complete but empty while a cache exists**: MediaProvider answers with zero
 *   rows while it restarts or rebuilds its index, indistinguishable from an emptied
 *   library at this level. Stamping that emptiness as current would also stop the
 *   next launch from healing it.
 *
 * An actually empty library (nothing cached, nothing returned) is still applied, so
 * a fresh install and a deliberately emptied device both settle on "no music".
 *
 * Kept as a free function so the decision is unit-testable without Android: the
 * `LibraryViewModel` around it needs DataStore, a ContentResolver and a main looper.
 */
internal fun shouldApplyScan(
    scannedCount: Int,
    complete: Boolean,
    cachedCount: Int,
): Boolean = complete && (scannedCount > 0 || cachedCount == 0)

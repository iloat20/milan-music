package com.milan.music.play

import android.app.PendingIntent
import android.content.ComponentCallbacks2
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.milan.music.MainActivity
import com.milan.music.MilanMusicApp
import com.milan.music.R
import com.milan.music.data.model.Track
import com.milan.music.di.AppContainer
import com.milan.music.diag.AudioPipeline
import com.milan.music.diag.SessionTrace
import com.milan.music.diag.classifyPlaybackFailure
import com.milan.music.diag.stuckDetailOf
import com.milan.music.ui.text.albumArtistText
import com.milan.music.ui.text.albumText
import com.milan.music.ui.text.artistText
import com.milan.music.ui.text.titleText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 进程级播放器的系统集成外壳：前台保活、通知栏、锁屏、蓝牙、Android Auto。
 *
 * 播放器本身不在这里，它归 [PlaybackEngine]（进程），所以服务起不来只丢通知，
 * 不会丢声音。服务仍然要存在，因为系统控件与后台保活都必须挂在一个前台服务上。
 *
 * Opted into `@UnstableApi` at class level: this service configures ExoPlayer
 * internals (`setPreloadConfiguration`, `DefaultAllocator`, the renderers factory),
 * so every such reference here is deliberate. Member-level `@OptIn` was tried first
 * and does not satisfy lint's UnsafeOptInUsageError check for a private property.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {

    private var mediaSession: MediaLibrarySession? = null
    private var artworkLoader: ArtworkBitmapLoader? = null
    private var libraryTree: LibraryTree? = null

    /**
     * onCreate 建好的播放器，独立留一个引用。
     *
     * [mediaSession] 是它唯一的持有者，而 `onGetSession` 要把"会话是否还在"这件事
     * 说清楚 —— 会话没了的时候必须还能判断播放器在不在，否则只剩一句"拒绝连接"。
     */
    private var playerRef: ExoPlayer? = null

    /**
     * Favourite ids as last read from `UserDataStore`, and the heart state last published
     * to the system media controls.
     *
     * Cached instead of read per transition: a track change runs on the application looper
     * (the frame the user is waiting on) and must not wait for a DataStore read. `null`
     * means "nothing published yet", which forces the first publish.
     */
    private var favoriteIds: Set<Long> = emptySet()
    private var favoriteButtonState: Boolean? = null

    /**
     * Owns the snapshot ticker and the asynchronous library callbacks.
     *
     * Main.immediate because every `Player` call the snapshot code makes has to run on
     * the application looper; the DataStore writes inside [PlaybackSnapshotStore] switch
     * to IO themselves.
     *
     * The handler is a last line of defence. Playback must not be killed because a tag
     * or a cache write failed on a background coroutine; individual writes that can be
     * recovered already catch their own failures.
     */
    private val serviceScope = CoroutineScope(
        SupervisorJob() +
            Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, throwable ->
                Log.e(TAG, "service coroutine failed", throwable)
            },
    )
    private var positionJob: Job? = null

    private val container: AppContainer?
        get() = (application as? MilanMusicApp)?.container

    private val snapshotStore: PlaybackSnapshotStore?
        get() = container?.playbackSnapshot

    /**
     * 挂在播放器上的快照/增益/收藏监听器。
     *
     * 播放器是进程级的，比服务活得久：不摘掉的话，每起一次服务就多挂一份回调，
     * 快照写入、ReplayGain 计算与收藏推送会被重复执行。
     */
    private var attachedListener: Player.Listener? = null

    /**
     * 换曲/起播到真正出声的采样器。
     *
     * 起点由 [TrackStartProbe] 决定，而不是每次转场无条件打点；暂停快照的准备
     * 不算启动，见该类的 KDoc。
     */
    private val trackStartProbe = TrackStartProbe()

    /**
     * Decides whether a snapshot write has to carry the id list.
     *
     * Lives next to [trackStartProbe] because both exist for the same reason: the
     * player events are frequent enough that the naive implementation is measurable.
     * See [QueueSnapshotPolicy].
     */
    private val queueSnapshotPolicy = QueueSnapshotPolicy()

    /**
     * Resolves the playing track's ReplayGain, lazily and off the main thread.
     *
     * Created in `onCreate` rather than per transition so the cache survives a skip
     * back to a track that was already measured.
     */
    private var replayGainReader: ReplayGainReader? = null

    /**
     * Identifies the transition that owns the gain ramp.
     *
     * Bumped on every [Player.Listener.onMediaItemTransition], not when the replacement
     * gain is known: a ramp already in flight must stop as soon as the track changes,
     * including when the new track cannot be resolved at all and nothing else would
     * invalidate it. A late ramp that kept writing would leave the new track at the old
     * track's level until the next skip.
     */
    private var replayGainGeneration = 0

    /**
     * Serialises queue metadata resolution so command order survives the thread hop.
     *
     * Media3 applies the future returned by `onAddMediaItems` on the *completion* order,
     * not on the call order. Two queues resolved concurrently could therefore let an
     * `addMediaItems` land before the `setMediaItems` it was issued after, and the add
     * would be replaced by the full queue. Coroutines launched on the main thread start
     * in call order and this mutex is FIFO, so holding it until the future completes
     * restores the ordering the old synchronous version had.
     */
    private val queueMetadataLock = Mutex()

    /**
     * Queue metadata, resolved on demand instead of shipped with every item.
     *
     * [PlayerController.playQueue] hands the session bare `mediaId` + `uri` items.
     * Attaching a `MediaMetadata` to all of them meant building one per track in the
     * library — three strings and a `Uri` each — for every item the session never
     * displays, on the thread the user tapped on, and then writing it into a Parcel.
     * Only the current and the preloaded item are ever read back.
     *
     * `onSetMediaItems` is deliberately not overridden: media3's default implementation
     * resolves through this method, so one override covers `setMediaItems` and
     * `addMediaItems` alike.
     *
     * A miss returns the item unchanged instead of failing: the queue and the index
     * are written together in `playQueue`, but a session restored by the platform
     * after process death can legitimately hold items the index no longer knows. The
     * player then plays them without title/artist rather than rejecting the whole
     * `setMediaItems` call.
     */
    private val sessionCallback = object : MediaLibrarySession.Callback {
        /**
         * Grants the favourite command on top of media3's own sets.
         *
         * The default implementation hands a trusted controller
         * `DEFAULT_SESSION_AND_LIBRARY_COMMANDS`, which contains only predefined commands.
         * A custom command is sendable only if it is in the available set, so the favourite
         * button would come back disabled (media3 flips `enabled` off rather than throwing)
         * without this. The base set is reused verbatim instead of rebuilt: it is what carries
         * the library commands the browse tree needs.
         */
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            // 这个回调是整条链路的门：它一抛，绑定事务就失败，控制器永远装不上，
            // 界面上就是"曲库在、播放器不在"（迷你播放器只在 queueSize > 0 时组合），
            // 而且没有任何自愈路径。收藏按钮只是附加项，不值得拿会话去换 —— 默认
            // 结果永远是兜底。
            //
            // 两行取证：进没进来（说明服务端确实把会话交出去了），以及结果是不是
            // 被接受。media3 在 `isAccepted == false` 和 onConnect 抛异常两种情况下
            // 给客户端的是同一句 "Session rejected"，不记这一行分不出来。
            SessionTrace.record(
                this@PlaybackService,
                "onConnect pkg=${controller.packageName} trusted=${controller.isTrusted}",
            )
            return try {
                acceptedWithFavoriteButton(session, controller).also { result ->
                    SessionTrace.record(
                        this@PlaybackService,
                        "onConnect accepted=${result.isAccepted}",
                    )
                }
            } catch (error: Exception) {
                SessionTrace.record(
                    this@PlaybackService,
                    "onConnect failed ${error.javaClass.simpleName}: ${error.message}",
                )
                Log.w(TAG, "onConnect: falling back to the default connection result", error)
                MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller).build()
            }
        }

        /**
         * The default result plus the custom favourite command.
         *
         * A custom command is sendable only when it is in the available set, so without
         * the extra entry the system panel's heart would come back disabled.
         */
        private fun acceptedWithFavoriteButton(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val trusted = controller.isTrusted
            val baseCommands = if (trusted) {
                MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
            } else {
                MediaSession.ConnectionResult.DEFAULT_UNTRUSTED_SESSION_AND_LIBRARY_COMMANDS
            }
            val playerCommands = if (trusted) {
                MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
            } else {
                MediaSession.ConnectionResult.DEFAULT_UNTRUSTED_PLAYER_COMMANDS
            }
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                .setAvailableSessionCommands(baseCommands.buildUpon().add(FAVORITE_COMMAND).build())
                .setAvailablePlayerCommands(playerCommands)
                .build()
        }

        /**
         * Toggles the favourite flag of the playing track from the system media controls.
         *
         * The state lives in [UserDataStore], not in the session: the button's own icon is
         * re-published from the DataStore flow (see [publishFavoriteButton]), so this handler
         * does not wait for the write. The DataStore write is the same one the in-app heart
         * uses, and [UserDataStore] already logs and swallows disk failures — a tap must not
         * fail a binder transaction.
         */
        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.commandCode != FAVORITE_COMMAND.commandCode) {
                // SessionError, not SessionResult.RESULT_ERROR_*: lint's WrongConstant
                // allowlist is written against the former, and they carry the same values.
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
            val trackId = session.player.currentMediaItem?.mediaId?.toLongOrNull()
            val store = container?.userData
            if (trackId == null || store == null) {
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
            }
            serviceScope.launch { store.toggleFavorite(trackId) }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<List<MediaItem>> {
            // For an in-app `playQueue` this list is the whole library: media3's default
            // `onSetMediaItems` forwards every item it was given, so the work below is
            // O(n), not O(1). Running it inside this callback means running it on the
            // application looper, which is the thread composing the frame the user is
            // waiting on. Dispatch it instead; the session still waits for the future,
            // and [queueMetadataLock] keeps concurrent resolutions in call order.
            val future = SettableFuture.create<List<MediaItem>>()
            serviceScope.launch {
                // 解析必须有上限。`setMediaItems` 要等这个 future 才把队列落进会话，
                // 一旦它悬住，界面上就是"点歌没反应、播放器也没有"（queueSize 恒为 0），
                // 而且没有任何超时能把它救回来。超时就退回未补全元数据的原始条目：
                // 播放照常，只是通知栏少了专辑信息。
                val resolved = try {
                    withTimeoutOrNull(QUEUE_METADATA_TIMEOUT_MS) {
                        queueMetadataLock.withLock {
                            val startedAtMs = SystemClock.elapsedRealtime()
                            val items = try {
                                withContext(Dispatchers.Default) { resolveQueueMetadata(mediaItems) }
                            } catch (e: CancellationException) {
                                // 让 withTimeoutOrNull 看得见这次取消，别当成解析结果。
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "queue metadata resolution failed", e)
                                mediaItems
                            }
                            Log.i(
                                TAG,
                                "queue metadata resolved ${mediaItems.size} items " +
                                    "in ${SystemClock.elapsedRealtime() - startedAtMs} ms",
                            )
                            items
                        }
                    }
                } catch (e: CancellationException) {
                    // 服务在解析途中被销毁：future 也要补完，调用方不能悬着。
                    mediaItems
                }
                if (resolved == null) {
                    Log.w(
                        TAG,
                        "queue metadata resolution timed out after " +
                            "${QUEUE_METADATA_TIMEOUT_MS}ms; queueing unresolved items",
                    )
                }
                future.set(resolved ?: mediaItems)
            }
            return future
        }

        /**
         * Restores the persisted queue when the platform asks for it.
         *
         * Two callers, two shapes. `isForPlayback == false` builds the "recent media"
         * entry at boot: one item, complete metadata, complete as fast as possible.
         * `isForPlayback == true` is the actual resume (media key, Bluetooth, system
         * UI): a window around the current item, because the returned items bypass
         * `onAddMediaItems` and must carry their own metadata, and because building
         * 5 000 metadata objects at once is the cost `PlaybackTrackIndex` exists to
         * avoid. The window truncates the queue by design; the alternative — all ids
         * with metadata only around the current item — is a P1 experiment.
         */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            serviceScope.launch {
                val result = try {
                    buildResumption(mediaSession, isForPlayback)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "playback resumption failed", e)
                    EMPTY_RESUMPTION
                }
                future.set(result)
            }
            return future
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: MediaLibraryService.LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val tree = libraryTree
                ?: return Futures.immediateFuture(
                    LibraryResult.ofError(SessionError.ERROR_INVALID_STATE),
                )
            return Futures.immediateFuture(LibraryResult.ofItem(tree.rootItem(), params))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: MediaLibraryService.LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            val tree = libraryTree
            if (tree == null) {
                future.set(LibraryResult.ofError(SessionError.ERROR_INVALID_STATE))
                return future
            }
            serviceScope.launch {
                try {
                    val items = tree.children(parentId, page, pageSize)
                    future.set(
                        if (items == null) {
                            LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                        } else {
                            LibraryResult.ofItemList(items, params)
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "library children failed for $parentId", e)
                    future.set(LibraryResult.ofError(SessionError.ERROR_UNKNOWN))
                }
            }
            return future
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val future = SettableFuture.create<LibraryResult<MediaItem>>()
            val tree = libraryTree
            if (tree == null) {
                future.set(LibraryResult.ofError(SessionError.ERROR_INVALID_STATE))
                return future
            }
            serviceScope.launch {
                try {
                    val item = tree.item(mediaId)
                    future.set(
                        if (item == null) {
                            LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                        } else {
                            LibraryResult.ofItem(item, null)
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "library item failed for $mediaId", e)
                    future.set(LibraryResult.ofError(SessionError.ERROR_UNKNOWN))
                }
            }
            return future
        }
    }

    /**
     * The shared `mediaId` → [Track] map, read from the application container.
     *
     * Resolved through a safe cast rather than a hard cast: a service created with a
     * plain [android.app.Application] must still start and play, just without queue
     * metadata.
     */
    private val trackIndex: PlaybackTrackIndex?
        get() = container?.trackIndex

    /** Rebuilds one queue item's metadata from the index entry the controller wrote. */
    private fun MediaItem.withMetadata(track: Track): MediaItem = buildUpon()
        .setMediaMetadata(track.toMediaMetadata(this@PlaybackService))
        .build()

    /**
     * Attaches metadata to every item of a queue, on whatever thread the caller chose.
     *
     * The app's own queue is already in [PlaybackTrackIndex]. Items that came from a
     * library browser are not: the tree built them, and the controller has never seen a
     * `playQueue` call. Seeding the index here is what lets the in-app player screen show
     * the same title/artwork/neighbours.
     *
     * The hit counter is the only evidence that the index lookup works. A miss is
     * otherwise invisible: the items still play, they just show no title, artist or
     * artwork in the notification and lock screen. `0/N` is the signature of a broken
     * same-process assumption (see [PlaybackTrackIndex]).
     */
    private fun resolveQueueMetadata(mediaItems: List<MediaItem>): List<MediaItem> {
        var hits = 0
        val resolved = mediaItems.map { item ->
            val track = trackIndex?.get(item.mediaId)
                ?: libraryTree?.cachedTrack(item.mediaId)
            if (track == null) {
                item
            } else {
                hits++
                trackIndex?.put(track)
                item.withMetadata(track)
            }
        }
        Log.i(TAG, "queue metadata hits=$hits/${mediaItems.size}")
        return resolved
    }

    /**
     * A full item for [onPlaybackResumption], which bypasses `onAddMediaItems`.
     *
     * The queue id and the URI both have to be present: the id is what the UI maps back
     * to a [Track], the URI is what the player actually opens.
     */
    private fun Track.toMediaItemWithMetadata(): MediaItem = MediaItem.Builder()
        .setMediaId(id.toString())
        .setUri(uri)
        .setMediaMetadata(toMediaMetadata(this@PlaybackService))
        .build()

    /**
     * The metadata fallback for a current item whose [Track] is no longer in the index
     * (the platform can hand the session items after process death). The URI comes from
     * `localConfiguration`, so a snapshot can still be written for an item that was
     * queued by another client.
     */
    private fun MediaItem.toSnapshotTrack(): SnapshotTrack? {
        trackIndex?.get(mediaId)?.let { return it.toSnapshotTrack() }
        return toFallbackTrack()?.toSnapshotTrack()
    }

    /**
     * Builds the resumption result, or [EMPTY_RESUMPTION] when there is nothing to
     * resume.
     *
     * Empty is the right "no" value here: Media3 treats an empty list as
     * `RESULT_ERROR_NOT_SUPPORTED` on the recent-item path and as a no-op on the
     * playback path. A failed future would log an error on every cold media button
     * press for a device that has never played anything.
     */
    private suspend fun buildResumption(
        mediaSession: MediaSession,
        isForPlayback: Boolean,
    ): MediaSession.MediaItemsWithStartPosition {
        val store = snapshotStore ?: return EMPTY_RESUMPTION
        val snapshot = store.load() ?: return EMPTY_RESUMPTION
        val currentId = snapshot.trackIds.getOrNull(snapshot.currentIndex)
            ?: return EMPTY_RESUMPTION

        if (!isForPlayback) {
            // The boot-time "recent media" entry only reads the item at startIndex.
            // Prefer the metadata already in the snapshot: the system asks for this
            // during boot, and decoding the whole library cache just to read one title
            // is the exact cost this store exists to avoid. The library is a fallback
            // for a snapshot written before `current` was populated.
            val currentTrack = snapshot.current?.toTrack()
                ?: container?.libraryCache?.load()?.firstOrNull { it.id == currentId }
            val item = currentTrack?.toMediaItemWithMetadata()
                ?: MediaItem.Builder().setMediaId(currentId.toString()).build()
            // The process may have just started: seed the controller's index so the
            // player screen can resolve the item it is about to show.
            currentTrack?.let { trackIndex?.put(it) }
            Log.i(
                TAG,
                "resumption recent id=$currentId positionMs=${snapshot.positionMs}",
            )
            return MediaSession.MediaItemsWithStartPosition(
                listOf(item),
                /* startIndex = */ 0,
                clampedPosition(snapshot.positionMs, currentTrack),
            )
        }

        // Current item ± 100. The window is the deliberate P0 trade-off: 201 metadata
        // objects stay well under the Binder limit. The session now owns the shortened
        // queue, so later snapshots persist that length too; restoring the full queue
        // needs the P1 "all ids + metadata window" shape, not a hidden copy of the old
        // ids. Items that no longer exist in the library are skipped, and startIndex is
        // recomputed rather than carried over from the snapshot.
        val library = container?.libraryCache?.load().orEmpty()
        val byId = library.associateBy { it.id }
        // A loaded library that no longer contains the current track means the file was
        // deleted or moved. Resuming it would start the service only to fail on open;
        // the in-app restore path rejects the same case. An empty cache is different:
        // the process may have been started before the first scan, so the snapshot is
        // the only source available and is allowed to stand in.
        if (library.isNotEmpty() && currentId !in byId) return EMPTY_RESUMPTION
        val currentTrack = byId[currentId] ?: snapshot.current?.toTrack()
        val from = (snapshot.currentIndex - RESUMING_WINDOW).coerceAtLeast(0)
        val to = (snapshot.currentIndex + RESUMING_WINDOW)
            .coerceAtMost(snapshot.trackIds.lastIndex)
        val items = ArrayList<MediaItem>(to - from + 1)
        var startIndex = -1
        for (index in from..to) {
            val id = snapshot.trackIds[index]
            val track = byId[id] ?: if (id == currentId) currentTrack else null
            if (track == null) continue
            // Same reason as the single-item branch: after process death this index
            // is empty, and the resumed queue bypasses onAddMediaItems entirely.
            trackIndex?.put(track)
            if (id == currentId) startIndex = items.size
            items += track.toMediaItemWithMetadata()
        }
        if (startIndex < 0) return EMPTY_RESUMPTION

        // Media3 sets the items only after this future completes; the modes have to be
        // in place before that, or the restored queue starts in the previous order.
        mediaSession.player.shuffleModeEnabled = snapshot.shuffleModeEnabled
        mediaSession.player.repeatMode = snapshot.repeatMode.validRepeatMode()
        Log.i(
            TAG,
            "resumption items=${items.size} startIndex=$startIndex " +
                "positionMs=${snapshot.positionMs} window=$from..$to",
        )
        return MediaSession.MediaItemsWithStartPosition(
            items,
            startIndex,
            clampedPosition(snapshot.positionMs, currentTrack),
        )
    }

    /**
     * Keeps a restored timestamp inside the item it belongs to.
     *
     * The snapshot can outlive the file: re-encoding a track shortens it, and a saved
     * position near the old end would restore already finished. The in-app path clamps
     * in [PlaybackSnapshotStore.restore]; the platform resumption path builds the item
     * list itself and needs the same guard.
     */
    private fun clampedPosition(positionMs: Long, track: Track?): Long {
        val position = positionMs.coerceAtLeast(0L)
        val duration = track?.duration ?: 0L
        return if (duration > 0L) position.coerceAtMost(duration) else position
    }

    /**
     * Writes the queue, the current item and the position as one snapshot.
     *
     * Called from player events, not from the UI's 500 ms progress ticker: the ticker
     * only runs while the player sheet is visible and is ten times faster than the
     * snapshot needs.
     *
     * [scope] is what keeps a track change cheap. `CURSOR` skips the id list entirely —
     * see [QueueSnapshotPolicy] — so skipping through a 1 233-track library no longer
     * re-encodes a 12 KB string and writes two files per track.
     *
     * Runs under [snapshotWriteLock]: see there for why the read-then-write pair has to
     * be atomic.
     */
    private suspend fun persistQueue(
        player: Player,
        scope: QueueSnapshotScope = QueueSnapshotScope.FULL,
    ): Unit = snapshotWriteLock.withLock { persistQueueLocked(player, scope) }

    /**
     * A track change whose scope is decided when the write actually runs.
     *
     * `playQueue` produces a timeline change and a transition back to back. The timeline
     * write is queued first and, because [snapshotWriteLock] is FIFO, lands first; asking
     * [QueueSnapshotPolicy] at callback time would still see the structure dirty and
     * rewrite every id a second time. Asking under the lock sees the acknowledgement and
     * moves only the cursor.
     */
    private suspend fun persistQueueAtTransition(player: Player) =
        snapshotWriteLock.withLock {
            persistQueueLocked(player, queueSnapshotPolicy.scopeForTransition())
        }

    private suspend fun persistQueueLocked(
        player: Player,
        scope: QueueSnapshotScope,
    ) {
        val store = snapshotStore ?: return
        if (scope == QueueSnapshotScope.CURSOR) {
            persistCursor(player, store)
            return
        }
        val count = player.mediaItemCount
        if (count == 0) {
            // A cleared queue must not leave the old ids behind: the next cold start
            // would resurrect a queue the session no longer owns.
            if (saveSnapshotSafely("clear", ::logSnapshotFailure) { store.clear() }) {
                Log.d(TAG, "snapshot cleared (empty queue)")
            }
            return
        }
        // Captured before the player is read: a timeline change that arrives while this
        // write is on IO must keep the structure dirty even after the write succeeds.
        val structureVersion = queueSnapshotPolicy.currentStructureVersion()
        val ids = ArrayList<Long>(count)
        var current = -1
        for (index in 0 until count) {
            val id = player.getMediaItemAt(index).mediaId.toLongOrNull() ?: return
            if (index == player.currentMediaItemIndex) current = ids.size
            ids += id
        }
        if (current < 0) return
        val saved = saveSnapshotSafely("queue", ::logSnapshotFailure) {
            store.saveQueue(
                PlaybackSnapshot(
                    trackIds = ids,
                    currentIndex = current,
                    positionMs = player.currentPosition.coerceAtLeast(0L),
                    shuffleModeEnabled = player.shuffleModeEnabled,
                    repeatMode = player.repeatMode,
                    wasPlaying = player.playWhenReady &&
                        player.playbackState != Player.STATE_ENDED,
                    current = player.currentMediaItem?.toSnapshotTrack(),
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
        }
        if (saved) {
            // Acknowledgement, not attempt: a failed write leaves the structure dirty
            // so the next transition retries the full form.
            queueSnapshotPolicy.onIdsPersisted(structureVersion)
            Log.d(TAG, "snapshot saved tracks=${ids.size} index=$current")
        }
    }

    /**
     * Track change: move the index and the position, leave the id list untouched.
     *
     * Guarded on `mediaItemCount` because `load()` rejects a snapshot with no ids — a
     * cursor on top of an empty queue store would look like a corrupt snapshot rather
     * than a missing one. When that happens the next event is forced to be full.
     *
     * Only called from [persistQueueLocked]: it reads three player values and assumes
     * nothing else writes a snapshot in between.
     */
    private suspend fun persistCursor(player: Player, store: PlaybackSnapshotStore) {
        val count = player.mediaItemCount
        val index = player.currentMediaItemIndex
        if (count == 0 || index < 0 || index >= count) return
        val saved = saveSnapshotSafely("cursor", ::logSnapshotFailure) {
            store.saveCursor(
                currentIndex = index,
                current = player.currentMediaItem?.toSnapshotTrack(),
                positionMs = player.currentPosition.coerceAtLeast(0L),
                shuffleModeEnabled = player.shuffleModeEnabled,
                repeatMode = player.repeatMode,
                wasPlaying = player.playWhenReady &&
                    player.playbackState != Player.STATE_ENDED,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
        if (saved) Log.d(TAG, "snapshot cursor saved index=$index")
    }

    private suspend fun persistPosition(player: Player) {
        val store = snapshotStore ?: return
        snapshotWriteLock.withLock {
            saveSnapshotSafely("position", ::logSnapshotFailure) {
                store.savePlaybackState(
                    wasPlaying = player.playWhenReady &&
                        player.playbackState != Player.STATE_ENDED,
                    positionMs = player.currentPosition.coerceAtLeast(0L),
                    // Read under the same lock as the queue writers, so the item this
                    // position belongs to cannot change between the read and the write.
                    currentIndex = player.currentMediaItemIndex,
                )
            }
        }
    }

    /**
     * 快照写只有一个入口，一次只跑一个。
     *
     * 每个写入方都是"读播放器状态 → 写队列 store → 写位置 store"。三条路径
     * （切歌的 CURSOR、时间轴变化的 FULL、十五秒一次的 ticker）各自 `launch`，
     * 落到 `Dispatchers.IO` 上并行执行，完成顺序与发起顺序无关。两种后果都出现过：
     *
     *  - 旧的写入后落地，把新的 index 覆盖回去（冷启动回到**上一首**）；
     *  - ticker 带着上一首的位置，后落地但时间戳更新，于是那一秒被算作"属于新的一首"
     *    （冷启动从新歌的第 37 秒开始播）。
     *
     * 加锁之后"读到的状态"与"写下的状态"之间没有别的写入方插入，最后落地的一定是
     * 最后发起的。位置侧的 `position_index` 是第二道闸：进程在两次 edit 之间被杀时
     * 锁已经不存在了，只有落盘的数据能证明位置属于谁。
     */
    private val snapshotWriteLock = Mutex()

    /**
     * A snapshot is an optimization; storage failure must not escape into [serviceScope].
     *
     * These writes run from player listeners and the ticker on `Dispatchers.Main.immediate`
     * with no exception handler. An uncaught `IOException` there takes down the process
     * while it is playing in the background — the exact opposite of what persisting a
     * resume point is for.
     */
    private fun logSnapshotFailure(label: String, failure: Throwable) {
        Log.w(TAG, "snapshot $label write failed; playback continues", failure)
    }

    /**
     * Ticks the position every fifteen seconds **while playback advances**.
     *
     * 早先是 `onCreate` 里无条件启动、循环里再 `if (player.isPlaying)` 判断。那样即使
     * 一直暂停着、服务只是被系统留着，也每十五秒唤醒一次主线程去问一个已知为 false 的
     * 状态。现在由 [Player.Listener.onIsPlayingChanged] 启停：不播就没有这个循环，
     * "暂停期间不写快照"也不再依赖循环体内的判断。
     *
     * 幂等：`isPlaying` 可能连续报两次 true（例如切歌时缓冲），重复启动会留下两个循环，
     * 于是写入频率翻倍，而 `snapshotWriteLock` 只会让它们排队而不是互相抵消。
     */
    private fun startSnapshotTicker() {
        if (snapshotStore == null) return
        if (positionJob?.isActive == true) return
        positionJob = serviceScope.launch {
            while (isActive) {
                delay(SNAPSHOT_INTERVAL_MS)
                val player = mediaSession?.player ?: continue
                if (player.isPlaying) persistPosition(player)
            }
        }
    }

    private fun stopSnapshotTicker() {
        positionJob?.cancel()
        positionJob = null
    }

    /**
     * The notification/lock-screen tap target.
     *
     * `DefaultMediaNotificationProvider` passes `session.getSessionActivity()` straight
     * to `setContentIntent()`; without it, tapping the notification body does nothing.
     * `MainActivity` is `singleTop`, so the flags reuse the existing task instead of
     * stacking a second instance on top of the player sheet.
     */
    private fun sessionActivity(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            REQUEST_SESSION_ACTIVITY,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    override fun onBind(intent: Intent?): IBinder? {
        // 绑定动作和连接请求是两条独立的路径：onBind 返回 null 时服务照样 onCreate、
        // 照样被销毁，客户端却拿不到会话。分开记，才能看出是"没绑上"还是"绑上了被拒"。
        SessionTrace.record(this, "onBind action=${intent?.action}")
        return super.onBind(intent)
    }

    /**
     * 控制器的"确保宿主在跑"每次都会走到这里。
     *
     * 控制器可能只是想让服务确认一下通知还在（[PlayerController.ensureSessionHost] /
     * [PlayerController.onUiStarted] 都是普通 `startService`）：借这次机会让 media3
     * 重算一遍通知 —— 用户把媒体控件划掉、或系统把通知收起之后，不需要等下一次切歌，
     * 回到应用/重新请求宿主时就会被挂回去。
     *
     * **只响应普通启动意图**（无 action、无 extras）。media3 自己在 `startForeground`
     * 里会反复 `startForegroundService(startSelfIntent)`（带 uid extra），那条路径再
     * 触发通知刷新会和 `startForeground` 形成无限往返。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        val fromController = intent != null &&
            intent.action == null &&
            (intent.extras == null || intent.extras!!.isEmpty)
        if (fromController) refreshSystemNotification()
        return result
    }

    /**
     * 让 media3 重新评估一遍通知（显示/移除、前台状态、被划掉后重新挂回）。
     *
     * 播放中调用时 `shouldShowNotification` 恒为 true，所以它也是"播放器从通知栏
     * 消失后把它找回来"的唯一入口；会话还没建好时直接跳过。
     */
    private fun refreshSystemNotification() {
        if (mediaSession == null) return
        runCatching { triggerNotificationUpdate() }
            .onFailure { Log.w(TAG, "notification refresh failed", it) }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        // 服务是被"最后一个客户端解绑"带走的，还是被别人 stop 掉的，这里的区别就是
        // 有没有这一行。media3 在 onDestroy 里会断开所有还挂着的控制器 —— 如果客户端
        // 在这种时刻还没连上，它看到的就是那句"会话拒绝了连接"。
        SessionTrace.record(this, "onUnbind")
        return super.onUnbind(intent)
    }

    override fun onCreate() {
        super.onCreate()
        SessionTrace.record(this, "service onCreate sdk=${Build.VERSION.SDK_INT}")

        // 通知栏小图标换成应用自有的唱片环剪影（ic_stat_milan）。media3 1.11.1 的
        // provider Builder 只暴露渠道参数，小图标要在 provider 实例上 setSmallIcon；
        // 渠道沿用库默认（DEFAULT_CHANNEL_ID / DEFAULT_CHANNEL_NAME），不另设
        // channelId/channelName，避免已安装用户多出一个重复通知渠道。
        val notificationProvider = DefaultMediaNotificationProvider.Builder(this).build().apply {
            setSmallIcon(R.drawable.ic_stat_milan)
        }
        setMediaNotificationProvider(notificationProvider)

        // 播放器归进程（见 PlaybackEngine），服务只取用。
        //
        // 从前这台播放器是在这里 new 的，于是"能不能播"取决于"服务能不能起来"：
        // 后台 startService 被禁、服务随绑定生死、会话握手失败无人可见 —— 三种
        // 失败都表现成同一句话"点了没反应"。播放器既然只有一个进程在用，所有权
        // 就该在进程；服务只是它的系统集成外壳。
        val enginePlayer = container?.playback?.player
        if (enginePlayer == null) {
            // 引擎在 Application 里装配，拿不到说明装配错了。此时起前台服务既没
            // 意义也会把问题藏起来，直接退出并留痕。
            SessionTrace.record(this, "service onCreate: no playback engine")
            stopSelf()
            return
        }
        playerRef = enginePlayer
        // 下面沿用局部名字：这一段之后的所有代码（监听器、浏览器树、会话）都按
        // `player` 引用同一台播放器。
        val player = enginePlayer
        // Snapshot writes. Only a timeline change can move the item list itself, so only
        // that path re-encodes every id; a track change writes the cursor, which now
        // shares the position store's small file instead of rewriting the id list.
        val playbackListener = object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                queueSnapshotPolicy.onTimelineChanged()
                serviceScope.launch { persistQueue(player) }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                trackStartProbe.onTransition(
                    nowMs = SystemClock.elapsedRealtime(),
                    playWhenReady = player.playWhenReady,
                    isPlaying = player.isPlaying,
                )?.let { reportTrackStart(it, player) }
                // Decided when the write runs, not here: the FULL write queued by the
                // timeline change that caused this transition may still be ahead of it,
                // in which case only the cursor needs to move. See
                // [persistQueueAtTransition].
                //
                // No separate position write: both snapshot scopes carry the position
                // next to the cursor, and the two are written in one edit.
                serviceScope.launch { persistQueueAtTransition(player) }
                // A ramp for the previous track must not keep writing.
                val gainGeneration = ++replayGainGeneration
                serviceScope.launch { applyReplayGain(player, gainGeneration) }
                // 收藏是逐曲的：换曲后系统控件上的心形必须跟着换。
                publishFavoriteButtonForCurrentTrack()
                // 切歌是刷新系统控件最自然的一拍：被划掉的通知在这里重新挂回。
                refreshSystemNotification()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                trackStartProbe.onPlayWhenReadyChanged(
                    playWhenReady = playWhenReady,
                    nowMs = SystemClock.elapsedRealtime(),
                )
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    trackStartProbe.onIsPlayingChanged(SystemClock.elapsedRealtime())
                        ?.let { reportTrackStart(it, player) }
                    // The one signal the library waits for before it starts a background
                    // reconcile: from here on the first track is audible and its buffer
                    // must not be made to compete with a cursor walk.
                    container?.playbackStartGate?.markAudible()
                    startSnapshotTicker()
                    // 真正出声的这一刻再确认一次通知在前台：如果上一次更新恰好被系统
                    // 拒绝（后台启动受限），这里在播放状态上重试一次。
                    refreshSystemNotification()
                } else {
                    stopSnapshotTicker()
                }
                serviceScope.launch { persistPosition(player) }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
                    // persistQueue writes the position with the queue; a second write
                    // would only duplicate the same values.
                    serviceScope.launch { persistQueue(player) }
                }
            }

            /**
             * Shuffle and repeat do not change the ids — only the flags the cursor
             * already carries. Writing the full queue here re-encoded and re-wrote the
             * whole id list for a one-byte change, and `playQueue` triggers it on every
             * start because it pins shuffle on.
             */
            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                serviceScope.launch { persistQueue(player, QueueSnapshotScope.CURSOR) }
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                serviceScope.launch { persistQueue(player, QueueSnapshotScope.CURSOR) }
            }
        }

        player.addListener(playbackListener)
        attachedListener = playbackListener

        // Media3's default artwork loader reads the URI over a DataSource, which
        // cannot serve embedded cover art; the session therefore needs a loader that
        // goes through ContentResolver. Without it the notification, lock screen and
        // Bluetooth metadata show no artwork at all.
        val loader = ArtworkBitmapLoader(this)
        artworkLoader = loader

        // The browser tree reads the persisted library, not the UI's in-memory list:
        // the service can be started by a media key long before a LibraryViewModel
        // exists. LibraryRevision tells it when a rescan has replaced those rows.
        libraryTree = LibraryTree(
            loadTracks = { container?.libraryCache?.load().orEmpty() },
            revision = { container?.libraryRevision?.current() ?: 0L },
            labels = LibraryTree.Labels(
                root = getString(R.string.library_root_title),
                songs = getString(R.string.library_songs_title),
                albums = getString(R.string.library_albums_title),
                artists = getString(R.string.library_artists_title),
                untitled = getString(R.string.track_untitled),
                unknownArtist = getString(R.string.track_unknown_artist),
                unknownAlbum = getString(R.string.track_unknown_album),
            ),
        )

        mediaSession = try {
            MediaLibrarySession.Builder(this, player, sessionCallback)
                .setSessionActivity(sessionActivity())
                .setBitmapLoader(loader)
                .build()
        } catch (error: RuntimeException) {
            // 这一步抛出来会带走整个进程，而行凶现场只存在于 Log 里 —— 记一行
            // 落盘的，下一次启动时界面上能看见它走了多远。
            SessionTrace.record(this, "session build failed ${error.javaClass.simpleName}: ${error.message}")
            throw error
        }
        // 必须显式注册到服务：media3 只在外部控制器来连接时（`onGetSession` 返回会话
        // 那条路径）自动 `addSession`。界面已经不再绑定 `MediaController`（播放器归
        // 进程），没人来连，服务就不认识这个会话 —— `MediaNotificationManager` 永远
        // 拿不到它，媒体通知不会创建、`startForeground` 不会调用，`triggerNotificationUpdate`
        // 也只能在空会话表上空转。结果是歌照放（ExoPlayer 在进程里），但切到别的
        // 应用后系统的媒体控件卡片显示"未在播放"（2026-12-15 真机截图）。
        mediaSession?.let { session ->
            addSession(session)
            SessionTrace.record(this, "session added id=${session.id}")
        }
        SessionTrace.record(this, "session ready id=${mediaSession?.id}")
        // 告诉控制器宿主已经就位：服务被系统回收后由它按退避重试把会话拉回来。
        container?.player?.onSessionHostStarted()

        // 只有已经在播时才启动：暂停着创建服务不该凭空开一个每十五秒醒一次的循环。
        // 之后由 `onIsPlayingChanged` 启停。
        if (player.isPlaying) startSnapshotTicker()
        replayGainReader = ReplayGainReader(this)

        // 服务可能是"播放已经开始之后"才起来的：播放器归进程，起播不再等服务。
        // 那一刻已经错过的转场必须在这里补一次，否则快照不落盘、ReplayGain 不生效，
        // 用户下次打开时看到的还是上一次的进度。
        if (player.mediaItemCount > 0) {
            serviceScope.launch { persistQueue(player) }
            val generation = ++replayGainGeneration
            serviceScope.launch { applyReplayGain(player, generation) }
        }

        // 系统媒体控件（Android 13+ 的播放面板）里的收藏按钮。先把当前曲目的状态
        // 推一次，再由 DataStore 的流接管：界面里的心形与这里写的是同一个文件。
        publishFavoriteButtonForCurrentTrack()
        val userData = container?.userData
        if (userData != null) {
            serviceScope.launch {
                userData.data.collect { data ->
                    favoriteIds = data.favorites.toSet()
                    publishFavoriteButtonForCurrentTrack()
                }
            }
        }
    }

    /**
     * Re-publishes the favourite button whenever the flag it should show changes.
     *
     * `setMediaButtonPreferences` replaces the whole list and the platform re-reads it for
     * every controller *and* the media notification, so the state is diffed here first: a
     * track change that keeps the same flag would otherwise re-send an identical list.
     *
     * Failures are logged, not thrown: this runs from a DataStore collector and from
     * `onMediaItemTransition`, and neither may take playback down because the platform
     * rejected a button list.
     */
    private fun publishFavoriteButton(favorited: Boolean) {
        if (favoriteButtonState == favorited) return
        val session = mediaSession ?: return
        favoriteButtonState = favorited
        runCatching { session.setMediaButtonPreferences(listOf(favoriteButton(favorited))) }
            .onFailure {
                // Let the next change attempt it again instead of silently sticking.
                favoriteButtonState = null
                Log.w(TAG, "media button preferences rejected", it)
            }
    }

    /**
     * The flag for whatever is playing right now.
     *
     * `mediaId` is the track id as a string (see `toMediaItem`), which is also the key
     * `UserDataStore` keeps. No current item means "not favourited": the button is not
     * useful then, but it must still render something rather than keep the previous track's
     * state.
     */
    private fun publishFavoriteButtonForCurrentTrack() {
        val trackId = mediaSession?.player?.currentMediaItem?.mediaId?.toLongOrNull()
        publishFavoriteButton(trackId != null && trackId in favoriteIds)
    }

    /**
     * One heart for the media button preferences.
     *
     * The filled/outline pair is two drawables rather than one icon plus a tint because the
     * system controls render the resource as given; there is no tint slot to drive.
     * `SLOT_OVERFLOW` is the only custom slot the platform is guaranteed to render — the
     * predefined slots are taken by the transport controls themselves.
     */
    private fun favoriteButton(favorited: Boolean): CommandButton =
        // `Builder(int)` 的参数是 media3 的图标**常量**（ICON_HEART_FILLED 之类），不是
        // drawable 资源 ID：传 R.drawable.* 时它查不到对应常量，iconResId 留在 0；
        // 通知控制器连接后 `createPlaybackStateCompat` 会用该按钮构建平台
        // `CustomAction`，iconResId=0 直接抛 IllegalArgumentException 闪退
        //（2026-12-15 vc101 真机堆栈）。自定义 drawable 走 Builder(ICON_UNDEFINED) +
        // setCustomIconResId；无参 Builder() 在 media3 1.11 已废弃，编译会报 deprecation。
        CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setSessionCommand(FAVORITE_COMMAND)
            .setCustomIconResId(
                if (favorited) R.drawable.ic_session_favorite_on else R.drawable.ic_session_favorite,
            )
            .setDisplayName(
                getString(if (favorited) R.string.session_unfavorite else R.string.session_favorite),
            )
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build()

    /**
     * Applies the current track's ReplayGain correction as a scalar volume.
     *
     * Only ever attenuates (see [gainToVolume]), so this cannot clip and needs no
     * limiter. Untagged tracks are explicitly set back to unity: `Player.volume` is
     * sticky across `setMediaItems`, so leaving the previous track's correction in
     * place would keep a quiet track quiet for the whole album.
     *
     * The generation check after the read is load-bearing. Reading a tag takes a file
     * open on the IO dispatcher, and the user can skip again inside that window. It
     * compares generations rather than media ids because skipping A -> B -> A would let
     * the first A's value through an id comparison.
     */
    private suspend fun applyReplayGain(player: Player, generation: Int) {
        val reader = replayGainReader ?: return
        val mediaId = player.currentMediaItem?.mediaId ?: return
        val track = trackIndex?.get(mediaId) ?: libraryTree?.cachedTrack(mediaId)
        if (track == null) {
            // No correction to apply for this item, but the previous track's ramp
            // stopped part-way when the generation moved on. Sliding to unity keeps the
            // recovery consistent with the normal path: setting it in one write would
            // jump the level in the middle of whatever is already audible.
            if (generation == replayGainGeneration) rampVolumeTo(player, 1f, generation)
            return
        }
        // Skipping the read when the transition is already stale: `gainFor` opens the
        // file, and a skip inside this window would otherwise pay for a tag that can no
        // longer be applied.
        if (generation != replayGainGeneration) return
        val startedAt = SystemClock.elapsedRealtime()
        val gain = reader.gainFor(track)
        if (generation != replayGainGeneration) return
        val readMs = SystemClock.elapsedRealtime() - startedAt
        val target = if (gain == null) 1f else gainToVolume(gain)
        if (gain == null) {
            Log.i(TAG, "replaygain id=$mediaId untagged readMs=$readMs")
        } else {
            // Volume is logged in thousandths: a float printout varies in length and the
            // only thing worth comparing between runs is the third decimal.
            Log.i(TAG, "replaygain id=$mediaId gain=${gain}dB volume=${(target * 1000).toInt()} readMs=$readMs")
        }
        rampVolumeTo(player, target, generation)
    }

    /**
     * Slides the player gain to [target] over [VOLUME_RAMP_MS] instead of setting it.
     *
     * Setting it once is a step, and across a gapless boundary that step lands in the
     * middle of continuous audio. The sequence comes from [volumeRamp], which also
     * collapses to a single value when the difference is inaudible — in that case this
     * does no waiting at all, which is the common case for an untagged track following
     * another untagged track.
     *
     * Stopping mid-ramp is safe: the transition that bumped [replayGainGeneration] also
     * launched a replacement, which starts from whatever level the last write left.
     */
    private suspend fun rampVolumeTo(player: Player, target: Float, generation: Int) {
        val steps = volumeRamp(player.volume, target)
        steps.forEachIndexed { index, volume ->
            if (generation != replayGainGeneration) return
            player.volume = volume
            if (index != steps.lastIndex) delay(VOLUME_RAMP_STEP_MS)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        val session = mediaSession
        // 返回 null 就是 media3 的拒绝路径：`MediaSessionServiceStub.connect` 会直接
        // 断开控制器，客户端只拿到一句 "Session rejected the connection request."，
        // 而且此后每次连接都被拒 —— 界面上就是"点歌没反应、播放器也不出现"。
        // 走到这里说明 onCreate 没把会话建起来、或者它已经被 onDestroy 释放。
        // 会话还在但已释放的情况判断不了（`isReleased` 是包内可见），所以下面
        // 只记 null 这一支，释放由 onDestroy 那一行自己说话。
        if (session == null) {
            SessionTrace.record(
                this,
                "onGetSession rejected session=null player=${playerRef != null}",
            )
        }
        return session
    }

    /**
     * Writes the last position before the task disappears, then stops the service if
     * nothing is playing.
     *
     * The write is awaited before `stopSelf()`: `onDestroy` cancels [serviceScope], and
     * a fire-and-forget write launched from here would be cancelled exactly when the
     * user swiped the app away — the one moment the snapshot matters most.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null) {
            stopSelf()
            return
        }
        val shouldStop = !player.playWhenReady || player.mediaItemCount == 0
        serviceScope.launch {
            // The stop belongs in `finally`: a failed DataStore write must not leave a
            // paused service alive after the task is gone.
            try {
                persistQueue(player)
                persistPosition(player)
            } finally {
                if (shouldStop) stopSelf()
            }
        }
    }

    /**
     * Forwards trim signals to the session's artwork cache.
     *
     * The service owns that cache, so the [android.app.Application] hook cannot reach
     * it; services receive [android.content.ComponentCallbacks2] callbacks directly
     * and this is the only way the notification bitmaps ever shrink while a paused
     * queue keeps the service alive.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        artworkLoader?.onTrimMemory(level)
        // The buffer pool is only worth holding while playback is alive. Once the app
        // is backgrounded *and* nothing is playing, keeping 1-5 MB of 64 KB segments
        // reserves memory for a restart that may never come — and a restart is a
        // deliberate user action that can afford the reallocation.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND && !isPlaybackActive()) {
            container?.playback?.releaseBufferPool()
        }
    }

    /**
     * 记一行「起播请求/缓冲开始 → 出声」的耗时。
     *
     * 这是「要不要上分级预加载」的前置证据，也是唯一能证伪「切歌零缓冲」的数字。
     * 本地文件的理论下限是几毫秒读盘加 10–50 ms 解码器初始化；实测贴着这个量级就
     * 说明瓶颈已经不在数据供给，再叠一个预加载 player 只会多一份缓冲和一条回放线程。
     */
    private fun reportTrackStart(latencyMs: Long, player: Player) {
        Log.i(TAG, "track start latency=${latencyMs}ms media=${player.currentMediaItem?.mediaId}")
    }

    /**
     * True while the queue is loaded and playback is actually going or about to start.
     *
     * `playWhenReady` alone is not enough: it stays `true` after the queue runs out
     * (`STATE_ENDED`), and it also stays `true` when the user pauses and the player
     * falls back to `STATE_READY`. The first case is the common one — an album ends
     * with the app backgrounded — and it is exactly when the pool is worth
     * releasing: nothing is decoding, and a restart re-selects tracks and restores the
     * target size anyway.
     */
    private fun isPlaybackActive(): Boolean {
        val player = playerRef ?: return false
        val state = player.playbackState
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) return false
        return player.playWhenReady || player.isPlaying
    }

     override fun onDestroy() {
        SessionTrace.record(
            this,
            "service onDestroy session=${mediaSession != null}" +
                " controllers=${mediaSession?.connectedControllers?.size ?: -1}",
        )
        // 必须在拆会话之前判定：这一句决定要不要把缓冲池还给内核。
        val stillPlaying = isPlaybackActive()
        val controller = container?.player
        stopSnapshotTicker()
        serviceScope.cancel()
        attachedListener?.let { listener -> playerRef?.removeListener(listener) }
        attachedListener = null
        // 播放器不在这里释放：它归进程（[PlaybackEngine]）。会话只是它的一个视图，
        // 释放会话不能带走播放器 —— 否则服务一停，正在放的歌就断了。
        mediaSession?.release()
        mediaSession = null
        playerRef = null
        libraryTree = null
        replayGainReader = null
        // 服务可能是在播放中被系统回收的：控制器据此重新请求宿主（退避重试），
        // 否则声音继续、通知栏却一直空着，直到用户手动回到应用。
        controller?.onSessionHostStopped()
        if (!stillPlaying) container?.playback?.releaseBufferPool()
        artworkLoader?.release()
        artworkLoader = null
        super.onDestroy()
    }

    private companion object {
        const val TAG = "PlaybackService"

        /**
         * Session command behind the favourite button in the system media controls.
         *
         * A custom command rather than a player command: media3 has no favourite command,
         * and a `Player` command would imply queue semantics the flag does not have. The one
         * instance is reused for the button, for the available command set and by the
         * handler, because media3 matches availability by `commandCode`.
         */
        val FAVORITE_COMMAND =
            SessionCommand("com.milan.music.session.TOGGLE_FAVORITE", Bundle.EMPTY)

        /**
         * How far either side of the current item the resumption window reaches.
         *
         * 100 is a starting point, not a verdict: 201 items with metadata are well
         * under the Binder limit, and the queue truncation is the accepted P0 cost.
         */
        const val RESUMING_WINDOW = 100

        /**
         * Position write cadence while playback advances.
         *
         * Fifteen seconds, not five: every write rewrites a DataStore file and fsyncs it,
         * which is 720 disk writes an hour for a value that only matters if the process
         * dies. Track changes, pauses and service teardown still write immediately, so
         * the worst case is losing the last 15 s of a killed session.
         */
        const val SNAPSHOT_INTERVAL_MS = 15_000L

        /** Request code for [sessionActivity]; the app has only one PendingIntent. */
        const val REQUEST_SESSION_ACTIVITY = 200

        /**
         * "Nothing to resume".
         *
         * Media3 treats an empty list as `RESULT_ERROR_NOT_SUPPORTED` for the
         * recent-item query and as a no-op for playback, so this avoids the error log
         * a failed future would produce on every cold media button press.
         */
        val EMPTY_RESUMPTION = MediaSession.MediaItemsWithStartPosition(
            emptyList(),
            /* startIndex = */ 0,
            /* startPositionMs = */ 0L,
        )

        /**
         * 解析队列元数据的上限。
         *
         * `setMediaItems` 要等 `onAddMediaItems` 的 future 才把条目落进会话，悬住
         * 就等于"队列一直没有"——播放器不出现、点歌没反应，日志里只有一行"还没解析完"。
         * 8 秒后放弃补全，用原始条目入队（能播，通知栏少了专辑信息）。
         * 万首级的曲库会撞上它，这是刻意的取舍：宁可少一行专辑名，不能没有播放器。
         */
        const val QUEUE_METADATA_TIMEOUT_MS = 8_000L
    }
}

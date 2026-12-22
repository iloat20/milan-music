package com.milan.music.play

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.milan.music.data.model.Track
import com.milan.music.diag.SessionTrace
import com.milan.music.widget.MusicWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class PlayerUiState(
    val currentTrack: Track? = null,
    /**
     * Neighbouring tracks in the *playback* order, already resolved through
     * shuffle. Used by the player screen to mount the covers on both sides of
     * the current one; `null` when the queue has no other track.
     */
    val previousTrack: Track? = null,
    val nextTrack: Track? = null,
    val isPlaying: Boolean = false,
    val queueSize: Int = 0,
) {
    val hasQueue: Boolean get() = queueSize > 0
}

/**
 * Millisecond-level playback position, kept in its own flow.
 *
 * The progress loop ticks twice a second; folding it into [PlayerUiState] would
 * recompose every screen that observes playback state, including the library
 * list, several times per second for no reason.
 */
data class PlaybackProgress(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
)

/**
 * Compose 与进程级播放器（[PlaybackEngine]）之间的唯一入口。
 *
 * ## 这层为什么这么薄
 *
 * 它不再"连接"任何东西。播放器在 `AppContainer` 里随进程建好，界面拿到的每一次
 * 调用都是一次同步方法调用 —— 点一首歌就是 `setMediaItems` 加 `play()`，中间没有
 * 绑定、没有握手、没有等待。
 *
 * 之前的版本把播放器放在 `PlaybackService` 里，用 `MediaController` 连过去，
 * 于是三件与播放无关的事变成了播放的前提：服务能不能在后台被启动、会话握手成不
 * 成功、绑定还在不在。三者任一失败，用户看到的都是同一句话——"点了没反应"，
 * 而失败点全在另一条调用链上。
 *
 * `PlaybackService` 仍然存在，但它是**由播放状态驱动**的：出声之后由
 * [ensureSessionHost] 尽力拉起，它负责通知栏、锁屏、蓝牙和前台保活。它起不来只丢
 * 通知，不丢声音。
 *
 * 所有调用都在主线程；注入的 scope 用 `Dispatchers.Main`。
 */
class PlayerController(
    private val context: Context,
    private val scope: CoroutineScope,
    /**
     * 队列以裸 `mediaId` + `uri` 交给播放器，元数据按需从这里重建。
     * 参见 [PlaybackTrackIndex]。
     */
    private val trackIndex: PlaybackTrackIndex,
    private val engine: PlaybackEngine,
) {

    /**
     * 进程里那台播放器。永远非 null —— 它比这个对象更早建好，也比它活得更久。
     */
    private val controller: Player get() = engine.player

    private var progressJob: Job? = null
    private var lastWidgetSnapshot: Pair<Long?, Boolean>? = null

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    /**
     * 最近一次播放器操作失败的原因，给界面当"为什么没有声音"的说明用。
     *
     * 现在只有播放器自己抛错才会写这里。正常路径上它始终为空：没有连接、没有
     * 超时、没有"被会话拒绝"这一类状态了。
     */
    private val _sessionError = MutableStateFlow<String?>(null)
    val sessionError: StateFlow<String?> = _sessionError.asStateFlow()

    private val _progress = MutableStateFlow(PlaybackProgress())
    val progress: StateFlow<PlaybackProgress> = _progress.asStateFlow()

    /**
     * Whether anything is currently collecting [progress].
     *
     * Gating the ticker on `isPlaying` alone was the wrong dimension: the player
     * sheet is the only consumer and it is only composed while open
     * ([com.milan.music.ui.MilanApp]), yet the loop kept waking the main thread twice
     * a second while the screen was off — 7 200 wake-ups an hour at a 500 ms
     * interval, which is enough to keep the CPU out of the deep C-states. The
     * lifecycle-aware collection inside `AppleMusicProgress` makes `subscriptionCount`
     * drop to zero on screen-off and on sheet-close, so both gates now match reality.
     */
    private var progressObserved = false

    /**
     * 宿主服务（[PlaybackService]）是否正在运行 —— 由服务的 onCreate/onDestroy 回调维护。
     *
     * 播放器归进程，服务的生死控制器以前无从得知：服务被系统回收后 `sessionHostRequested`
     * 还是 true，之后不会再有 startService，通知栏里的播放器就一直空着（2026-12-15
     * 用户反馈"放着歌，通知栏的播放器还会消失"）。现在服务自己报生死，控制器据此自愈。
     */
    private var sessionHostAlive = false

    /** 已经请求过拉起承载会话的服务，避免每次操作都发一次 startService。 */
    private var sessionHostRequested = false

    /** 宿主掉线、播放仍在继续时的重试协程（见 [startSessionHostRetry]）。 */
    private var sessionHostRetry: Job? = null

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            refresh()
            // The progress ticker only has work to do while playback advances. It
            // used to run for the whole session, so a paused or backgrounded player
            // still woke the main thread twice a second forever.
            if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)) {
                if (player.isPlaying) {
                    startProgressLoop()
                    // 真正出声之后才需要系统控件；宿主不在就拉起来（已在跑时是空操作）。
                    ensureSessionHost()
                } else {
                    stopProgressLoop()
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.e(TAG, "player error", error)
            _sessionError.value = describe(error)
        }
    }
    init {
        // Main.immediate: the first emission (0 collectors) settles before the
        // constructor returns, so no ticker can start before this gate is known.
        scope.launch {
            _progress.subscriptionCount.collect { count ->
                progressObserved = count > 0
                // This collector must never die: it is the only thing that starts the
                // ticker again after the player sheet is reopened.
                if (progressObserved && controller.isPlaying) {
                    startProgressLoop()
                    // 回到播放页时如果宿主不在（后台被回收后一直没机会拉），这里补一次。
                    ensureSessionHost()
                } else {
                    stopProgressLoop()
                }
            }
        }
        controller.addListener(listener)
    }

    /** [PlaybackService.onCreate] 装配完会话后回调（主线程）。 */
    fun onSessionHostStarted() {
        sessionHostAlive = true
        sessionHostRequested = false
        sessionHostRetry?.cancel()
        sessionHostRetry = null
    }

    /**
     * [PlaybackService.onDestroy] 回调（主线程）。
     *
     * 服务是被系统回收、还是随停歌正常销毁，控制器都在这里才知道。播放器归进程，声音
     * 不会跟着服务消失；如果播放仍在继续，立刻按退避节奏把宿主拉回来，通知栏和锁屏
     * 才有机会在用户下一次看到之前恢复。
     */
    fun onSessionHostStopped() {
        sessionHostAlive = false
        sessionHostRequested = false
        if (isPlaybackActive()) startSessionHostRetry()
    }

    /**
     * 拉起承载 `MediaSession` 的服务。**尽力而为**。
     *
     * 播放不依赖它：声音来自进程里的播放器。它只负责通知栏、锁屏、蓝牙和前台
     * 保活。后台调用会被系统拒绝（`BackgroundServiceStartNotAllowedException`），
     * 那就把标记复位，等下一次用户操作或重试再试 —— 这条路上不会再出现"因为服务没起来
     * 所以没声音"。
     */
    private fun ensureSessionHost() {
        if (sessionHostAlive || sessionHostRequested) return
        startSessionHost()
    }

    /**
     * 发送一次 startService 请求。
     *
     * 服务已在运行时这次调用也不是空操作：`PlaybackService.onStartCommand` 会借机让
     * media3 重算一遍通知（播放中被划掉的媒体控件在这里重新挂回去）；服务不在时
     * 才会真的 onCreate。
     */
    private fun startSessionHost() {
        sessionHostRequested = true
        SessionTrace.record(context, "client start service")
        try {
            context.startService(Intent(context, PlaybackService::class.java))
        } catch (error: RuntimeException) {
            sessionHostRequested = false
            Log.w(TAG, "start playback service failed", error)
            SessionTrace.record(context, "start service failed ${describe(error)}")
            if (isPlaybackActive()) startSessionHostRetry()
        }
    }

    /** 播放还在继续（队列非空且 playWhenReady）—— 宿主值得被拉回来。 */
    private fun isPlaybackActive(): Boolean = try {
        controller.mediaItemCount > 0 && controller.playWhenReady
    } catch (e: IllegalStateException) {
        Log.d(TAG, "playback state unavailable", e)
        false
    }

    /**
     * 宿主掉线后按 [sessionHostRetryDelayMs] 退避重试（500ms 起、封顶 30s）。
     *
     * 只在一件事成立时继续：播放还在继续、宿主还没回来。播放一停就停手；用户回前台
     * 时 [onUiStarted] 会再补一次（那条路径在可见状态下不受后台启动限制）。
     */
    private fun startSessionHostRetry() {
        if (sessionHostRetry?.isActive == true) return
        sessionHostRetry = scope.launch {
            var attempt = 0
            while (isActive && !sessionHostAlive && isPlaybackActive()) {
                delay(sessionHostRetryDelayMs(attempt))
                if (sessionHostAlive || !isPlaybackActive()) break
                attempt++
                sessionHostRequested = false
                startSessionHost()
            }
        }
    }

    /** 给界面看的一句失败原因：类名 + message，足够定位，也不至于太长。 */
    private fun describe(error: Throwable): String {
        val message = error.message?.take(120).orEmpty()
        return if (message.isEmpty()) {
            error.javaClass.simpleName
        } else {
            "${error.javaClass.simpleName}: $message"
        }
    }

    /**
     * 界面回到前台的入口。
     *
     * 回到前台时**无条件重发一次** startService：服务还在时走 `PlaybackService.onStartCommand`
     * → 让 media3 重算一遍通知（被划掉/被系统收起的媒体控件在这里重新挂回去）；服务
     * 已被系统回收时重新拉起会话。此时应用已可见，不受后台启动限制。
     *
     * 没有队列就没有东西要展示，不拉起一个空会话。
     */
    fun onUiStarted() {
        if (_state.value.queueSize <= 0) return
        sessionHostRetry?.cancel()
        sessionHostRetry = null
        sessionHostRequested = false
        startSessionHost()
    }

    /** 没有队列在播时，承载会话的服务就没有存在的意义。 */
    private fun stopServiceIfIdle() {
        if (_state.value.queueSize > 0 || liveItemCount() > 0) return
        sessionHostAlive = false
        sessionHostRequested = false
        sessionHostRetry?.cancel()
        sessionHostRetry = null
        // 下一次同一首歌再入队时要重新推一次小组件，不能因为 dedupe 键相同而跳过。
        lastWidgetSnapshot = null
        runCatching { context.stopService(Intent(context, PlaybackService::class.java)) }
            .onFailure { Log.w(TAG, "stopService failed", it) }
    }

    /** 直接问播放器要队列长度 —— 缓存的 `_state` 在转场瞬间可能还没跟上。 */
    private fun liveItemCount(): Int = try {
        controller.mediaItemCount
    } catch (e: IllegalStateException) {
        Log.d(TAG, "item count unavailable", e)
        0
    }

    /**
     * Runs [block] against the player.
     *
     * 播放器是进程级的、永不释放，所以这里唯一可达的失败是"在主线程之外调用"
     * （ExoPlayer 自己的线程断言抛 `IllegalStateException`）。接住它，免得一次写错
     * 线程的调用带走进程；按 error 记，不静默。
     */
    private fun playerCall(action: String, block: (Player) -> Unit): Boolean {
        return try {
            block(controller)
            true
        } catch (e: IllegalStateException) {
            Log.e(TAG, "$action failed on the player", e)
            false
        }
    }

    /**
     * Called when the last UI leaves the foreground.
     *
     * 这里**不摘监听器**。控制器和播放器一样归进程；摘掉之后没有任何路径会把它装
     * 回来——用户再进来时 `playQueue` 只 publish 一次，之后的切歌、播/停都不再更新
     * 界面，迷你播放器会停在上一首。监听器不是可回收资源，它属于这个对象。
     *
     * 队列为空就停掉承载会话的服务：以前服务活着是因为有客户端绑着它，现在没有绑定
     * 这层了，不停就会留一台空转的播放器（通知栏还挂着一条空会话）。
     *
     * With a queue loaded the service stays on purpose: the queue lives in the player, so
     * stopping it would throw away a paused queue and the notification's resume path.
     *
     * That is the normal case, not the exception. [com.milan.music.ui.library.HomeScreen]
     * starts playback as soon as the library loads, so `queueSize` is non-zero on
     * essentially every launch that has audio permission, and the service lives for
     * as long as the process does. That is the price of "opening the app starts the
     * music", not an oversight.
     */
    fun onUiStopped() {
        stopServiceIfIdle()
    }

    /**
     * Replaces the session queue and starts (or prepares) it.
     *
     * The defaults preserve the original "open the app and start playing" behaviour.
     * [startPositionMs], [shuffle], [repeatMode] and [autoPlay] exist for the cold-start
     * restore: the last queue and timestamp come back unchanged, and a user who had
     * paused before the process died does not get sound on launch.
     *
     * [autoPlay] = false still calls `prepare()` so the notification, the mini player
     * and the artwork are live; it only leaves `playWhenReady` false.
     */
    fun playQueue(
        tracks: List<Track>,
        startIndex: Int,
        startPositionMs: Long = 0L,
        shuffle: Boolean = true,
        repeatMode: Int = Player.REPEAT_MODE_ALL,
        autoPlay: Boolean = true,
    ) {
        if (tracks.isEmpty()) return
        // 新的队列就是新的一次尝试：上一次的失败原因不再代表现在。
        _sessionError.value = null
        val index = startIndex.coerceIn(0, tracks.lastIndex)
        // The UI resolves the playing track and its neighbours through this map, so it
        // is replaced before the queue lands: a listener callback fired by
        // `setMediaItems` must never read the previous library's ids.
        trackIndex.replace(tracks)
        val items = tracks.map { it.toMediaItem() }
        playerCall("playQueue") { mediaController ->
            mediaController.setMediaItems(items, index, startPositionMs.coerceAtLeast(0L))
            // Playback always starts in shuffle mode; the user can still turn it off
            // from the player screen.
            mediaController.shuffleModeEnabled = shuffle
            // The mode button is hidden from the UI, so looping is pinned on: without it
            // playback would simply stop at the end of the shuffled queue.
            mediaController.repeatMode = repeatMode
            mediaController.prepare()
            if (autoPlay) {
                mediaController.play()
            } else {
                mediaController.pause()
            }
        }
        refresh()
        // 起播请求发生在界面可见时（打开应用的自动起播、点歌、小组件把界面拉起来）：
        // 这是拉起会话宿主最好的时机 —— 等服务被后台启动限制拦、或 Android 17 上
        // 前台服务拿不到 WIU（while-in-use）能力时再补就晚了。服务先起来，播放一
        // READY 就直接进前台，通知栏也跟着出现。
        if (autoPlay) ensureSessionHost()
    }

    fun togglePlayPause() {
        playerCall("togglePlayPause") { mediaController ->
            if (mediaController.isPlaying) {
                mediaController.pause()
            } else {
                if (mediaController.playbackState == Player.STATE_IDLE) {
                    mediaController.prepare()
                }
                mediaController.play()
            }
        }
        refresh()
        if (isPlaybackActive()) ensureSessionHost()
    }

    /**
     * Starts transport without toggling an already-playing queue.
     *
     * Used for the widget's explicit play request after it has opened the app. A
     * toggle would pause if the snapshot restore had already started playback.
     */
    fun play() {
        playerCall("play") { mediaController ->
            if (mediaController.playbackState == Player.STATE_IDLE) {
                mediaController.prepare()
            }
            mediaController.play()
        }
        refresh()
        if (isPlaybackActive()) ensureSessionHost()
    }

    fun next() {
        playerCall("next") { player ->
            when (nextMove(player.hasNextMediaItem(), player.mediaItemCount)) {
                NextMove.NEXT -> {
                    player.seekToNextMediaItem()
                    resumeIfPaused(player)
                }
                // 队列到头：回到第一首，并且和"下一首"一样进入播放状态。
                NextMove.WRAP_TO_FIRST -> {
                    player.seekTo(0, 0L)
                    resumeIfPaused(player)
                }
                NextMove.NONE -> Unit
            }
        }
    }

    fun previous() {
        playerCall("previous") { player ->
            when (previousMove(player.currentPosition, player.hasPreviousMediaItem())) {
                // 只是回到当前曲的开头，不是换曲意图，播放状态保持原样。
                PreviousMove.RESTART_CURRENT -> player.seekTo(0L)
                PreviousMove.PREVIOUS_ITEM -> {
                    player.seekToPreviousMediaItem()
                    resumeIfPaused(player)
                }
            }
        }
    }

    /**
     * Always moves to the previous queue item, ignoring [previous]'s restart window.
     *
     * The cover swipe already revealed the previous cover under the finger; jumping
     * back to 0:00 of the *current* track there would contradict what the gesture
     * showed. The transport button keeps the standard 3-second behaviour.
     */
    fun skipToPrevious() {
        playerCall("skipToPrevious") { player ->
            when (skipPreviousMove(player.hasPreviousMediaItem())) {
                PreviousMove.PREVIOUS_ITEM -> player.seekToPreviousMediaItem()
                PreviousMove.RESTART_CURRENT -> player.seekTo(0L)
            }
            resumeIfPaused(player)
        }
    }

    /**
     * 「换曲即播」：暂停时点下一首，会话只会把队列指针移过去，`playWhenReady` 仍是
     * false，表现就是"点了没反应"。
     *
     * 只在真正换曲的分支调用；[previous] 的 3 秒重播、以及队列到头的 `seekTo(0)`
     * 都不动播放状态，因为那不是换曲意图。判断用 `playWhenReady` 而不是
     * `isPlaying`：缓冲期间 `isPlaying` 也会是 false，那样会重复发 `play()`。
     */
    private fun resumeIfPaused(mediaController: Player) {
        if (mediaController.playWhenReady) return
        if (mediaController.playbackState == Player.STATE_IDLE) {
            mediaController.prepare()
        }
        mediaController.play()
    }

    fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        // Publishing the position is only meaningful if the session took it: after a
        // teardown already reset the flow to empty, and writing the
        // seek target there would describe a playback that no longer exists.
        if (playerCall("seekTo") { it.seekTo(clamped) }) {
            _progress.update { it.copy(positionMs = clamped) }
        }
    }

    private fun refresh() {
        playerCall("refresh") { mediaController -> publishState(mediaController) }
    }

    /** Fills [state] and [progress] from a controller known to be live. */
    private fun publishState(mediaController: Player) {
        val mediaItem = mediaController.currentMediaItem
        // Shuffle reorders the playback sequence, so `currentMediaItemIndex` is a
        // position in the shuffled order — it is **not** an index into the list that
        // was handed to `setMediaItems`. The only correct lookup is by mediaId.
        //
        // Playback can start without this controller: a library browser sends its own
        // items, and the system can resume a queue after process death. In both cases
        // the index has no entry, so fall back to the item's own metadata and seed the
        // index; otherwise the player screen would show no title, artwork or
        // neighbours while the session is audibly playing.
        fun resolve(item: MediaItem): Track? =
            trackIndex.get(item.mediaId)
                ?: item.toFallbackTrack()?.also(trackIndex::put)

        // No index fallback. There used to be `?: queue[currentMediaItemIndex]`, which
        // is wrong twice over: under shuffle that index addresses a different track,
        // and it also fires when there is no current item at all (between
        // `setMediaItems` and the session materialising it), where the index means
        // nothing and the queue's first entry is not necessarily the one starting.
        // Both cases showed a *different* song than the one playing. When nothing
        // resolves, the update below keeps the previous track — stale, but never wrong.
        val currentTrack = mediaItem?.let { resolve(it) }

        // The player's own indices, not queue[current ± 1]: shuffle reorders the
        // timeline, and REPEAT_MODE_ALL is pinned on, so the neighbours wrap around
        // exactly the way the transport buttons do. A one-track queue reports the
        // current item as its own neighbour; drop it so the cover swipe cannot
        // offer a transition that goes nowhere.
        fun neighborAt(index: Int): Track? {
            if (index !in 0 until mediaController.mediaItemCount) return null
            return resolve(mediaController.getMediaItemAt(index))
                ?.takeIf { it.id != currentTrack?.id }
        }

        val previousTrack = neighborAt(mediaController.previousMediaItemIndex)
        val nextTrack = neighborAt(mediaController.nextMediaItemIndex)
        Log.d(
            TAG,
            "refresh: mediaId=${mediaItem?.mediaId} " +
                "shuffledIndex=${mediaController.currentMediaItemIndex} " +
                "mappedTrackId=${currentTrack?.id}",
        )

        _state.update { previous ->
            PlayerUiState(
                currentTrack = currentTrack ?: previous.currentTrack,
                previousTrack = previousTrack,
                nextTrack = nextTrack,
                isPlaying = mediaController.isPlaying,
                queueSize = mediaController.mediaItemCount,
            )
        }

        _progress.update {
            PlaybackProgress(
                positionMs = mediaController.currentPosition.coerceAtLeast(0L),
                // Never carry the previous track's duration across a transition. While
                // the new item is still preparing `duration` is unset; the player
                // screen's fallback (the track's own metadata) is then the honest
                // value, whereas an old duration makes the bar show the wrong length.
                durationMs = mediaController.duration.coerceAtLeast(0L),
            )
        }

        maybeRefreshWidget(mediaController)
    }

    /**
     * Media3 fires `onEvents` for many internal transitions, several of them within the
     * same frame. The widget renders only cover + title + play state, so a broadcast
     * is sent only when the current track or the playing flag actually changes —
     * seeks, buffer transitions and metadata refreshes no longer reach the launcher.
     */
    private fun maybeRefreshWidget(mediaController: Player) {
        val snapshot = mediaController.currentMediaItem?.mediaId?.toLongOrNull() to
            mediaController.isPlaying
        if (snapshot == lastWidgetSnapshot) return
        lastWidgetSnapshot = snapshot
        try {
            MusicWidgetProvider.refresh(context)
        } catch (_: Exception) {
            // The widget is a mirror; a failed refresh must not touch playback.
        }
    }

    /**
     * Ticks the position while playback advances. Started on the transition into
     * playing and cancelled on pause, so an idle player costs nothing.
     */
    private fun startProgressLoop() {
        // Both gates have to hold: playback advancing *and* somebody reading the
        // value. See [progressObserved].
        if (!progressObserved) return
        if (progressJob?.isActive == true) return
        progressJob = scope.launch {
            while (isActive) {
                // 主线程可能在这两次 tick 之间动过播放器；线程断言失败就停表，不让
                // 异常从 app scope 的协程里抛出去。
                val next = try {
                    if (!controller.isPlaying) break
                    PlaybackProgress(
                        positionMs = controller.currentPosition.coerceAtLeast(0L),
                        durationMs = controller.duration.coerceAtLeast(0L),
                    )
                } catch (e: IllegalStateException) {
                    Log.d(TAG, "progress loop stopped", e)
                    break
                }
                _progress.value = next
                delay(PROGRESS_INTERVAL_MS)
            }
        }
    }

    private fun stopProgressLoop() {
        progressJob?.cancel()
        progressJob = null
        // The final position after a pause or a stop still has to reach the UI;
        // `refresh()` in the same event pass covers it when the player reports one.
        playerCall("stopProgressLoop") { mediaController ->
            _progress.update { current ->
                PlaybackProgress(
                    positionMs = mediaController.currentPosition.coerceAtLeast(0L),
                    durationMs = mediaController.duration.takeIf { it > 0L } ?: current.durationMs,
                )
            }
        }
    }

    /**
     * 队列项 = 身份 + 位置 + 元数据。
     *
     * 元数据必须自己挂：这里直接对播放器 `setMediaItems`，绕过了
     * `MediaSession.Callback.onAddMediaItems`，会话不会再替我们补一次；挂上了才有
     * 通知栏的标题、锁屏信息和封面。
     *
     * 封面 URI 用音频文件本身，不是已废弃的
     * `content://media/external/audio/albumart/<id>`（API 29 起弃用、之后不可靠）。
     * [ArtworkBitmapLoader] 用 `ContentResolver.loadThumbnail` 取内嵌图片，和 App 内
     * 的封面加载走同一条路。
     */
    private fun Track.toMediaItem(): MediaItem = MediaItem.Builder()
        .setMediaId(id.toString())
        .setUri(uri)
        .setMediaMetadata(toMediaMetadata(context))
        .build()

    companion object {
        private const val TAG = "PlayerController"
        private const val PROGRESS_INTERVAL_MS = 500L
    }
}

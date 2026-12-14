package com.milan.music.play

import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.upstream.DefaultAllocator
import com.milan.music.diag.AudioPipeline
import com.milan.music.diag.classifyPlaybackFailure
import com.milan.music.diag.stuckDetailOf

/**
 * 播放器本身。归**进程**，不归 Service。
 *
 * ## 为什么所有权在进程
 *
 * 这个 App 只有一个进程、一台播放器、一个用户。UI 要响，需要的是一次方法调用；
 * 音频要在息屏/后台继续，需要的才是一个前台 Service。这两件事被混在一起之后，
 * "能不能播"就等于"服务能不能起来"：
 *
 * * 后台禁止 `startService`（`BackgroundServiceStartNotAllowedException`），
 *   于是回到前台那一瞬间的恢复播放会失败；
 * * 服务随客户端绑定/解绑生死，客户端又握在会话握手里；
 * * 会话握手一旦被谁静默拒掉，界面就永远等不到播放器。
 *
 * 把播放器放在进程级之后，依赖方向就正过来了：起播是一次同步调用，永远不等待；
 * Service 变成**由播放状态驱动**的系统集成外壳（通知栏、锁屏、蓝牙、前台保活），
 * 它起不来最多丢通知，不会丢声音。
 *
 * ## 线程
 *
 * `ExoPlayer` 只能在创建它的线程上调用。这里在 `AppContainer` 里、主线程上构造，
 * 之后所有调用也都发生在主线程（UI、Service 的 `onCreate`）。
 */
@OptIn(UnstableApi::class)
class PlaybackEngine(context: Context) {

    private val appContext = context.applicationContext

    /**
     * The sample-buffer pool handed to [DefaultLoadControl].
     *
     * 池子跟播放器同寿（进程级），所以"后台且没在播就归还内存"这件事只能由外部
     * 显式调用 [releaseBufferPool] 来表达；`DefaultLoadControl` 会在下一次
     * `onTracksSelected` 时把目标大小设回去，是一次可逆的释放。
     */
    private val allocator = DefaultAllocator(
        /* trimOnReset = */ false,
        /* individualAllocationSize = */ C.DEFAULT_BUFFER_SEGMENT_SIZE,
    )

    /**
     * 每一次"哪条解码路径真的生效了"的证据。
     *
     * 这些数字是缓冲参数、float 输出、解码器排序这些决定的唯一实证来源，和 UI 与
     * Service 的关系无关，所以跟播放器一起常驻，不随服务重建而重复挂载。
     */
    private val audioPipelineListener = object : AnalyticsListener {
        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            Log.i(TAG, "audio decoder=$decoderName initMs=$initializationDurationMs")
        }

        /**
         * The format the renderer actually hands to `AudioTrack`.
         *
         * `setEnableAudioFloatOutput(true)` is a request; this line is the
         * result. `pcm=s16` on a 24-bit source means the flag was ignored on
         * this device, which is otherwise indistinguishable from it working.
         */
        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            AudioPipeline.recordInput(
                sampleRate = format.sampleRate,
                channelCount = format.channelCount,
                pcmEncoding = format.pcmEncoding,
            )
        }

        /**
         * The only measurement behind the buffer parameters.
         *
         * `bufferMs` separates a short decoder hiccup from a storage stall, and
         * that distinction is what decides whether `MIN_BUFFER_MS` or the byte
         * cap is the term to change. Fires only on an actual underrun.
         */
        override fun onAudioUnderrun(
            eventTime: AnalyticsListener.EventTime,
            bufferSize: Int,
            bufferSizeMs: Long,
            elapsedSinceLastFeedMs: Long,
        ) {
            AudioPipeline.recordUnderrun(bufferSize, bufferSizeMs, elapsedSinceLastFeedMs)
        }
    }

    /**
     * Playback errors used to be silent: ExoPlayer stopped and the UI just
     * looked "paused". The classification keeps them attributable: a stuck player
     * arrives as ERROR_CODE_UNEXPECTED with a StuckPlayerException in its cause,
     * and logging only the code would file it under "unknown" forever.
     *
     * Nothing here retries. ExoPlayer does not retry by itself either, and the one
     * case where a retry would be actively harmful is exactly the one this
     * classification exists for (see PlaybackFailure.autoRetryAllowed).
     */
    private val errorLoggingListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val failure = classifyPlaybackFailure(
                errorCodeName = error.errorCodeName,
                stuck = stuckDetailOf(error),
            )
            Log.e(
                TAG,
                "playback error ${failure.describe()} " +
                    "autoRetry=${failure.autoRetryAllowed} " +
                    "pos=${player.currentPosition}ms " +
                    "media=${player.currentMediaItem?.mediaId} " +
                    "cause=${error.cause}",
            )
        }
    }

    /**
     * Float output keeps 24-bit sources at full precision instead of truncating
     * to 16-bit integers. Devices that cannot take float PCM fall back on their
     * own; this only removes the artificial ceiling.
     *
     * Offload is off (see below), so ExoPlayer always builds a MediaCodec and this
     * ranking runs on every track instead of on a fallback path.
     * See InProcessCodecSelector for why only the software tier gets reordered.
     *
     * Offload is *not* configured here: since Media3 1.11 the renderers factory
     * no longer owns that switch and the old setEnableAudioOffload() is gone — the
     * mode lives in the player's TrackSelectionParameters, left at its default.
     * Decoder fallback is off by default in media3, and with it off
     * MediaCodecRenderer only ever attempts `decoderInfos.get(0)`. Combined with a
     * selector that reorders the platform list, that turns a *preference* into the
     * only candidate: one `configure()` failure on the promoted in-process decoder
     * ends in ExoPlaybackException with no retry, where the stock ordering would
     * have walked on to the next decoder. Turning it on restores that walk.
     */
    private val renderersFactory = DefaultRenderersFactory(appContext)
        .setMediaCodecSelector(InProcessCodecSelector)
        .setEnableDecoderFallback(true)
        .setEnableAudioFloatOutput(true)

    /**
     * Time-based buffering is unchanged; [ByteCappedLoadControl] layers a byte
     * ceiling on top of it so a 30-second window cannot mean 17 MB on a 24-bit
     * file. The floor is shared with the delegate on purpose: the cap is not
     * allowed to shrink the buffer below it.
     *
     * 池子的 `trimOnReset = false` 是刻意的：`DefaultLoadControl` 自己建池子时用
     * `trimOnReset = true`，`reset()` 会把目标大小打到 0，每次换曲都释放整池
     * （30 秒 FLAC ≈ 5.3 MB，82 个 64 KB 段），下一首再重新分配。段大小必须保持
     * 平台默认值，因为 `trim()` 按整段工作，改了会让字节记账和 `DefaultLoadControl`
     * 的预期漂移。
     */
    private val loadControl = ByteCappedLoadControl(
        delegate = DefaultLoadControl.Builder()
            .setAllocator(allocator)
            .setBufferDurationsMs(
                /* minBufferMs = */ MIN_BUFFER_MS,
                /* maxBufferMs = */ MAX_BUFFER_MS,
                /* bufferForPlaybackMs = */ 120,
                /* bufferForPlaybackAfterRebufferMs = */ 500,
            )
            .build(),
        allocator = allocator,
        byteCap = ByteCappedLoadControl.DEFAULT_BYTE_CAP,
        minBufferUs = MIN_BUFFER_MS * 1_000L,
    )

    /** 进程里唯一那台播放器。 */
    val player: ExoPlayer = ExoPlayer.Builder(appContext)
        .setRenderersFactory(renderersFactory)
        // Default buffer targets streaming; local files can start almost
        // immediately, so the rebuffer threshold is cut from 2.5 s to 120 ms.
        // This is the only term in first-play latency that is actually ours:
        // reading a local file costs a few ms and decoder init 10-50 ms, while
        // everything below this number is pure waiting before the first frame.
        // It costs no memory, only slack against a slow storage read.
        .setLoadControl(loadControl)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            true,
        )
        // Hold a partial wake lock (WAKE_LOCK is declared) so playback keeps
        // running while the screen is off; without it some OEMs stall the
        // decoder thread once the device dozes.
        //
        // Media3 1.9 release notes say this is now the default and the call can
        // be dropped. By value that is true in 1.11.1 — but only as a side
        // effect: with `wakeModeSet == false`, `ExoPlayerImpl` enables the wake
        // lock iff `Builder.experimentalEnableStuckPlayingDetection` is true,
        // because the flag is what decides whether the four stuck-detection
        // timeouts are finite. That is an *experimental* default standing in for
        // a power contract: flipping it, or setting any single stuck timeout to
        // MAX_VALUE, turns the wake lock off silently and the only symptom is
        // playback stalling in doze. So the value stays explicit. This is also
        // the app's only wake lock handling — no WakeLockManager, no manual
        // acquire/release.
        .setWakeMode(C.WAKE_MODE_LOCAL)
        .setHandleAudioBecomingNoisy(true)
        .build()
        .also { player ->
            // Warm the head of the next queue item so a skip does not have to wait
            // for its first samples. The unit is microseconds; the default value is
            // Long.MIN_VALUE + 1, a sentinel that disables preloading entirely, so
            // this has to be set explicitly. Five seconds of *compressed* samples is
            // a few hundred KB (FLAC ~0.6 MB) — it is the prep work only, no decoder
            // is built. This is deliberately not PreloadMediaSource: that one keeps a
            // second MediaPeriod plus its own looper per preloaded item and exists for
            // list preview / audition, which this app does not do.
            player.setPreloadConfiguration(ExoPlayer.PreloadConfiguration(5_000_000L))
            player.addAnalyticsListener(audioPipelineListener)
            player.addListener(errorLoggingListener)
        }

    /**
     * Returns every free sample-buffer segment to the heap.
     *
     * Called when the app is backgrounded with nothing playing: keeping 1-5 MB of
     * 64 KB segments reserves memory for a restart that may never come. Reversible —
     * `DefaultLoadControl` sets the real target again on the next `onTracksSelected`.
     */
    fun releaseBufferPool() {
        allocator.setTargetBufferSize(0)
    }

    private companion object {
        const val TAG = "PlaybackEngine"

        /**
         * Time-based buffering floor. Tuned against local-file reads: below this the
         * byte cap closes first on high-bitrate files, above it a skip's first samples
         * are ready later than the decoder needs them.
         */
        const val MIN_BUFFER_MS = 15_000
        const val MAX_BUFFER_MS = 30_000
    }
}

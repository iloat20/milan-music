package com.milan.music.play

/**
 * 会话宿主（[PlaybackService]）掉线后的重试节奏。
 *
 * 播放器归进程，服务只是通知栏/锁屏/前台保活的宿主：服务被系统回收时歌照放，但
 * 通知栏里的播放器会消失（2026-12-15 用户反馈"放着歌，通知栏的播放器还会消失"）。
 * 控制器通过 [PlayerController.onSessionHostStopped] 知道宿主没了，在播放仍继续时
 * 按这张表重新请求：
 *
 *  · 起步快（500ms）：服务刚被回收的瞬时重试，赶上系统/内存压力过去；
 *  · 封顶 30s：后台启动受限时 `startService` 每次都会抛 `BackgroundServiceStartNotAllowedException`，
 *    重试不能把日志刷成洪水，也不能让 CPU 一直醒着；
 *  · 播放一停（`playWhenReady` 变 false）重试立刻收手；用户回前台时
 *    [PlayerController.onUiStarted] 会再补一次，那条路径不受后台启动限制。
 */
internal fun sessionHostRetryDelayMs(attempt: Int): Long = when {
    attempt <= 0 -> 500L
    attempt == 1 -> 1_000L
    attempt == 2 -> 2_000L
    attempt == 3 -> 4_000L
    attempt == 4 -> 8_000L
    attempt == 5 -> 15_000L
    else -> 30_000L
}

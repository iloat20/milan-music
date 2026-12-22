package com.milan.music.play

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2026-12-15 真机：放着歌切到别的应用，系统媒体控件卡片显示"未在播放"，音乐却还在响。
 *
 * 根因不在通知刷新次数，也不在前台服务超时：界面改成进程级播放器后不再有
 * `MediaController` 绑定服务，media3 的 `onGetSession()` 永远不会被调用，而
 * `MediaSessionService.addSession` 只在控制器连接时才会自动执行。会话没被服务
 * 收编，`MediaNotificationManager` 就看不到它：通知不创建、`startForeground`
 * 不调用。播放器在进程里照常出声，但应用一退后台，系统媒体控件就只剩"未在播放"。
 *
 * 这一条守住修复的第一块砖：`onCreate` 建好会话后必须显式 `addSession`。
 */
class SessionRegistrationTest {

    @Test
    fun `onCreate registers the built session with the service`() {
        val create = onCreateBody(serviceSource())
        val buildAt = create.indexOf("MediaLibrarySession.Builder(")
        val addAt = create.indexOf("addSession(")
        assertTrue("onCreate 里找不到 MediaLibrarySession.Builder", buildAt >= 0)
        assertTrue(
            "会话必须显式 addSession：界面不走 MediaController 绑定，onGetSession 不会触发；" +
                "缺这一步就没有媒体通知与前台服务（通知栏/系统媒体控件消失，但歌还在放）",
            addAt > buildAt,
        )
    }

    @Test
    fun `the favorite button passes its drawable as a custom icon resource`() {
        // 2026-12-15 vc101 闪退：CommandButton.Builder(int) 收的是 media3 图标常量，
        // 把 R.drawable.* 传进去会让 iconResId=0，媒体通知控制器连接后
        // createPlaybackStateCompat 构建平台 CustomAction 时抛
        // IllegalArgumentException: You must specify an icon resource id to build a CustomAction。
        val source = serviceSource()
        val button = source.substringAfter("private fun favoriteButton(").substringBefore("build()")
        assertTrue(
            "favoriteButton 必须用 Builder(CommandButton.ICON_UNDEFINED)（无参 Builder 在 1.11 已废弃）",
            button.contains("CommandButton.Builder(CommandButton.ICON_UNDEFINED)"),
        )
        assertTrue(
            "favoriteButton 必须通过 setCustomIconResId 传 drawable 资源",
            button.contains("setCustomIconResId("),
        )
        assertTrue(
            "不能把 R.drawable.* 传给 CommandButton.Builder(int)",
            !button.contains("CommandButton.Builder(R.drawable") &&
                !button.contains("CommandButton.Builder(\n"),
        )
    }

    private fun onCreateBody(source: String): String {
        val marker = "    override fun onCreate()"
        val start = source.indexOf(marker)
        assertTrue("找不到 PlaybackService.onCreate", start >= 0)
        // 类成员缩进是 4 个空格；onCreate 里嵌套的 Player.Listener 覆写是 12 个空格，
        // 不能拿 "override fun " 直接切。
        val nextMember = source.indexOf("\n    override fun ", start + marker.length)
        return if (nextMember > start) source.substring(start, nextMember) else source.substring(start)
    }

    /**
     * Gradle 跑单测时工作目录是 `app/`，IDE 里可能是仓库根；两个候选都试，
     * 找不到就让断言失败而不是静默通过。
     */
    private fun serviceSource(): String {
        val file = listOf(
            File("src/main/java/com/milan/music/play/PlaybackService.kt"),
            File("app/src/main/java/com/milan/music/play/PlaybackService.kt"),
        ).firstOrNull { it.isFile }
        assertTrue("找不到 PlaybackService.kt（cwd=${File("").absolutePath}）", file != null)
        return file!!.readText()
    }
}

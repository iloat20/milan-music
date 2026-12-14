package com.milan.music.diag

import android.content.Context
import androidx.core.content.edit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 会话初始化与连接的时间线，落 SharedPreferences，跨进程死亡保留。
 *
 * 为什么不是 `Log`：这条时间线要在**没有 adb、没有崩溃对话框**的真机上取证。
 * `Log.w` 落到用户手里等于不存在。为什么不是 DataStore：这里最需要记下来的
 * 恰恰是 `onCreate` 抛异常、进程随后被杀的那一次写，而 DataStore 是异步的、
 * 走 IO 协程；失败行因此走 `SharedPreferences.commit()` 同步落盘（几毫秒），
 * 正常事件走 `apply()`，不把 fsync 塞进每次冷启动。
 *
 * 只保留最近几行：这是取证，不是日志系统。
 */
object SessionTrace {

    private const val PREFS = "session_trace"
    private const val KEY = "lines"
    private const val MAX_LINES = 10
    private val STAMP = SimpleDateFormat("HH:mm:ss", Locale.US)

    /** 记一行。失败静默：取证代码不能反过来成为新的崩溃点。 */
    fun record(context: Context, message: String) {
        try {
            val prefs = prefs(context)
            val previous = prefs.getString(KEY, null).orEmpty()
                .lines()
                .filter { it.isNotBlank() }
            val stamp = synchronized(STAMP) { STAMP.format(Date()) }
            val lines = (previous + "$stamp $message").takeLast(MAX_LINES)
            // 正常路径不 fsync：每个服务生命周期有五六条正常事件，主线程上每次都
            // commit 等于把 disk I/O 塞进冷启动。失败行仍然同步落盘 —— 那正是
            // "进程马上被杀、只剩这一行"的场景。
            val sync = message.contains("failed") || message.contains("rejected")
            prefs.edit(commit = sync) { putString(KEY, lines.joinToString("\n")) }
        } catch (_: Exception) {
            // Evidence code must never become the next crash source.
        }
    }

    /**
     * 最近几行，**最新的在最前**。
     *
     * 顺序反过来的理由很实际：界面上那块地方只够看六行，而真正要看的永远是最后发生
     * 什么。按时间正序放，8 行的上限先把尾巴吃掉，屏幕上一个省略号把答案切掉了。
     */
    fun read(context: Context): String? = runCatching {
        prefs(context).getString(KEY, null)
            ?.lines()
            ?.filter { it.isNotBlank() }
            ?.takeLast(6)
            ?.reversed()
            ?.joinToString("\n")
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

package com.milan.music.diag

import android.content.Context
import androidx.core.content.edit
import com.milan.music.BuildConfig

/**
 * 未捕获异常落盘，供没有 adb / 没有系统崩溃弹窗的真机取证。
 *
 * 2026-12-15 用户装上 vc101 后反馈"打开就闪退，没弹窗，直接退回桌面"。HyperOS
 * 对反复崩溃的应用可能不再弹系统对话框，`Log.e` 也随之消失；这里在主线程被
 * 系统终止之前把栈同步写进 SharedPreferences，下一次启动时首页把栈显示出来。
 *
 * 只在**同一个版本号**内显示：记录时带上 BuildConfig.VERSION_CODE，跨版本安装后
 * 旧栈自动作废，不需要用户手动清理。同一版本内不读后即清 —— 如果每次打开都崩，
 * 用户每次打开都能看到同一条栈，而不是只有第二次能看到。
 */
internal object CrashTrace {

    private const val PREFS = "crash_trace"
    private const val KEY = "stack"
    private const val KEY_VERSION = "version"
    private const val MAX_CHARS = 2500
    private const val MAX_FRAMES = 14
    private const val MAX_CAUSE_FRAMES = 5

    /**
     * 安装全局未捕获异常处理器；安装前的异常照旧交给系统处理。
     *
     * 只在 Application.onCreate 最前面调用一次。处理器里所有操作都包在 runCatching
     * 里：取证代码不能成为新的崩溃源。
     */
    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                record(appContext, thread, error)
            } catch (_: Throwable) {
                // 取证失败不能盖住原始崩溃；处理器必须继续把异常交回给系统。
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun record(context: Context, thread: Thread, error: Throwable) {
        val text = formatCrash(thread.name, error)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
            putString(KEY, text)
            putInt(KEY_VERSION, BuildConfig.VERSION_CODE)
        }
    }

    /** 当前版本记录下的最近一条崩溃栈；旧版本的记录直接清掉。 */
    fun take(context: Context): String? = runCatching {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val version = prefs.getInt(KEY_VERSION, -1)
        if (version != BuildConfig.VERSION_CODE) {
            if (version != -1) {
                prefs.edit(commit = true) {
                    remove(KEY)
                    remove(KEY_VERSION)
                }
            }
            return@runCatching null
        }
        prefs.getString(KEY, null)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /**
     * 纯函数形式的栈格式化：首行是线程 + 异常类型 + message，随后是前
     * [MAX_FRAMES] 帧与应用层 cause 链，超长截断到 [MAX_CHARS]。
     */
    internal fun formatCrash(threadName: String, error: Throwable): String {
        val text = buildString {
            append(threadName).append(' ')
            append(error.javaClass.name)
            error.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it.take(300)) }
            append('\n')
            error.stackTrace.take(MAX_FRAMES).forEach { frame ->
                append("  at ").append(frame).append('\n')
            }
            var cause = error.cause
            var depth = 0
            while (cause != null && depth < 3) {
                append("Caused by: ").append(cause.javaClass.name)
                cause.message?.takeIf { it.isNotBlank() }?.let {
                    append(": ").append(it.take(200))
                }
                append('\n')
                cause.stackTrace.take(MAX_CAUSE_FRAMES).forEach { frame ->
                    append("  at ").append(frame).append('\n')
                }
                cause = cause.cause
                depth++
            }
        }
        return text.take(MAX_CHARS)
    }
}

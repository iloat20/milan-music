package com.milan.music.diag

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 无 crash 对话框的机型上，落盘栈是唯一证据：首行必须带上线程、异常类型与
 * message，后面跟着帧和 cause；超长栈必须截断，不能把整段都写进 prefs。
 */
class CrashTraceTest {

    @Test
    fun `format keeps thread exception message frames and cause`() {
        val root = IllegalStateException("boom-root")
        val error = RuntimeException("session failed", root)
        val text = CrashTrace.formatCrash("main", error)

        assertTrue("缺少线程名：$text", text.startsWith("main java.lang.RuntimeException: session failed"))
        assertTrue("缺少栈帧：$text", text.contains("at com.milan.music.diag.CrashTraceTest"))
        assertTrue("缺少 cause：$text", text.contains("Caused by: java.lang.IllegalStateException: boom-root"))
    }

    @Test
    fun `format truncates oversized stacks`() {
        val deep = RuntimeException("deep")
        deep.stackTrace = Array(500) {
            StackTraceElement("com.milan.music.Fake", "frame$it", "Fake.kt", it + 1)
        }
        val text = CrashTrace.formatCrash("main", deep)
        assertTrue("长度应被截断到 2500 字符以内，实际 ${text.length}", text.length <= 2500)
        assertTrue("首行不能丢：$text", text.startsWith("main java.lang.RuntimeException: deep"))
    }
}

package com.milan.music.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionHostPolicyTest {

    @Test
    fun `first retry comes quickly so a recycled host returns within half a second`() {
        // 服务刚被系统回收时最常见的是一次瞬时抖动；第一档必须够快，否则用户是在
        // 下拉通知栏的时候才发现播放器已经没了。
        assertEquals(500L, sessionHostRetryDelayMs(0))
        assertEquals(1_000L, sessionHostRetryDelayMs(1))
    }

    @Test
    fun `retry delay never decreases and caps at thirty seconds`() {
        val delays = (0..12).map(::sessionHostRetryDelayMs)
        delays.zipWithNext().forEach { (near, far) ->
            assertTrue("retry delay shrank: $near -> $far", far >= near)
        }
        assertEquals("封顶 30s", 30_000L, delays.last())
        // 负的 attempt（调用方算错）不能返回 0 或负数，否则退化成忙等。
        assertEquals(500L, sessionHostRetryDelayMs(-1))
    }

    @Test
    fun `the first five steps back off by doubling before capping`() {
        // 500 → 1s → 2s → 4s → 8s → 15s → 30s：不超过 1 分钟就能试到 6 次，同时
        // 一分钟之后的长期等待稳定在 30s 一档。
        assertEquals(
            listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L),
            (0..4).map(::sessionHostRetryDelayMs),
        )
    }
}

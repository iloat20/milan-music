package com.milan.music.data.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BitmapBudget.slice] 的纯算术契约：`(total * numerator / denominator).coerceAtLeast(1)`，
 * 向下截断取整、下限 1 字节、大 total 走 long 乘法不溢出。
 */
class BitmapBudgetSliceTest {

    @Test
    fun wholeRatioIsExact() {
        val total = 32 * 1024 * 1024
        assertEquals(16 * 1024 * 1024, BitmapBudget.slice(total, 16, 32))
    }

    @Test
    fun zeroNumeratorFloorsAtOne() {
        assertEquals(1, BitmapBudget.slice(32 * 1024 * 1024, 0, 32))
    }

    @Test
    fun hugeTotalDoesNotOverflow() {
        val result = BitmapBudget.slice(Int.MAX_VALUE, 1, 2)
        assertTrue("大 total 切片必须为正，实际 $result", result > 0)
        assertEquals(Int.MAX_VALUE / 2, result)
    }

    @Test
    fun tinyTotalStillAtLeastOne() {
        assertEquals(1, BitmapBudget.slice(1, 1, 1))
        assertEquals(1, BitmapBudget.slice(1, 0, 1))
    }

    @Test
    fun remainderIsTruncatedNotRounded() {
        // 7/2 = 3.5：向下截断得 3，四舍五入得 4。
        assertEquals(3, BitmapBudget.slice(7, 1, 2))
        // 20/3 = 6.67：向下截断得 6，四舍五入得 7。
        assertEquals(6, BitmapBudget.slice(20, 1, 3))
    }
}

package com.milan.music.ui.theme

import androidx.compose.ui.graphics.Color
import kotlin.math.pow
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 深浅两套配色表的文字/前景对比度契约（WCAG 2.1）。
 *
 * 断言直接读 [LightColors] / [DarkColors] 里真正生效的那组值，不在测试里复制一份
 * 颜色数值 —— 复制数值的测试改主题不会变红，等于只测了测试自己。
 *
 * 门槛：
 *  - 正文与主要前景 ≥ 4.5:1（WCAG 2.1 AA 普通文本）；
 *  - 深色表正文 ≥ 7:1（AAA 普通文本），口径与 [DarkThemeToneTest] 一致；
 *  - 次要文字 ≥ 4.5:1。
 *
 * 2026-12-10：浅色 `onPrimary` 原为 White(#FFFFFF) 对 Amber(#BE9743) 仅 2.73:1，
 * 不达标；改为 Ink(#2A2419) 后为 5.64:1。深色 `onPrimary` 对 AmberBright 9.92:1，
 * 一直达标，这条是防回归。
 */
class LightThemeContrastTest {

    @Test
    fun lightOnPrimaryMeetsAaContrast() {
        val ratio = contrastRatio(LightColors.onPrimary, LightColors.primary)
        assertTrue("浅色 onPrimary 对 primary 只有 $ratio:1，须 ≥4.5:1（WCAG 2.1 AA）。", ratio >= 4.5f)
    }

    @Test
    fun darkOnPrimaryMeetsAaContrast() {
        val ratio = contrastRatio(DarkColors.onPrimary, DarkColors.primary)
        assertTrue("深色 onPrimary 对 primary 只有 $ratio:1，须 ≥4.5:1（WCAG 2.1 AA）。", ratio >= 4.5f)
    }

    @Test
    fun lightBodyTextPairsMeetAaContrast() {
        val background = contrastRatio(LightColors.onBackground, LightColors.background)
        assertTrue("浅色 onBackground 对 background 只有 $background:1，须 ≥4.5:1。", background >= 4.5f)

        val surface = contrastRatio(LightColors.onSurface, LightColors.surface)
        assertTrue("浅色 onSurface 对 surface 只有 $surface:1，须 ≥4.5:1。", surface >= 4.5f)

        val muted = contrastRatio(LightColors.onSurfaceVariant, LightColors.surface)
        assertTrue("浅色 onSurfaceVariant 对 surface 只有 $muted:1，须 ≥4.5:1。", muted >= 4.5f)
    }

    @Test
    fun darkBodyTextPairsMeetContrast() {
        val background = contrastRatio(DarkColors.onBackground, DarkColors.background)
        assertTrue("深色 onBackground 对 background 只有 $background:1，须 ≥7:1（AAA 正文）。", background >= 7f)

        val surface = contrastRatio(DarkColors.onSurface, DarkColors.surface)
        assertTrue("深色 onSurface 对 surface 只有 $surface:1，须 ≥7:1（AAA 正文）。", surface >= 7f)

        val muted = contrastRatio(DarkColors.onSurfaceVariant, DarkColors.surface)
        assertTrue("深色 onSurfaceVariant 对 surface 只有 $muted:1，须 ≥4.5:1。", muted >= 4.5f)
    }

    private fun luminance(color: Color): Float {
        fun channel(c: Float): Float =
            if (c <= 0.03928f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
        return 0.2126f * channel(color.red) +
            0.7152f * channel(color.green) +
            0.0722f * channel(color.blue)
    }

    private fun contrastRatio(a: Color, b: Color): Float {
        val la = luminance(a) + 0.05f
        val lb = luminance(b) + 0.05f
        return if (la > lb) la / lb else lb / la
    }
}

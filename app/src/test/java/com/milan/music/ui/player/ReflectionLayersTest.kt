package com.milan.music.ui.player

import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 模糊阶梯与镜面过渡的规格测试。
 *
 * 这里守的不是"好看"，而是**接缝在结构上不可能出线**的那几条前提。2026-10-23 的
 * 十轮返工每一条都能对应到这里的一个断言，所以每条都写了红态的现场。
 */
class ReflectionLayersTest {

    /** 一个"够高"的倒影，几何上不会和阶梯末级打架。 */
    private val height = 429.dp

    private fun node(height: Dp = this.height): Dp = CoverRamp + height

    @Test
    fun `blur ramp climbs strictly`() {
        // 半径与位置都必须单调。任一处回退都会让某一级被另一级吞掉，
        // 视觉上就是"糊度往回跳一下"。
        val radii = BlurRamp.map { it.radius.value }
        val at = BlurRamp.map { it.at.value }
        assertEquals(radii.sorted(), radii)
        assertEquals(at.sorted(), at)
        assertTrue("第一级必须是清晰（半径 0）：它由封面本体承担", radii.first() == 0f)
        radii.zipWithNext().forEach { (near, far) ->
            assertTrue("radius must grow: $near -> $far", far > near)
        }
    }

    @Test
    fun `the ladder keeps four stops and the mirror line is sharp`() {
        // 剖面锚点 4 个（2026-12-10 起它们是渐进模糊的渐变 stop，不再是绘制层数）。
        // 加一级不会有任何编译或运行期提示，而每一级都改变模糊分布 —— 只有真机
        // 截图会说出来，而那时已经找不到是哪次改动加的了。
        assertEquals("剖面锚点数", 4, BlurRamp.size)
        assertEquals(listOf(0f, 12f, 24f, 34f), BlurRamp.map { it.radius.value })

        // **封面侧不许再有过渡带**（用户 2026-10-27）：真正要守的是**阶梯起点**。
        // 第 84 批起 `CoverRamp` 不再是过渡带，而是出血（= 最大模糊半径），变大不糊封面；
        // 但起点一旦回到负数，"封面底部那条条状模糊"就回来了。
        assertEquals("阶梯起点必须在镜面线", 0.dp, BlurRamp.first().at)
        assertEquals("镜面线处必须清晰", 0.dp, BlurRamp[SeamStopIndex].radius)

        // 等效曲线：0dp 清晰 → 16dp 糊到 12dp → 64dp 到 24dp → 160dp 到 34dp。
        // 前两段是**清晰层的让位距离**（第 83 批从 32dp 收短到 16dp）：它决定倒影顶端
        // 有多少内容还读得出原样，是用户"倒影顶端太清楚"那条反馈的唯一旋钮。
        assertEquals(0f, blurAt(0.dp).value, 0.01f)
        assertEquals(12f, blurAt(16.dp).value, 0.01f)
        assertEquals(24f, blurAt(64.dp).value, 0.01f)
        assertEquals(34f, blurAt(160.dp).value, 0.01f)
        assertEquals(6f, blurAt(8.dp).value, 0.01f)
    }

    @Test
    fun `adjacent steps differ by less than a factor of three`() {
        // 相邻两级差得越远，交接处越像"换了一层" —— 那正是上一版被否掉的重影感。
        val radii = BlurRamp.map { it.radius.value }.filter { it > 0f }
        radii.zipWithNext().forEach { (near, far) ->
            assertTrue("$near -> $far 跳得太狠", far / near < 3f)
        }
    }

    @Test
    fun `blur only ever grows across the mirror line`() {
        // 从封面的过渡带顶端一路量到倒影深处，等效半径必须单调不减：
        // 用户要的是"封面的模糊和倒影的模糊一起慢慢增强"，中间任何回落都是一道坎。
        var last = -1f
        var y = BlurRamp.first().at
        while (y <= BlurRamp.last().at) {
            val r = blurAt(y).value
            assertTrue("blur fell back at $y: $last -> $r", r >= last - 1e-4f)
            last = r
            y += 4.dp
        }
    }

    @Test
    fun `the mirror line owns a step of its own`() {
        // 镜面线必须落在一级的正中间，而不是两级之间：落了才谈得上"这里的内容由
        // 恰好一个图层决定"。第 82 批起它就是阶梯的第 0 级 —— 半径 0，也就是清晰镜像。
        assertEquals("镜面线必须是第 0 级", 0, SeamStopIndex)
        assertEquals(0f, BlurRamp[SeamStopIndex].at.value, 1e-4f)
        assertEquals(BlurRamp[SeamStopIndex].radius, blurAt(0.dp))
        assertEquals("镜面处不许有模糊", 0.dp, blurAt(0.dp))
    }

    @Test
    fun `progressive stops follow the blur ramp profile`() {
        // 2026-12-10 起倒影是"单层 + 连续半径渐变"：[BlurRamp] 剖面经 [progressiveStops]
        // 换算成渐变锚点。每个锚点的半径必须等于剖面在该处的值 —— 换算错了，
        // 画面糊度分布就和第 82~83 批校准的不一样。
        for (bottom in listOf(128.dp, 160.dp, 200.dp, 400.dp)) {
            val stops = progressiveStops(bottom)
            for (stop in stops) {
                if (stop.fraction == 0f) continue
                val y = (stop.fraction * (CoverRamp + bottom).value) - CoverRamp.value
                assertEquals(
                    "bottom=$bottom fraction=${stop.fraction} 处半径应等于剖面值",
                    blurAt(y.dp).value,
                    stop.radius.value,
                    0.5f,
                )
            }
        }
    }

    @Test
    fun `progressive fractions climb from node top to node bottom`() {
        // 库契约：stop 2..16 个、fraction 在 0..1、按 fraction 稳定排序。
        // 这里再钉一层自己的：严格递增（同 fraction 会画出台阶）且首尾封口。
        for (bottom in listOf(24.dp, 128.dp, 160.dp, 400.dp)) {
            val stops = progressiveStops(bottom)
            assertTrue("bottom=$bottom stop 数 ${stops.size} 低于库下限 2", stops.size in 2..16)
            assertEquals("必须从节点顶（fraction 0）起", 0f, stops.first().fraction, 1e-4f)
            assertEquals("必须到节点底（fraction 1）收", 1f, stops.last().fraction, 1e-4f)
            for (i in 1 until stops.size) {
                assertTrue(
                    "bottom=$bottom fraction 必须严格递增：${stops[i - 1].fraction} -> ${stops[i].fraction}",
                    stops[i].fraction > stops[i - 1].fraction,
                )
            }
        }
    }

    @Test
    fun `the bleed and the seam stay unblurred`() {
        // 两个零半径点缺一不可：
        //  · fraction 0 = 出血区顶 —— 糊了就会在封面上压出模糊带（第 82 批）；
        //  · 镜面线 = 接缝 —— 两侧清晰度相等是缝不显形的唯一凭据，改成非零就是
        //    一道清晰度断崖（第 54 批九轮返工的起点）。
        for (bottom in listOf(128.dp, 200.dp)) {
            val stops = progressiveStops(bottom)
            val node = (CoverRamp + bottom).value
            assertEquals("出血顶端必须零半径", 0.dp, stops.first().radius)
            val seamFraction = CoverRamp.value / node
            val seam = stops.first { it.fraction >= seamFraction - 1e-4f }
            assertEquals("镜面线处必须零半径", 0.dp, seam.radius)
            // 镜面线之前不许出现非零半径：出血区里画的是封面本体，任何糊度都会压到封面上。
            for (stop in stops) {
                if (stop.fraction < seamFraction - 1e-4f) {
                    assertEquals("出血区 ${stop.fraction} 处必须零半径", 0.dp, stop.radius)
                }
            }
        }
    }

    @Test
    fun `the radius climbs away from the seam quickly`() {
        // 第 83 批（用户 2026-10-27："倒影顶端太清楚"）：剖面从 0 升起的距离是这里
        // **唯一**能动的旋钮。升起太慢，镜下一大段是未模糊的真实镜像，封面底部那条
        // 深色斜边被原样倒过来 —— "封面底部又复制了一份"；升起太快（把首级半径
        // 提上去）就是清晰度断崖。守的是 8~20dp 这个带。
        val handover = BlurRamp[1].at
        assertTrue("剖面起升超过 20dp：${handover.value}", handover <= 20.dp)
        assertTrue("剖面起升太慢，镜下没有真实镜像的过渡：${handover.value}", handover >= 8.dp)
        assertEquals("镜面线处必须是真实镜像", 0.dp, BlurRamp[SeamStopIndex].radius)
    }

    @Test
    fun `the ladder starts exactly at the mirror line`() {
        // 阶梯起点 = 镜面线 = 0dp。大于 0 就是"封面底部又被糊了一段"，
        // 小于 0 就是过渡带压回封面上 —— 两个方向都红。
        assertEquals(0f, BlurRamp.first().at.value, 1e-4f)
    }

    @Test
    fun `fade is full through the mirror line and gone within FadeEnd`() {
        // 镜面线处衰减必须是 1：只要 < 1，倒影就是半透明，而上方封面不透明 → 亮度台阶。
        assertEquals(1f, fadeAt(0.dp, height), 1e-4f)
        assertEquals(1f, fadeAt(-CoverRamp, height), 1e-4f)
        assertEquals(0f, fadeAt(FadeEnd, height), 1e-4f)
        assertEquals(0f, fadeAt(height, height), 1e-4f)

        var last = 1.01f
        var y = 0.dp
        while (y <= height) {
            val f = fadeAt(y, height)
            assertTrue("fade must not rise at $y: $last -> $f", f <= last + 1e-4f)
            last = f
            y += 4.dp
        }
    }

    @Test
    fun `the reflection is short enough to not repeat the cover`() {
        // 倒影是封面的镜像，内容必然重复，重复多少由**可见长度**决定。第 57 批从
        // 150dp 收到 104dp 是为了压掉"第二张封面"；2026-10-24 按用户指定放宽到
        // 128dp，让镜下多出 24dp 封面末段，同时与 128dp 过渡带等长。
        //
        // 这条不再断言"四分之一"，只守两条底线：字面值必须是 128dp；仍然远短于
        // 整幅倒影，不能把封面中段翻下来。
        assertEquals("倒影可见长度", 128.dp, FadeEnd)
        assertTrue("必须远短于整幅倒影（$height）", FadeEnd * 2 < height)
        // 贴近镜面线那一段必须是满的（"和封面相近的倒影清楚一点"）。
        assertEquals("FadeHold 处仍要满", 1f, fadeAt(FadeHold, height), 1e-4f)
        assertEquals("镜下 24dp 仍要满", 1f, fadeAt(24.dp, height), 1e-4f)
        // 镜下 128dp 已经是色场：再往下的每一行都不该有倒影。
        for (y in listOf(FadeEnd, FadeEnd + 40.dp, FadeEnd + 120.dp, height)) {
            assertEquals("$y 处不该还有倒影", 0f, fadeAt(y, height), 1e-4f)
        }
    }

    @Test
    fun `mask samples start at the top of the node and end at the page bottom`() {
        // 衰减曲线是 fade 父层的 DstIn 遮罩：采样区间 = 出血 + 倒影（整个节点），
        // 首尾必须收干净 —— 镜面线上满（半透明倒影会变成亮度台阶），页底归零。
        val fade = fadeAlphas(height)
        assertEquals("衰减段数必须按节点高度定", maskSamplesFor(node()), fade.size)
        assertEquals("衰减在镜面线上必须满", 1f, fade.first(), 1e-4f)
        assertEquals("衰减在页底必须收干净", 0f, fade.last(), 1e-4f)
    }

    @Test
    fun `the fade samples the same node the blur gradient spans`() {
        // fade 遮罩与渐进模糊的 fraction 轴画在**同一个**节点（出血 + 倒影）上，
        // 区间不一致就会错位：2026-10-27 第 85 批见过真机 —— 顶层 Box 只铺 `bottom`
        // 高、包络却按 `bleed + bottom` 采，整块倒影被下推 34dp，镜下留出一条
        // **34.0dp 的空白带**。
        val node = node()
        val fade = fadeAlphas(height)
        assertEquals("衰减段数必须按节点高度定", maskSamplesFor(node), fade.size)
        // 出血区里衰减必须是满的：DstIn 一旦把出血裁掉，图层被裁短、倒影同样下移。
        assertEquals("出血顶端衰减必须满", 1f, fade.first(), 1e-4f)
        // 渐进 stop 的 fraction 轴必须与同一个节点等长：首尾封口就是这条等式的投影。
        val stops = progressiveStops(height)
        assertEquals("stop 首端对齐节点顶", 0f, stops.first().fraction, 1e-4f)
        assertEquals("stop 末端对齐节点底", 1f, stops.last().fraction, 1e-4f)
    }

    @Test
    fun `ramp degrades without a cover bitmap`() {
        // 拿不到封面就画不出"封面那一半"，只能退回单层倒影：掉一点 alpha，
        // 但至少画得出来 —— 静默画一片空白不是降级。
        assertEquals(false, canRamp(null, 34))
        assertEquals(false, canRamp(null, 30))
    }

    @Test
    fun `the bleed covers exactly the largest blur radius`() {
        // 第 84 批（用户 2026-10-27「中间接缝为什么会黑色」）。
        //
        // 模糊图层（当年是 4 个离屏层，2026-12-10 起是单层）的顶边如果正好压在
        // 镜面线上，边缘会掉 alpha —— 一侧是封面、一侧是倒影，
        // 缺口就成了一条横贯全宽的黑线。873×1920 真机实测：y 957~962 亮度 1~4，
        // 两侧 90~105，中心正落在镜面线（镜像对称扫描 y=959）；而第 54~81 批的旧版
        // 截图在同一位置是平滑过渡，**没有这条线** —— 因为那时顶边在封面上方 128dp。
        //
        // 出血量必须 ≥ **最大**模糊半径：否则最糊那档的模糊核仍然跨过镜面线，
        // 边缘衰减落在可见区里。这条等式就是"够不够"的唯一判据。
        val maxRadius = BlurRamp.maxOf { it.radius }
        assertEquals("出血必须正好是最大模糊半径", maxRadius.value, CoverRamp.value, 1e-4f)
        assertTrue("出血不能缩到最大半径以下", CoverRamp >= maxRadius)

        // 出血区里半径必须全程为 0：那里画的是封面本体，糊了就会在封面上压出模糊带。
        // 渐进 stop 的 fraction 0 段就是这条约束的投影（见 `the bleed and the seam stay unblurred`）。
        val seamFraction = CoverRamp.value / (CoverRamp + height).value
        val stops = progressiveStops(height)
        for (stop in stops) {
            if (stop.fraction < seamFraction - 1e-4f) {
                assertEquals("出血区 ${stop.fraction} 处必须零半径", 0.dp, stop.radius)
            }
        }
    }

    @Test
    fun `uniform fallback stays modest on API 31 to 32`() {
        // 渐进模糊要 API 33；31~32 用均匀模糊兜底（[UniformFallbackBlur]）。
        // 半径必须在剖面范围之内：0 = 清晰镜像（"第二张封面"），超过最大半径 = 色斑。
        val maxRadius = BlurRamp.maxOf { it.radius }
        assertTrue("兜底半径必须为正", UniformFallbackBlur > 0.dp)
        assertTrue("兜底半径不许超过剖面最大值", UniformFallbackBlur <= maxRadius)
    }

    @Test
    fun `reflection overlay must not claim layout height`() {
        // 叠层画 557dp（CoverRamp + 倒影高），但**必须向 Column 报告 0 高度**。
        // 2026-10-23 第 55 批真机：照实报告后 Column 把它当占位，PlayerTransport 从
        // 986dp 开始排，整屏只剩封面，歌名 / 进度条 / 播放键全部出界。
        assertEquals("叠层报告的排版高度", 0.dp, OverlayLayoutHeight)
        assertTrue("但绘制高度必须远大于 0", overlayDrawHeight(height) > 0.dp)
        assertEquals("绘制高度 = 出血 + 倒影", CoverRamp + height, overlayDrawHeight(height))
        // 退化路径（没有 RenderEffect）不向上溢出，几何上就是倒影本身。
        assertEquals(height, overlayDrawHeight(height, ramp = false))
    }

    @Test
    fun `overlay draws what it refuses to occupy`() {
        // 报告 0 ≠ 不画：Compose 允许画到边界外。这条把两个量钉在一起，
        // 防止有人"为了让倒影显示出来"把叠层改回 height(nodeHeight)。
        val drawn = overlayDrawHeight(height)
        assertTrue("画出来的比占的多，多出来的部分全靠越界绘制", drawn > OverlayLayoutHeight)
        assertEquals(
            "差值只能是出血本身",
            CoverRamp,
            drawn - OverlayLayoutHeight - height,
        )
    }

    @Test
    fun `the player page still fits after the overlay`() {
        // 页面竖向只有三块：封面框 + 叠层 + 控制区。叠层只要不是 0 高度，
        // 控制区就整体下沉 —— 2026-10-23 第 55 批真机：557dp 的叠层把歌名、
        // 进度条、播放键全部推出屏幕，整屏只剩封面和倒影。
        // 这条把"能不能装下"变成一个可计算的等式，不再靠装机看。
        val minTransport = 300.dp
        for (screen in listOf(640.dp, 844.dp, 926.dp)) {
            val hero = CoverLayout.heroHeight(screen, minTransport)
            val used = hero + OverlayLayoutHeight + minTransport
            assertTrue(
                "屏高 $screen：封面 $hero + 叠层 $OverlayLayoutHeight + 控制区 $minTransport " +
                    "= $used，溢出 ${used - screen}",
                used <= screen,
            )
        }
    }

    @Test
    fun `mirror bitmap aligns to the bottom`() {
        // 倒影画的是上下翻转过的图：封面 TopCenter 裁掉源图底部，翻转后那一截落在
        // 位图顶部，必须对齐底部才贴得住镜面线。对齐错成 Center 时竖版封面在接缝处
        // 跳内容 —— 2026-10-23《餓狼傳說》真机：白边在倒影里消失，亮度断层 0.19。
        //
        // 只对**降级路径**（API < 31，没有 RenderEffect）成立：走向上的阶梯时，
        // 倒影由 [coverRowAt] 按像素取行，不再经过任何 `alignment`。
        assertEquals(CoverLayout.HeroMirrorAlignment, Alignment.BottomCenter)
        assertEquals(CoverLayout.HeroContentAlignment, Alignment.TopCenter)
    }

    // ---- 倒影的逐行映射：这是"封面出现两次"的唯一防线 ----

    /** 873×1920 真机的实际尺寸（px）。 */
    private val heroPx = 960f
    private val bandPx = 286f

    @Test
    fun `the seam row maps to the cover's last row`() {
        // 镜面线那一行，倒影侧取的必须正好是封面最底一行 —— 否则接缝两侧不是同一份
        // 内容，亮度/清晰度都会跳。
        assertEquals(heroPx, coverRowAt(bandPx, bandPx, heroPx), 0.001f)
    }

    @Test
    fun `the band above the seam shows the cover in order`() {
        // 带子（镜面线以上 band 那么高）里是封面的最后一段，正序：带顶取到封面倒数第
        // band 行。
        assertEquals(heroPx - bandPx, coverRowAt(0f, bandPx, heroPx), 0.001f)
        assertEquals(heroPx - bandPx + 100f, coverRowAt(100f, bandPx, heroPx), 0.001f)
    }

    @Test
    fun `below the seam the cover walks back exactly one row per row`() {
        // 镜像的定义：往下走一行，封面往上退一行，**步长恒为 1**。
        //
        // 2026-10-23 第 56 批真机就是这条不成立：倒影整体比封面矮一截（定位交给
        // `Image` 的 contentScale + BottomCenter，缩放后高度与节点高度不等），于是
        // 镜面线下方出现的不是封面底部，而是封面的**中段** —— 过渡带里凭空多出一张
        // 倒着的脸、一段倒着的 SWING。肉眼读作"封面出现了两次"，几何上就是这里跳了
        // 几百行。
        var previous = coverRowAt(bandPx, bandPx, heroPx)
        for (k in 1..420) {
            val row = coverRowAt(bandPx + k, bandPx, heroPx)
            assertEquals(
                "距离缝 $k px 处跳了 ${previous - row} 行（应为 1）",
                1f,
                previous - row,
                0.001f,
            )
            previous = row
        }
    }

    @Test
    fun `the mirror bottoms out at the cover's top, never above it`() {
        // 可见段再长也不许越过封面顶部去取行号：越过之后取到的是"镜像的镜像"，
        // 封面的脸会第二次正着出现。
        assertEquals(0f, coverRowAt(bandPx + heroPx, bandPx, heroPx), 0.001f)
        assertTrue(coverRowAt(bandPx + heroPx * 2, bandPx, heroPx) < 0f)
    }

    /** 按 `HeroContentScale` 取景算出封面落点 —— 与播放页传入的取景逐字同源。 */
    private fun placementFor(
        coverWidth: Int,
        coverHeight: Int,
        nodeWidth: Int,
        heroFramePx: Int,
        seamPx: Int,
    ): CoverPlacement {
        val factor = CoverLayout.HeroContentScale.computeScaleFactor(
            Size(coverWidth.toFloat(), coverHeight.toFloat()),
            Size(nodeWidth.toFloat(), heroFramePx.toFloat()),
        )
        return coverPlacement(
            coverWidth = coverWidth,
            coverHeight = coverHeight,
            nodeWidth = nodeWidth,
            heroFramePx = heroFramePx,
            seamPx = seamPx,
            scaleX = factor.scaleX,
            scaleY = factor.scaleY,
            alignment = CoverLayout.HeroContentAlignment,
        )
    }

    @Test
    fun `the cover placement is centred horizontally and top aligned`() {
        // 方图铺满 873×960：纵向多给 5%，所以缩放后宽 960/1.05 = 914px，左右各裁
        // (914−873)/2 = 20.5px（占 2.3%，与 `HeroContentScale` 文档的实测口径一致）。
        // 落点尺寸与 `Image`/`PainterNode` 一样取整；纵向偏移必须为 0（TopCenter）。
        val heroFramePx = 960
        val seamPx = 76
        val placement = placementFor(512, 512, 873, heroFramePx, seamPx)
        assertEquals(914, placement.width)
        assertEquals(960, placement.height)
        assertEquals(-20.5f, placement.left.toFloat(), 1f)
        // 节点顶在屏幕上是 heroFramePx - seamPx；加上节点内 top 必须正好回到封面框顶 0
        // —— 出血区重画的封面才能与上方 Image 逐像素重合，而不是叠出一层重影。
        assertEquals(0, placement.top + heroFramePx - seamPx)
        assertEquals("左右各裁 2.3%", 2.3f, -placement.left.toFloat() / placement.width * 100f, 0.15f)
    }

    @Test
    fun `the reflection layer repaints the cover above the seam`() {
        // 2026-12-15：出血区留空会让单层渐进模糊在贴缝几行取到透明像素、把 alpha 稀释成
        // 一条暗线。现在出血区重画封面本体：落点必须与封面框里 Image 的落点完全一致
        //（同一节点顶偏移回来就是封面框顶），否则会在封面上叠出第二层重影。
        val heroFramePx = 1380
        val seamPx = 102 // 34dp × 3.0
        for ((w, h) in listOf(512 to 512, 512 to 640, 640 to 640)) {
            val placement = placementFor(w, h, 1256, heroFramePx, seamPx)
            val nodeTopOnScreen = heroFramePx - seamPx
            assertEquals("出血区封面的屏幕落点必须回到封面框顶", 0, placement.top + nodeTopOnScreen)
            // 出血区在节点里的可见范围是 [0, seamPx]；封面的底边必须至少盖到镜面线，
            // 否则镜面线上方最后几行仍是透明，模糊核照样会取到透明像素。
            assertTrue(
                "${w}x$h 封面底边够不到镜面线：${placement.top + placement.height} < $seamPx",
                placement.top + placement.height >= seamPx,
            )
        }
    }

    @Test
    fun `the mirror sits exactly below the seam without a one pixel stretch`() {
        // 旧实现用 floor(dstTop) + ceil(dstHeight)+1，把镜像上移 1px、纵向拉长 1px
        // （2026-12-15 真机：镜像轴比几何镜面线高约 1~2px，接缝两侧行对不齐）。
        // 现在镜像就是整张封面绕 seam 翻折：框底那一行恒落在 seam 上。
        val heroFramePx = 1380
        val seamPx = 102
        for ((w, h) in listOf(512 to 512, 512 to 640, 640 to 640, 640 to 512)) {
            val placement = placementFor(w, h, 1256, heroFramePx, seamPx)
            val bounds = mirrorBounds(placement, seamPx)
            assertEquals("框底那一行必须落在 seam 上", seamPx + heroFramePx, bounds.last)
            assertEquals("镜像高度 = 位图落点高度，不许多算 1px", placement.height, bounds.last - bounds.first)
            assertTrue(
                "${w}x$h 镜像必须覆盖镜面线以下第一行（像素对齐后不许留缝）",
                bounds.first <= seamPx,
            )
        }
    }

    @Test
    fun `the visible reflection stays within a third of the hero`() {
        // 设计不变量（844dp 参考屏）：可见倒影不超过封面高度的三分之一。超过这个
        // 比例，翻下去的就不只是封面末段，会重新读出"第二张封面"。
        val hero = CoverLayout.heroHeight(844.dp, 300.dp)
        val share = FadeEnd.value / hero.value
        assertTrue("可见倒影占封面 $share（应 ≤ 1/3）", share <= 1f / 3f)
    }

    @Test
    fun `the reflection rides the cover and not the page pitch`() {
        // 2026-10-23 第 58 批真机："滑动封面时能清楚看到一个叠加层，画的是封面下半部分"。
        // 那一层就是钉在屏幕上的倒影：封面被手指拖走了，它没走。
        // 倒影与当前页（slot = 0）必须**逐像素同步**，且这个同步不该随屏宽变化 ——
        // slot 0 的行程里没有 pitch 这一项，倒影也不许自己加一个。
        for (pitch in listOf(873f, 1080f, 1440f)) {
            for (drag in listOf(0f, -1f, -80f, -420f, 420f, 870f)) {
                assertEquals(
                    "pitch $pitch / drag $drag：倒影位移必须等于当前页位移",
                    pageTranslationPx(slot = 0, pitchPx = pitch, offsetPx = drag),
                    drag,
                    0.001f,
                )
            }
        }
    }

    @Test
    fun `one pitch carries the row exactly one page`() {
        // 滑动一整页的判断依据：隔壁页在 offset = ∓pitch 时正好落在正中。
        // 倒影用的是同一个公式，所以这条同时保证"倒影和隔壁页不会各算各的"。
        val pitch = 873f + 12f * 2.2385f
        assertEquals(pitch, pageTranslationPx(slot = 1, pitchPx = pitch, offsetPx = 0f), 0.001f)
        assertEquals(0f, pageTranslationPx(slot = 1, pitchPx = pitch, offsetPx = -pitch), 0.001f)
        assertEquals(0f, pageTranslationPx(slot = -1, pitchPx = pitch, offsetPx = pitch), 0.001f)
    }

    @Test
    fun `only the neighbour bottoms fade, never the current page`() {
        // 当前页底下压着倒影叠层：它若把自己的底边淡掉，带子里（逐层 over，覆盖率
        // `1 − Π(1−w_i) < 1`）就会透出一条背景色带 —— 第 44 批的老问题。
        // 隔壁页没有叠层兜底，必须自己淡，否则镜面线上露出它的一条硬边。
        assertTrue(pageFadesBottom(slot = 1, neighbourFades = true))
        assertTrue(pageFadesBottom(slot = -1, neighbourFades = true))
        assertFalse(pageFadesBottom(slot = 0, neighbourFades = true))
        // 没有倒影时整页交给共用的 heroFadeMask，隔壁页不许再叠一层。
        for (slot in -1..1) {
            assertFalse(pageFadesBottom(slot = slot, neighbourFades = false))
        }
    }

    @Test
    fun `the outgoing reflection clears the window before the next cover lands`() {
        // 一页行程 = 页宽 + 页缝（`CoverLayout.pitch`）。offset 走到 ∓pitch 时，退场的
        // 那一页连同它的倒影必须**整体**离开窗口 —— 倒影若比封面少走一截，换页完成的
        // 时刻它就还挂在屏幕边上，又是一层"没跟上的叠加层"。
        // 390dp 屏宽、873px 宽（真机 2.2385 px/dp），页缝 12dp → pitch 402dp = 900px。
        val width = 873f
        val pitch = CoverLayout.pitch(pageWidth = 390.dp)
        assertEquals(402f, pitch.value, 0.001f)
        val pitchPx = 873f + 12f * 2.2385f
        assertEquals(900f, pitchPx, 0.5f)
        val gone = pageTranslationPx(slot = 0, pitchPx = pitchPx, offsetPx = -pitchPx)
        assertEquals(-pitchPx, gone, 0.001f)
        assertTrue("退场位移 $gone 必须超过页宽 $width", abs(gone) > width)
    }

    @Test
    fun `the ramp path does not need the flipped bitmap`() {
        // 2026-10-23 第 59 批：切歌"闪一下"的根因就在这一行。
        // 阶梯路径从 `cover` 取行号、在画布上翻折，那张翻转位图它根本不画 ——
        // 却拿它当"有没有倒影"的门槛。于是切歌后 10~30ms 的异步解码窗口里，
        // 整条带子（含压住封面末段 128dp 的过渡带）要么是旧内容、要么整块消失。
        assertTrue(
            "API 31+：有封面就该画，翻转位图没到也不能拦",
            canDrawBand(hasCover = true, hasMirror = false, sdkInt = 31),
        )
        assertTrue(canDrawBand(hasCover = true, hasMirror = true, sdkInt = 31))
        // 封面没解出来时，退回单层翻转图仍然画得出。
        assertTrue(canDrawBand(hasCover = false, hasMirror = true, sdkInt = 31))
        // 两样都没有 —— 那确实画不出，此时靠封面自己淡底边兜底。
        assertFalse(canDrawBand(hasCover = false, hasMirror = false, sdkInt = 31))
    }

    @Test
    fun `below API 31 the flipped bitmap is still required`() {
        // 降级路径没有 RenderEffect，软度只能来自那张小图，它缺席就真的没有倒影。
        assertFalse(canDrawBand(hasCover = true, hasMirror = false, sdkInt = 30))
        assertTrue(canDrawBand(hasCover = true, hasMirror = true, sdkInt = 30))
        assertTrue(canDrawBand(hasCover = false, hasMirror = true, sdkInt = 30))
        assertFalse(canDrawBand(hasCover = false, hasMirror = false, sdkInt = 26))
    }
}

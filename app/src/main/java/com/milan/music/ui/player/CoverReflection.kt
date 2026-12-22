package com.milan.music.ui.player

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.blur.BlurRadiusSpec
import androidx.compose.ui.graphics.blur.BlurStop as RadiusStop
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * 模糊阶梯上的一级：**半径 [radius] 的那一层，在距镜面线 [at] 处占满**。
 *
 * [at] 以镜面线（= 封面框底）为 0，负数在上。整条阶梯就是"越往下越糊"的离散化：
 * 每一层只在它 [at] 附近占主导，相邻两层用平滑曲线交接。
 */
internal data class BlurStop(val radius: Dp, val at: Dp)

/**
 * 封面的模糊阶梯 —— 从镜面线**往下**才开始的模糊。
 *
 * 上一版（第 45~53 批）是"同一张图的清晰版与糊版按透明度交叉淡入"，那在物理上就是
 * **重影**：中段同时看得见清晰的边和它的糊影，读起来既不像照片也不像倒影，真机截图
 * 里过渡带整段 RMS 掉到 0.36~0.51（清晰封面是 5.9）—— 这就是用户说的"模糊不好看、
 * 不自然"。正确做法是让**半径**连续变化，而不是让两层互相淡入淡出。
 *
 * ## 第 82 批：封面侧不再有过渡带（用户 2026-10-27）
 *
 * 第 54~81 批的阶梯起点在镜面线**以上** 128dp，也就是封面自己的最后 128dp 被逐级
 * 糊掉。设计意图是"接缝两侧由同一图层相邻两行画出"，代价却是**封面正文被涂糊**：
 * 真机截图（873×1920）量到 y 674→960 整段清晰度从 7.06 掉到 1.80，用户原话
 * "模糊的地方好像不对，上面的一个条状模糊应该取消"。
 *
 * 现在的几何：**封面一直清晰到镜面线**，阶梯全部落在镜面线以下 ——
 * 镜面线处半径 0（倒影第一行就是封面的最后一行，所以接缝两侧的清晰度按构造相等），
 * 往下 16dp 糊到 12dp、64dp 到 24dp、160dp 到 34dp。倒影因此读作"紧贴物体的镜面反射，
 * 越往下越化开"，而封面一个字都不糊。
 *
 * ## 第 83 批：清晰层让位从 32dp 收到 16dp
 *
 * 第 82 批把带子归零之后，镜下最内那一级（半径 0 = **未经过任何模糊的真实镜像**）
 * 铺了整整 32dp：实测镜下 8dp 处还有 84% 是真实镜像、16dp 处 50%、24dp 处 16%。
 * 用户看到的"倒影顶端太清楚"就是它 —— 封面底部那条深色斜边被原样倒过来，读起来
 * 像"封面底部又复制了一份"。
 *
 * 让位距离是这里**唯一**能动的旋钮：首级半径必须是 0，镜面线两侧清晰度相等是接缝
 * 不显形的唯一凭据，改成 6dp 就是一道清晰度断崖；层数也不必加（每层一次全屏离屏）。
 * 收到 16dp 之后权重落在 8dp 处恰好 0.50，倒影从"贴着物体"到"化开"只用 16dp。
 *
 * ## 为什么是 4 个 stop（渐进模糊的剖面锚点）
 *
 * 2026-12-10 之前这 4 个 stop 同时是 **4 个绘制层**：当时 `Modifier.blur` 只有固定
 * 半径，"半径连续变化"只能离散成多层加权合成（`layerWeight` 单位分解 + `cascadeAlpha`
 * 归一化级联，4 层离屏 + 3 次模糊）。Compose 1.13 的
 * `BlurRadiusSpec.verticalGradient(stops)` 提供了真正的逐像素连续半径 —— 本文件
 * 注释里念了几十轮的"正确做法是让半径连续变化"终于有了原语，4 层叠层退场，
 * 这 4 个 stop 直接成为渐变的剖面锚点（`progressiveStops` 按节点高度换算 fraction）。
 *
 * 停在 4 个不再有层数代价，但也不是随便加：每加一个 stop 都要先想清楚
 * 这段曲线差分是不是看得见（历史上 2dp/22dp 那级就是这么删的）。
 */
internal val BlurRamp: List<BlurStop> = listOf(
    BlurStop(radius = 0.dp, at = 0.dp),
    BlurStop(radius = 12.dp, at = 16.dp),
    BlurStop(radius = 24.dp, at = 64.dp),
    BlurStop(radius = 34.dp, at = 160.dp),
)

/**
 * 向上**绘制溢出**的高度：**等于最大模糊半径（34dp）**。这不是过渡带。
 *
 * 第 82 批曾把它归零（用户要求取消封面侧那条模糊带），第 84 批恢复成 34dp 作为
 * 模糊图层的出血边：图层的顶边落在镜面线以上 34dp 处，模糊核就不会被图层边缘截断。
 * 2026-12-10 换成单层渐进模糊后同一条几何继续有效：出血的是**那一个**图层，不是四个。
 *
 * ## 2026-12-15：出血区不再留空，改回画封面本体
 *
 * 出血区留空（"那里什么都不画，露出来的就是封面本体"）在 4 层离屏时代成立，因为
 * 接缝处半径 0 的那一层单独绘制、权重 1，其余层的核够不到镜面线上方。单层渐进模糊
 * 不行：**同一个图层里**贴缝那几行的模糊核会去取样镜面线上方的像素 —— 留空就是透明，
 * 混进来的透明把 alpha 稀释掉，底下的暗色场透出来，在接缝处形成一条横贯全宽的暗线
 * （用户 2026-12-15 截图实测：镜面线附近整行亮度从 ~185 掉到 ~95，宽约 2.5dp）。
 *
 * 现在出血区里画的是**封面本体**（与封面框里的 `Image` 同一张位图、同一取景、同一整数
 * 落点，见 [RampLayerContent]）：镜面线以上是封面的最后 34dp、以下是它的严格镜像，
 * 整层没有透明像素，模糊核怎么取样 alpha 都是 1；出血区与封面逐像素重合，叠在封面
 * 上也不会有重影或接缝。出血量仍必须 ≥ 最大模糊半径，否则最糊那档的核会越出图层
 * 顶边、被 Clamp 重新归一化（`ReflectionLayersTest` 守这条等式）。
 */
internal val CoverRamp: Dp = BlurRamp.maxOf { it.radius }

/**
 * 镜面线所在的那一级：`index = 0`，半径 0（第 82 批）。
 *
 * 剖面上它是倒影的第一行、也是接缝不显形的凭据（镜面线处半径必须归零）。
 * 以前这一级是一层 12dp 的糊版，现在它就是清晰镜像 —— 因为糊度已经从镜面线处
 * 归零，往上再没有"过渡带"可分。
 */
internal val SeamStopIndex: Int = BlurRamp.indexOfFirst { it.at == 0.dp }

/**
 * 镜面线下方这段保持满 alpha —— 倒影"贴近物体处最实"。
 *
 * 不能从 0 就开始衰减：那样镜下第一个像素就只剩 0.99，往下掉得比真实反射快，
 * 倒影读起来像"一上来就没了"。用户要的是"和封面相近的倒影清楚一点，再往下
 * 慢慢模糊"，所以先给一段实的，再化开。
 */
internal val FadeHold: Dp = 24.dp

/**
 * 倒影可见长度：镜面线下方这么远之内化进色场。
 *
 * 倒影是封面的镜像，内容必然重复，重复多少由**可见长度**决定。第 57 批曾把 150dp
 * 收到 104dp，以压掉"第二张封面"；2026-10-24 按用户指定放宽到 128dp，让镜下多出
 * 24dp 的封面末段（那时镜上还有一条 128dp 的过渡带，两者等长）。
 *
 * 第 82 批过渡带归零之后，镜上不再有对称的那一半，128dp 全部落在镜面线以下 ——
 * 起点是清晰的镜像，往下 16dp 内就糊开（见 [BlurRamp]，第 83 批从 32dp 收短），
 * 所以"第二张封面"的可辨识度比第 57 批更低，不必再为此收短。
 *
 * 代价要明确：128dp 比 104dp 多翻下封面最后 24dp，构图里若有 logo/脸落在这一带，
 * 会比 104dp 更容易被认出来。真机若重新出现"封面两次"，旋钮仍是往回收
 * （128 → 104 → 72dp），不要改模糊阶梯来掩盖内容重复。
 *
 * 配上 [coverRowAt] 的逐行映射，这个长度是**可算的**：可见段 = 封面最后 128dp。
 */
internal val FadeEnd: Dp = 128.dp

/**
 * 纵向包络的采样点数：**按节点高度定，不是常数**。
 *
 * 包络是一条归一化曲线（级联 alpha），写不进几个拐点 —— 只能采样成多段线性渐变。
 * 采样太稀会读出带状：阶梯里最窄的一段（0→16dp 那一级）只跨 16dp，采样步长一旦超过
 * 它的一半，线性化误差就会顶出 2%（≈5/255）的台阶。所以步长固定 [MaskStepDp]、上下封口。
 *
 * [MaskStepDp] 是 2dp 而不是 4dp：第 83 批把最窄一段从 32dp 收到 16dp 之后，
 * 同样的步长误差按平方翻倍 —— 4dp 下 13dp 处的复合不透明度只剩 0.9755（门限 0.98），
 * `ReflectionLayersTest` 当场红。2dp 下最窄段有 8 段，误差回到 0.6% 量级。
 * 代价只是每层渐变多一倍 stop（`remember` 缓存，只在高度变化时重建），不增加 GPU 层数。
 */
internal fun maskSamplesFor(nodeHeight: Dp): Int =
    (nodeHeight.value / MaskStepDp).toInt().coerceIn(MaskMinSamples, MaskMaxSamples)

private const val MaskStepDp = 2f
private const val MaskMinSamples = 64
private const val MaskMaxSamples = 256

/** 倒影最深处压暗多少 —— 保证白字可读，且从镜面线开始连续增长（不是台阶）。 */
internal const val ScrimMax = 0.26f

/** 压暗在第几成（占倒影高度）到满值。 */
internal const val ScrimFullAt = 0.45f

/**
 * 平滑插值：两端导数为 0，所以阶梯交接处不会出现斜率突变（人眼对这种突变很敏感，
 * 会读成一条"淡淡的分界"）。
 */
internal fun smoothstep(raw: Float): Float {
    val t = raw.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** 位置 [y] 处的等效模糊半径：阶梯的线性插值，供测试与预览脚本使用。 */
internal fun blurAt(y: Dp, stops: List<BlurStop> = BlurRamp): Dp {
    if (stops.isEmpty()) return 0.dp
    if (y <= stops.first().at) return stops.first().radius
    if (y >= stops.last().at) return stops.last().radius
    for (index in 1..stops.lastIndex) {
        val lo = stops[index - 1]
        val hi = stops[index]
        if (y <= hi.at) {
            val t = (y - lo.at) / (hi.at - lo.at)
            return lo.radius + (hi.radius - lo.radius) * t
        }
    }
    return stops.last().radius
}

/**
 * 倒影整体的纵向衰减：[FadeHold] 之内恒为 1（镜面线那段必须满不透明），
 * 之后平滑收到 0，到 [FadeEnd] 收干净。
 *
 * 终点取 `min(bottom, [FadeEnd])`：位图照旧铺满整个倒影区（这样模糊的取样范围不变），
 * 但**可见**部分只到 [FadeEnd]，再往下交给色场。理由见 [FadeEnd]。
 *
 * 镜面线处必须严格等于 1：只要 < 1，倒影就是半透明的，而上方封面是不透明的 ——
 * 那一行立刻变成亮度台阶（第 53 批真机：整行 242 列同时暗 4.3%）。
 */
internal fun fadeAt(y: Dp, bottom: Dp, hold: Dp = FadeHold): Float {
    if (y <= hold) return 1f
    val end = minOf(bottom, FadeEnd)
    val span = end - hold
    if (span <= 0.dp) return 0f
    return 1f - smoothstep((y - hold) / span)
}

/**
 * 整块倒影的衰减采样（每个采样点的 alpha，沿**节点**高度均匀分布）。
 *
 * 节点 = 出血 [bleed] + 倒影 [bottom]，与渐进模糊的 fraction 轴（[progressiveStops]）
 * 是同一个区间 —— 与图层区间不一致就会错位：2026-10-27 第 85 批实测，只按 `bottom`
 * 采、Box 却只铺 `bottom` 高时，整块倒影被下推 34dp，镜下留出一条 **34.0dp 的空白带**
 * （std 22，正常倒影 60~80）。
 *
 * 出血区里 `fadeAt(y ≤ hold) = 1`，所以开头那段是平线，不会把出血区裁掉。
 */
internal fun fadeAlphas(
    bottom: Dp,
    hold: Dp = FadeHold,
    samples: Int = 0,
    bleed: Dp = CoverRamp,
): FloatArray {
    val node = bleed + bottom
    val count = (if (samples > 0) samples else maskSamplesFor(node)).coerceAtLeast(2)
    val out = FloatArray(count)
    for (j in 0 until count) {
        val y = Dp(node.value * j / (count - 1).toFloat()) - bleed
        out[j] = fadeAt(y, bottom, hold)
    }
    return out
}

/**
 * 能不能画成"连续半径"：要 RenderEffect（API 31+），也要封面位图（逐行取像素）。
 *
 * 任一条不成立就退回单层倒影 —— 那时镜面处的清晰度会断一截，但至少画得出来。
 * 降级可以，静默空白不行。
 */
internal fun canRamp(cover: ImageBitmap?, sdkInt: Int): Boolean =
    cover != null && sdkInt >= Build.VERSION_CODES.S

/**
 * API 31~32 的均匀模糊半径（渐进模糊要 API 33，见 [reflectionBlur]）。
 *
 * 取 12dp = 阶梯第一档：足以压掉"第二张封面"，又不至于糊成色斑。代价要明确 ——
 * 均匀半径做不到镜面线处归零，接缝两侧清晰度会有一档落差，性质上与 API ≤30 的
 * 软度降级同类（`canRamp` 的 KDoc："降级可以，静默空白不行"）。
 */
internal val UniformFallbackBlur: Dp = 12.dp

/**
 * 把 [BlurRamp] 剖面换算成渐进模糊的 stop 表：fraction = 节点内位置
 * （出血 [bleed] + 倒影 [bottom] 为整个节点），radius = [blurAt]。
 *
 * 三个硬约束（`ReflectionLayersTest` 守）：
 *  · fraction 0 处半径必须是 0 —— 节点顶是出血区，糊了就会在封面上压出模糊带；
 *  · 镜面线（fraction = bleed/node）处半径必须是 0 —— 接缝两侧清晰度相等是
 *    缝不显形的唯一凭据（第 54 批九轮返工的起点），渐进模糊里这就是首段水平线；
 *  · 末位 stop 落在 fraction 1、半径 = [blurAt](bottom) —— 剖面不许在最后一段
 *    外推或跳变。
 *
 * stop 数 = 桥点数 + 至多 2 个封口，远低于库的 16 上限。
 */
internal fun progressiveStops(bottom: Dp, bleed: Dp = CoverRamp): List<RadiusStop> {
    val node = (bleed + bottom).value
    fun frac(at: Dp): Float = ((bleed + at).value / node).coerceIn(0f, 1f)
    val out = ArrayList<RadiusStop>(BlurRamp.size + 2)
    out += RadiusStop(fraction = 0f, radius = 0.dp)
    for (stop in BlurRamp) {
        if (stop.at <= bottom) out += RadiusStop(fraction = frac(stop.at), radius = stop.radius)
    }
    if (out.last().fraction < 1f) out += RadiusStop(fraction = 1f, radius = blurAt(bottom))
    return out
}

/**
 * 倒影的模糊修饰符：**2026-12-10 从 4 层离散级联换成连续半径**。
 *
 * 分级：
 *  · API 33+：`BlurRadiusSpec.verticalGradient(progressiveStops(…))` —— 逐像素连续
 *    半径，1 层 + 1 个渐变 RenderEffect。库文档明确渐进模糊 33+ 才支持，
 *    33 以下会渲染成**不模糊**，所以不能直接用；
 *  · API 31~32：单层均匀模糊 [UniformFallbackBlur] —— 降级但不空白；
 *  · API ≤30：不走这里，[CoverReflection] 用 48px 镜像位图。
 *
 * `edgeTreatment` 必须是 `Rectangle`（与旧实现一致）：`Unbounded` 会把模糊核
 * 画出图层边界，出血区的裁切与封面逐像素重合的前提都会被破坏。边缘掉 alpha 的问题
 * 由 [CoverRamp] 的出血吸收（出血区里是封面本体，不是透明），等式见
 * `ReflectionLayersTest`。
 */
private fun Modifier.reflectionBlur(progressive: Boolean, bottom: Dp): Modifier =
    if (progressive) {
        blur(
            blurRadiusSpec = BlurRadiusSpec.verticalGradient(progressiveStops(bottom)),
            edgeTreatment = BlurredEdgeTreatment.Rectangle,
        )
    } else {
        blur(radius = UniformFallbackBlur, edgeTreatment = BlurredEdgeTreatment.Rectangle)
    }

/**
 * 这条带子到底画不画得出来 —— **三个开关的唯一判据**。
 *
 * 它是 [CoverReflection]、封面下缘的淡出（`heroFadeMask(fadeBottom)`）、隔壁页的底边
 * 淡出（`fadeNeighbourBottoms`）共用的同一个布尔值。三者必须同生同灭：只要有一处
 * 自己判断"有没有倒影"，切歌那一瞬间就会出现"带子没了但封面底边还在硬接"这种半截
 * 状态，读起来就是一次闪。
 *
 * **阶梯路径不需要那张翻转位图**：它从 `cover` 取行号，翻折在画布上做
 * （`translate(0, 2·band) · scale(1, -1)`）。`mirror` 只服务 API 30 及以下的单层
 * 降级，那里没有 `Modifier.blur`，只能把整张翻转图交给 `Image` 铺。
 *
 * 这一条是 2026-10-23 第 59 批的根因：旧判据是 `mirror == null`，而 `mirror` 由一个
 * 异步解码 + 512² 翻转产出（当时 `reflectionCache` 的预算还小于单张位图，必然 miss；
 * API 31+ 现在根本不生产它，见 `ArtworkRepository.loadReflection`），
 * 切歌后要 10~30ms 才到 —— 这段时间整条倒影先是旧内容、再整体换掉，
 * 用户看到的就是"闪一下"。
 */
internal fun canDrawBand(hasCover: Boolean, hasMirror: Boolean, sdkInt: Int): Boolean =
    (hasCover && sdkInt >= Build.VERSION_CODES.S) || hasMirror

/**
 * 叠层**向 Column 报告**的排版高度：**恒为 0**。
 *
 * 这一条是硬约束，不是优化。叠层的绘制高度是 `CoverRamp + 倒影高`，而它挂在 Column
 * 的镜面线上、下面紧跟 [com.milan.music.ui.player.PlayerTransport]。只要它报告真实
 * 高度，Column 就会把它当占位，把信息区与控制条整体推下去 ——
 * 2026-10-23 第 55 批真机：557dp 直接吃掉整屏，歌名、进度条、播放键全部出界，
 * 屏幕上只剩封面和倒影。
 */
internal val OverlayLayoutHeight: Dp = 0.dp

/**
 * 叠层真正要画的纵向尺寸（从镜面线以上 [CoverRamp] 一直到页底）。
 *
 * 向上出血多少只由 [CoverRamp] 一处定义，**不要在这里手写 34dp** —— 它必须等于
 * 最大模糊半径，跟着 [BlurRamp] 一起变。
 *
 * 与 [OverlayLayoutHeight] 的差值就是它"看得见但摸不着"的那一段 —— 这点很重要：
 * 布局高度为 0 并不代表不绘制，Compose 允许子元素画到自己的边界之外。
 */
internal fun overlayDrawHeight(bottom: Dp, ramp: Boolean = true): Dp =
    (if (ramp) CoverRamp else 0.dp) + bottom

/**
 * 只绘制、不占位的修饰符：按 [drawHeight] 测量内容，却向父级报告 [OverlayLayoutHeight]。
 *
 * 用 `layout {}` 而不是 `height(0.dp)`：后者会把子内容的测量约束压成 0，图就没了。
 */
private fun Modifier.overlayOnly(drawHeight: Dp): Modifier =
    layout { measurable, constraints ->
        val placeable = measurable.measure(
            Constraints.fixed(constraints.maxWidth, drawHeight.roundToPx()),
        )
        layout(constraints.maxWidth, OverlayLayoutHeight.roundToPx()) {
            placeable.place(0, 0)
        }
    }

/**
 * 倒影，一个组件画完。
 *
 * **坐标系原点就是镜面线**：调用点必须把它放在封面框底（`CoverLayout.heroHeight`）上，
 * 组件向下铺满整页。它会向上多画 [CoverRamp]（= 最大模糊半径）作为给模糊图层的出血，
 * 出血区里画的是**与封面框逐像素重合的封面本体**（2026-12-15 起）—— 封面看不出一丝
 * 变化，但模糊核在接缝附近取样到的是实心像素，不会把接缝处 alpha 稀释成暗线。
 *
 * 画在 Column 里（封面之后、控件之前）是这个组件唯一的工作位置：倒影被歌曲信息与
 * 控制压住 —— 文字永远在最上层，不会像上一版那样被 0.9 alpha 的倒影盖成一片洗白。
 *
 * [heroHeight] 是封面框高：镜面线以下的每一行都由 [coverRowAt] 从**封面框**取行号，
 * 所以倒影与封面共用同一套取景，接缝两侧是同一张位图的相邻两行。
 * [height] 是倒影区高度（页底到镜面线）；它只决定"最多能画多长"，
 * 真正可见的长度由 [FadeEnd] 决定。
 *
 * [contentScale] 必须传**封面自己用的那一个**（`CoverLayout.HeroContentScale`）：
 * 封面是裁切 + 纵向 5% 拉伸取景的，倒影若按整幅铺满，横向会差 1.5%（方图）到
 * 7.4%（宽图），人物轮廓会在镜面线两侧错开。
 *
 * 模糊按平台分三级（2026-12-10 起，详见 [reflectionBlur]）：
 *
 *  · **API 33+**：渐进模糊，单层连续半径（`BlurRadiusSpec.verticalGradient`）；
 *  · **API 31~32**：单层均匀模糊 [UniformFallbackBlur] —— 渐进模糊要 33（库在
 *    33 以下渲染为不模糊），均匀糊是"降级但不空白"的那一档；
 *  · **API ≤30**：没有 `Modifier.blur`（那是 API 31 的 RenderEffect），靠源尺寸
 *    制造软度：仓库把倒影缩到 48px，放大到整屏只剩色斑。这条路径仍在用
 *    `Image` + [CoverLayout.HeroMirrorAlignment] 铺那张翻转位图 —— 它只画一层、
 *    定位误差最多是半行，不会把封面中段搬下来。
 */
@Composable
internal fun CoverReflection(
    cover: ImageBitmap?,
    mirror: ImageBitmap?,
    heroHeight: Dp,
    height: Dp,
    contentScale: ContentScale,
    modifier: Modifier = Modifier,
) {
    if (height <= 0.dp) return
    // 判据见 [canDrawBand]：阶梯路径只认 `cover`，别拿那张它根本不画的翻转位图当门槛。
    if (!canDrawBand(cover != null, mirror != null, Build.VERSION.SDK_INT)) return

    val ramp = canRamp(cover, Build.VERSION.SDK_INT)
    val band = if (ramp) CoverRamp else 0.dp
    val nodeHeight = overlayDrawHeight(height, ramp)

    Box(
        modifier = modifier
            .fillMaxWidth()
            // 只画不占位：报告 0 高度，见 [OverlayLayoutHeight]。
            .overlayOnly(nodeHeight)
            .offset(y = -band),
    ) {
        if (!ramp || cover == null) {
            // 降级路径不画出血（图层就是倒影本身），所以采样必须显式 `bleed = 0.dp`：
            // 默认值是 [CoverRamp]，照用会让包络整体上错 34dp、底部提前淡完。
            val alphas = remember(height) { fadeAlphas(height, bleed = 0.dp) }
            val brush = remember(alphas) { alphas.toBlackBrush() }
            // 降级路径由 [canDrawBand] 保证 `mirror` 非空。
            val degraded = mirror ?: return@Box
            Image(
                bitmap = degraded,
                contentDescription = null,
                contentScale = contentScale,
                alignment = CoverLayout.HeroMirrorAlignment,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(height)
                    .rampMask(brush),
            )
            return@Box
        }

        // 倒影本体：**单层镜像 + 连续半径渐变**（2026-12-10）。
        //
        // 这里曾是 4 层离散级联（layerWeight 单位分解 + cascadeAlpha 归一化级联，
        // 4 层离屏 + 3 次固定半径 blur）——那是"Modifier.blur 只有固定半径"时代对
        // 连续剖面的离散化。Compose 1.13 的 `BlurRadiusSpec.verticalGradient`
        // 直接给出逐像素连续半径，[BlurRamp] 剖面经 [progressiveStops] 一次成为
        // 渐变锚点，整段加权合成的数学连同它的 200 行测试一起退役。
        //
        // fade 仍在父级，一次性 DstIn 等比压整块倒影（不能乘进模糊里，理由见
        // [fadeAlphas]）。
        val fade = remember(height, band) { fadeAlphas(height, bleed = band) }
        val fadeBrush = remember(fade) { fade.toBlackBrush() }
        // fade 父层必须覆盖**整个节点**（出血 + 倒影），且原点与外层一致（镜面线以上 band）。
        //
        // 顶边一旦贴到镜面线（`.offset(y = band).height(height)`），子图层就会被 DstIn
        // 的矩形裁在镜面线以下 —— 而图层的翻折轴在自身 y = band 处，于是整块倒影
        // 被下推 band。2026-10-27 第 85 批真机就是这么在镜下留出一条 **34.0dp 空白带**
        // （实测 std 22，正常倒影 60~80，宽度正好等于 [CoverRamp]）。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(nodeHeight)
                .rampMask(fadeBrush),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(nodeHeight)
                    .reflectionBlur(
                        progressive = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                        bottom = height,
                    ),
            ) {
                RampLayerContent(
                    cover = cover,
                    band = band,
                    heroHeight = heroHeight,
                    contentScale = contentScale,
                )
            }
        }

        // 越往下压暗一点，白字才立得住。从镜面线开始连续增长，没有起跳点。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(height)
                .offset(y = band)
                .background(ScrimBrush),
        )
    }
}

/**
 * 整张封面位图在倒影节点里的落点（节点像素坐标）—— **与封面框里的 `Image` 同源**。
 *
 * 取景链照抄 `PainterNode`：`ContentScale.computeScaleFactor` → 落点尺寸取整 →
 * `Alignment.align` 取整。于是出血区里重画的封面与上方封面 Image 落在同一批像素上
 * （节点顶在屏幕上的位置是 `heroFramePx - seamPx`，[top] 加上它正好回到封面框的
 * 原点），叠在镜面线以上看不出第二层；镜面线以下则把**同一张位图**绕镜面线翻折，
 * 接缝两侧是同一张位图的相邻行。
 *
 * [top] 是**未裁剪**的落点：封面框顶在镜面线上方 [heroFramePx]，所以它通常是负的，
 * 由绘制方裁到节点范围里（见 [RampLayerContent]）。
 */
internal data class CoverPlacement(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)

/** 按 `Image` 的实际绘制路径算出封面在节点里的整数落点，见 [CoverPlacement]。 */
internal fun coverPlacement(
    coverWidth: Int,
    coverHeight: Int,
    nodeWidth: Int,
    heroFramePx: Int,
    seamPx: Int,
    scaleX: Float,
    scaleY: Float,
    alignment: Alignment,
): CoverPlacement {
    val dst = IntSize(
        (coverWidth * scaleX).roundToInt(),
        (coverHeight * scaleY).roundToInt(),
    )
    val offset = alignment.align(dst, IntSize(nodeWidth, heroFramePx), LayoutDirection.Ltr)
    return CoverPlacement(
        left = offset.x,
        top = seamPx - heroFramePx + offset.y,
        width = dst.width,
        height = dst.height,
    )
}

/**
 * 同一张位图绕镜面线 `y = seamPx` 翻折后的纵向范围，返回 `(上边界..下边界)` 两个边界
 * （节点像素坐标，下边界是排他的）。
 *
 * 封面框在节点里占 `[seamPx - heroFramePx, seamPx]`，翻折是 `y ↦ 2·seamPx − y`：
 * 框底（封面最底一行）落在 `seamPx`，整幅镜像落在 `[seamPx, seamPx + heroFramePx]`。
 * **上下都不能多画 1px**：2026-12-15 之前的写法是 `floor(dstTop)` 加
 * `ceil(dstHeight) + 1`，把镜像整体上移 1px、纵向多拉 1px，接缝两侧的内容对不齐；
 * 现在落点是整数像素、高度就是 `placement.height`，没有取整补丁。绘制时再裁到
 * `[seamPx, 节点底]`，因此超过镜面线的部分（竖版封面比框高）不会盖到封面上。
 */
internal fun mirrorBounds(placement: CoverPlacement, seamPx: Int): IntRange =
    (2 * seamPx - (placement.top + placement.height))..(2 * seamPx - placement.top)

/**
 * 节点第 [nodeY] 行对应封面框里的第几行（框内坐标，0 = 封面顶、[heroHeight] = 镜面线）。
 *
 * 镜面线以上是封面本体（[band] 那一段），以下是以镜面线为轴的镜像：往下走一行，
 * 封面往上退一行。**这一条是整个倒影几何的唯一真相** —— 画布照它取像素，
 * 测试照它验算，两边不可能各说各话。
 */
internal fun coverRowAt(nodeY: Float, band: Float, heroHeight: Float): Float =
    if (nodeY <= band) heroHeight - band + nodeY
    else heroHeight - (nodeY - band)

/**
 * 一层阶梯的内容：出血区画封面本体，镜面线以下画整张封面的镜像。
 *
 * **用画布按像素画，不用 `Image` 摆位。** 上一版把定位交给 `Image` 的 `contentScale` +
 * `BottomCenter`：那条路径的正确性依赖"缩放后的位图高度恰好等于节点高度"，源图一竖
 * （裁切量不为 0）这个前提就破了 —— 倒影会整体上下滑一截，把封面的**中段**搬进过渡带。
 * 2026-10-23 真机就是这么"封面出现两次"的：过渡带里出现倒着的面具、倒着的 SWING 和
 * 倒着的脸，而原图对应那几行只是衬衫和背景。
 *
 * 翻折用 `translate(0, 2·seam) · scale(1, -1)` 绕镜面线做，不经过任何 layout 节点 ——
 * 偏移量为 0，没有可以"滑掉"的自由度。画的是**整张位图**（不做行数裁剪、不取整源矩形），
 * 所以镜像与封面是同一套采样：镜面线处是封面框底那一行，往下严格逐行退回。
 *
 * ## 2026-12-15：出血区重新填上封面（见 [CoverRamp]）
 *
 * 第 84 批曾把出血区留空（只为了把图层顶边挪进封面、不叠第二层像素）。换成单层渐进
 * 模糊后留空会出事：同一个模糊层在贴缝几行的核会取样镜面线上方的透明像素，把 alpha
 * 稀释成一条横贯全宽的暗线。现在：
 *
 *  · 出血区（`[0, seamPx]`）里用与封面框 **完全相同的取景与整数落点**重画一次封面
 *    （[coverPlacement]）—— 与上面的 `Image` 逐像素重合，不会读成重影；
 *  · 镜面线以下（`[seamPx, 节点底]`）把同一张位图翻折（[mirrorBounds]），整层
 *    从上到下没有透明像素，模糊核在接缝处取样到的全是实心的封面/镜像像素；
 *  · 像素坐标一律用布局的整数像素（`roundToPx`），不再拿 `Dp.toPx()` 的小数去取整 ——
 *    那会让镜面线和真实布局差出半个到一个像素，接缝两侧整体错位。
 */
@Composable
private fun RampLayerContent(
    cover: ImageBitmap,
    band: Dp,
    heroHeight: Dp,
    contentScale: ContentScale,
) {
    val density = LocalDensity.current
    val seamPx = with(density) { band.roundToPx() }
    val heroFramePx = with(density) { heroHeight.roundToPx() }

    Canvas(modifier = Modifier.fillMaxSize()) {
        // 取景换算放在绘制里做：`size` 只有到这里才是最终宽度。
        val factor = contentScale.computeScaleFactor(
            Size(cover.width.toFloat(), cover.height.toFloat()),
            Size(size.width, heroFramePx.toFloat()),
        )
        val placement = coverPlacement(
            coverWidth = cover.width,
            coverHeight = cover.height,
            nodeWidth = size.width.roundToInt(),
            heroFramePx = heroFramePx,
            seamPx = seamPx,
            scaleX = factor.scaleX,
            scaleY = factor.scaleY,
            alignment = CoverLayout.HeroContentAlignment,
        )
        val dstOffset = IntOffset(placement.left, placement.top)
        val dstSize = IntSize(placement.width, placement.height)
        val srcSize = IntSize(cover.width, cover.height)
        val seam = seamPx.toFloat()

        // 1) 出血区：封面本体（与封面框里的 Image 同一落点），裁到镜面线以上。
        clipRect(top = 0f, bottom = seam) {
            drawImage(
                image = cover,
                srcOffset = IntOffset.Zero,
                srcSize = srcSize,
                dstOffset = dstOffset,
                dstSize = dstSize,
                filterQuality = FilterQuality.Low,
            )
        }

        // 2) 镜面线以下：同一张位图绕 y = seam 翻折，裁到 [seam, 节点底]。
        clipRect(top = seam, bottom = size.height) {
            withTransform({
                translate(left = 0f, top = 2f * seam)
                scale(scaleX = 1f, scaleY = -1f, pivot = Offset.Zero)
            }) {
                drawImage(
                    image = cover,
                    srcOffset = IntOffset.Zero,
                    srcSize = srcSize,
                    dstOffset = dstOffset,
                    dstSize = dstSize,
                    filterQuality = FilterQuality.Low,
                )
            }
        }
    }
}

/** 倒影区的压暗渐变：镜面线处透明，到倒影 [ScrimFullAt] 处到 [ScrimMax]，一直保持到页底。 */
private val ScrimBrush: Brush = Brush.verticalGradient(
    0f to Color.Transparent,
    ScrimFullAt to Color.Black.copy(alpha = ScrimMax),
    1f to Color.Black.copy(alpha = ScrimMax),
)

private fun FloatArray.toBlackBrush(): Brush {
    val stops = Array(size) { index ->
        (index.toFloat() / (size - 1).toFloat()) to Color.Black.copy(alpha = this[index])
    }
    return Brush.verticalGradient(*stops)
}

/**
 * 纵向包络：按 [Brush] 的 alpha 把内容 DstIn 掉。
 *
 * **调用方必须把它写在 `blur` 的外面**（`.rampMask(...).blur(...)`）：写在里面的话
 * 包络自己会被模糊，`Rectangle` 的边缘掉光也一并落进来。
 */
private fun Modifier.rampMask(brush: Brush): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            drawRect(brush = brush, blendMode = BlendMode.DstIn)
        }

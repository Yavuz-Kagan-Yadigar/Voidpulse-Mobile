package org.voidpulse.viz

import android.graphics.Paint
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import org.voidpulse.audio.DspSettings

/** Narrowest bar that still reads as a bar rather than a hairline. */
private const val MIN_BAR_PX = 2

/**
 * How much of the achievable bar count an exactly-dividing pitch must keep to
 * be worth taking.
 */
private const val DIVISOR_WORTH_IT = 0.85f

/**
 * Draws the spectrum in one of the desktop build's four styles.
 *
 * The desktop composes bars into a raw uint32 ARGB buffer and blits it as one
 * QImage (controlbar.py:1578) because per-bar QPainter calls could not hold
 * 60 fps. The same conclusion holds here for the same reason -- the cost is
 * per-call overhead, not pixels -- so all 256 bars go down the pipe as a single
 * primitive; only the mechanism differs.
 */
@Composable
fun SpectrumVisualizer(
    engine: SpectrumEngine,
    color: Color,
    modifier: Modifier = Modifier,
    style: DspSettings.VizStyle = DspSettings.VizStyle.BARS,
    barGap: Dp = 1.dp,
    inverted: Boolean = false,
) {
    // Its own layer, deliberately. Without one, invalidating this node sixty
    // times a second forces the whole window's display list to be re-recorded
    // -- measured at 3.6 ms a frame with nothing else changing. A graphics
    // layer confines the invalidation to these pixels.
    Spacer(
        modifier.graphicsLayer { }
            .then(SpectrumElement(engine, color, style, barGap, inverted))
    )
}

private data class SpectrumElement(
    private val engine: SpectrumEngine,
    private val color: Color,
    private val style: DspSettings.VizStyle,
    private val barGap: Dp,
    private val inverted: Boolean,
) : ModifierNodeElement<SpectrumNode>() {
    override fun create() = SpectrumNode(engine, color, style, barGap, inverted)
    override fun update(node: SpectrumNode) = node.set(engine, color, style, barGap, inverted)
}

/**
 * The draw node itself.
 *
 * A node rather than a `Canvas { }` so the frame clock can call
 * [invalidateDraw] on it directly. The Canvas version read a Compose state the
 * frame clock wrote, which repaints the right pixels but charges a global
 * snapshot apply -- every observer in the app revalidated -- for each of the
 * sixty frames a second.
 *
 * Every buffer it draws through is allocated once and reused: at 60 fps a Path
 * per frame is a megabyte a minute of garbage, and the collection lands as a
 * dropped frame.
 */
private class SpectrumNode(
    private var engine: SpectrumEngine,
    private var color: Color,
    private var style: DspSettings.VizStyle,
    private var barGap: Dp,
    private var inverted: Boolean,
) : Modifier.Node(), DrawModifierNode, LayoutAwareModifierNode, VizSink {

    // Guarded: the engine drops every sink when the last visualiser goes away,
    // and that can land between this node leaving the tree and its onDetach.
    override fun invalidateViz() { if (isAttached) invalidateDraw() }

    /**
     * Measured, not observed during draw.
     *
     * The engine needs these before anything paints -- a node whose size is not
     * known yet would otherwise contribute a wrong bar count for one frame, and
     * that frame is visible: it changes the bar width, and with it whether the
     * bar ends are square or rounded.
     */
    override var vizBarBudget = 0
        private set

    override var vizPixelHeight = 0
        private set

    override fun onRemeasured(size: IntSize) {
        vizPixelHeight = size.height.coerceAtLeast(1)
        val gap = with(requireDensity()) { barGap.toPx() }.roundToInt().coerceAtLeast(1)
        vizBarBudget = evenBudget(size.width, gap)
    }

    /**
     * Bar geometry as flat x0,y0,x1,y1 quads for `Canvas.drawLines`, in two
     * buckets because dividing a pixel width into n bars leaves the bars one
     * pixel apart in width. One `drawLines` per bucket, so two calls a frame.
     */
    private var linesA = FloatArray(SpectrumMapper.VIZ_BANDS * 4)
    private var linesB = FloatArray(SpectrumMapper.VIZ_BANDS * 4)
    private var paint: Paint? = null
    private val path = Path()
    private val fillPath = Path()

    fun set(
        engine: SpectrumEngine,
        color: Color,
        style: DspSettings.VizStyle,
        barGap: Dp,
        inverted: Boolean,
    ) {
        if (engine !== this.engine) {
            if (isAttached) {
                this.engine.removeSink(this)
                engine.addSink(this)
            }
            this.engine = engine
        }
        this.color = color
        this.style = style
        this.barGap = barGap
        this.inverted = inverted
        invalidateDraw()
    }

    override fun onAttach() { engine.addSink(this) }

    override fun onDetach() { engine.removeSink(this) }

    override fun ContentDrawScope.draw() {
        val bars = engine.bars
        val n = engine.barCount.coerceAtMost(bars.size)
        if (n > 0) {
            when (style) {
                DspSettings.VizStyle.BARS -> drawBars(bars, n)
                DspSettings.VizStyle.FILL -> drawCurve(bars, n, fill = true, stroke = false)
                DspSettings.VizStyle.LINE -> drawCurve(bars, n, fill = false, stroke = true)
                DspSettings.VizStyle.LINE_FILL -> drawCurve(bars, n, fill = true, stroke = true)
            }
        }
        drawContent()
    }

    /**
     * Every bar in two draw calls, on the pixel grid.
     *
     * One `drawRoundRect` per bar measured at ~22 ms a frame on a Unisoc tablet
     * -- about 45 fps, with visible stalls -- and plain `drawRect` per bar was
     * still 256 paint set-ups and 256 display-list ops a frame. A bar is a
     * thick vertical line, so the spectrum goes down the pipe as `drawLines`
     * over float arrays that are filled in place: two calls into Skia, two
     * batches on the GPU, nothing allocated.
     *
     * **Snapped to whole pixels, and therefore not antialiased.** A bar is an
     * axis-aligned rectangle; the only thing antialiasing does to one is blur
     * its two vertical edges, and at four pixels wide that is half the bar. It
     * also costs: every bar becomes a coverage-blended quad on a tile-based GPU
     * where an opaque one would not be. Rounding each bar to an integer left
     * edge and an integer width makes the edges land on pixel boundaries, where
     * antialiasing has nothing left to do -- crisper *and* cheaper.
     *
     * **The boundaries are divided, not rounded.** Snapping a constant bar
     * width onto a fractional slot is what the first version did, and it does
     * not work: 256 bars across 1200 pixels is a slot of 4.6875, so a 4-pixel
     * bar left a gap of one pixel twice and none the third time, and every
     * third pair of bars fused into one 8-pixel block. On the tablet that read
     * as the bars being grouped rather than evenly spaced. Taking each bar's
     * span as `i * width / n` in integer arithmetic instead gives every gap
     * exactly [barGap] pixels and puts the fraction into the bar widths, which
     * differ by at most one pixel and never touch.
     */
    private fun DrawScope.drawBars(bars: FloatArray, n: Int) {
        val wPx = size.width.toInt()
        val h0 = size.height.toInt()
        if (wPx <= 0 || h0 <= 0) return
        // A gap of less than a whole pixel cannot be drawn evenly, so it is a
        // whole pixel; this is also what makes every gap identical.
        val gap = barGap.toPx().roundToInt().coerceAtLeast(1)

        var wA = -1
        var wB = -1
        var kA = 0
        var kB = 0
        var x0 = 0
        for (i in 0 until n) {
            val x1 = ((i + 1).toLong() * wPx / n).toInt()
            val barW = (x1 - x0 - gap).coerceAtLeast(1)
            val h = (bars[i] * h0 + 0.5f).toInt().coerceIn(0, h0)
            if (h > 0) {
                // Rounded ends only on genuinely wide bars: rounding is arcs
                // for the GPU to tessellate, and at 256 bars it was the most
                // expensive thing on screen -- 6.2 ms of draw-command time a
                // frame on a Mali G52 against 1.4 ms for plain rects. Below
                // about ten pixels nobody can see the difference anyway.
                // Rounded only at full quality: the governor steps the bar
                // count down when the device is short of time, which makes the
                // bars wide enough to qualify -- and buying arc tessellation
                // with a budget we have just admitted we do not have is the
                // wrong way round.
                val rounded = barW >= 10 && engine.qualityLevel == 0
                val cap = if (rounded) barW / 2f else 0f
                // Inverted bars hang from the top edge instead of standing on
                // the bottom one, which is how the desktop's overlay draws them
                // -- docked under the progress bar and growing down from it
                // (blackout_overlay.py:406, `QRectF(x, viz_y, bw, h)`).
                var top = if (inverted) cap else (h0 - h).toFloat() + cap
                var bottom = if (inverted) h.toFloat() - cap else h0.toFloat() - cap
                if (top > bottom) {
                    val mid = if (inverted) cap else h0 - cap
                    top = mid
                    bottom = mid
                }
                // Integer left edge plus integer width puts both edges of the
                // stroke on pixel boundaries, whether the width is odd or even.
                val cx = x0 + barW / 2f
                if (wA < 0 || barW == wA) {
                    wA = barW
                    linesA[kA] = cx; linesA[kA + 1] = top
                    linesA[kA + 2] = cx; linesA[kA + 3] = bottom
                    kA += 4
                } else {
                    wB = barW
                    linesB[kB] = cx; linesB[kB + 1] = top
                    linesB[kB + 2] = cx; linesB[kB + 3] = bottom
                    kB += 4
                }
            }
            x0 = x1
        }
        if (kA > 0) strokeBars(linesA, kA, wA)
        if (kB > 0) strokeBars(linesB, kB, wB)
    }

    private fun DrawScope.strokeBars(buf: FloatArray, count: Int, barW: Int) {
        val rounded = barW >= 10 && engine.qualityLevel == 0
        val p = paint ?: Paint().also { paint = it }
        p.reset()
        p.isAntiAlias = rounded
        p.style = Paint.Style.STROKE
        p.strokeWidth = barW.toFloat()
        p.strokeCap = if (rounded) Paint.Cap.ROUND else Paint.Cap.BUTT
        p.color = color.toArgb()
        drawIntoCanvas { it.nativeCanvas.drawLines(buf, 0, count, p) }
    }

    /**
     * How many bars this canvas should ask for.
     *
     * The most it can resolve is a bar every [MIN_PITCH] pixels, capped at
     * [SpectrumMapper.VIZ_BANDS]. A count whose pitch divides the width exactly
     * is nicer -- every bar the same width, not merely every gap -- so one is
     * preferred when there is a divisor near the top of that range.
     *
     * Only near the top, though. 1200 pixels divides into 240 bars of five, a
     * pixel's worth of detail given up for perfect regularity. 434 pixels, the
     * blackout overlay's width, has no divisor until a pitch of seven -- and
     * taking it dropped the overlay from 144 bars to 62, which is not a
     * tidier spectrum, it is half a spectrum. Below [DIVISOR_WORTH_IT] of the
     * bars the canvas could show, the plain ratio wins and the drawing carries
     * the remainder in the bar widths, where it costs a pixel each.
     */
    private fun evenBudget(widthPx: Int, gap: Int): Int {
        if (widthPx <= 0) return 1
        val minPitch = gap + MIN_BAR_PX
        val most = (widthPx / minPitch).coerceIn(1, SpectrumMapper.VIZ_BANDS)
        var pitch = maxOf(minPitch, (widthPx + SpectrumMapper.VIZ_BANDS - 1) / SpectrumMapper.VIZ_BANDS)
        val limit = pitch + 8      // bounded: a prime width has no divisor to find
        while (pitch <= limit) {
            if (widthPx % pitch == 0) {
                val n = widthPx / pitch
                return if (n >= most * DIVISOR_WORTH_IT) n else most
            }
            pitch++
        }
        return most
    }

    private fun DrawScope.drawCurve(bars: FloatArray, n: Int, fill: Boolean, stroke: Boolean) {
        val step = size.width / (n - 1).coerceAtLeast(1)
        // Rewound rather than rebuilt: the point list is the same length every
        // frame, so this reuses the native buffer instead of freeing it.
        val outline = path.asAndroidPath()
        outline.rewind()
        // The edge the curve is anchored to: the bottom normally, the top when
        // inverted, so the filled area stays between the curve and its baseline.
        val base = if (inverted) 0f else size.height
        for (i in 0 until n) {
            val x = i * step
            val amp = (bars[i] * size.height).coerceIn(0f, size.height)
            val y = if (inverted) amp else size.height - amp
            if (i == 0) outline.moveTo(x, y) else outline.lineTo(x, y)
        }
        if (fill) {
            val closed = fillPath.asAndroidPath()
            closed.rewind()
            closed.addPath(outline)
            closed.lineTo(size.width, base)
            closed.lineTo(0f, base)
            closed.close()
            drawPath(fillPath, color = color.copy(alpha = if (stroke) 0.35f else 0.7f))
        }
        if (stroke) drawPath(path, color = color, style = Stroke(width = 3f))
    }
}

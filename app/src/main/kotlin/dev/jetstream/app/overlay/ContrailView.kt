package dev.jetstream.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.os.SystemClock
import android.view.View
import dev.jetstream.app.overlay.OrbView.Companion.ORB_CYAN
import dev.jetstream.app.overlay.OrbView.Companion.TRAIL_VIOLET
import dev.jetstream.app.overlay.OrbView.Companion.withAlpha
import dev.jetstream.core.gesture.Bounds
import dev.jetstream.core.gesture.Gesture
import dev.jetstream.core.gesture.Point
import dev.jetstream.core.gesture.Stroke
import kotlin.math.hypot

/**
 * Shows where the agent touches. A contrail streaks from the orb to each touch and lands as a ripple; a swipe leaves a
 * streak along its path. It never delays the touch itself, which is already under way when this is called.
 */
class ContrailView(context: Context, private val orbCenter: () -> PointF?) : View(context) {
    private class Mark(val points: List<Point>, val from: PointF?, val startAt: Long, val moveMs: Long)

    private val marks = ArrayList<Mark>()
    private val density = resources.displayMetrics.density
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val streak = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 6f * density
    }
    private val spotRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SPOT_AMBER
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
    }
    private val spotPath = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SPOT_AMBER
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 3f * density
    }
    private val origin = IntArray(2)
    private val path = Path()
    private var spot: Bounds? = null
    private var spotFrom: PointF? = null
    private val spotSince = SystemClock.uptimeMillis()

    /** A pulsing ring around [bounds] and a dashed contrail to it from the orb, or none when it is null. */
    fun spot(bounds: Bounds?) {
        spot = bounds
        spotFrom = bounds?.let { orbCenter() }
        invalidate()
    }

    fun show(gesture: Gesture) {
        val now = SystemClock.uptimeMillis()
        val from = orbCenter()
        gesture.strokes.forEach { stroke ->
            marks += Mark(stroke.points, from, now + stroke.startMs, stroke.holdMs + stroke.durationMs)
        }
        invalidate()
    }

    fun press(at: Point) = show(Gesture(listOf(Stroke(listOf(at), 0, PRESS_MS))))

    override fun onDraw(canvas: Canvas) {
        getLocationOnScreen(origin)
        canvas.translate(-origin[0].toFloat(), -origin[1].toFloat())
        val now = SystemClock.uptimeMillis()
        spot?.let { drawSpot(canvas, it, now) }
        val done = ArrayList<Mark>()
        for (mark in marks) {
            val elapsed = now - mark.startAt
            if (elapsed < 0) continue
            if (!drawMark(canvas, mark, elapsed.toFloat())) done += mark
        }
        marks.removeAll(done.toSet())
        if (marks.isNotEmpty() || spot != null) postInvalidateOnAnimation()
    }

    /** False once the mark has faded out. */
    private fun drawMark(canvas: Canvas, mark: Mark, elapsed: Float): Boolean {
        val target = mark.points.first()
        val from = mark.from?.takeIf { hypot(it.x - target.x, it.y - target.y) > MIN_FLIGHT_DP * density }
        val flight = if (from == null) 0f else FLIGHT_MS
        if (from != null) drawFlight(canvas, from, target, elapsed / FLIGHT_MS)
        val landed = elapsed - flight
        if (landed < 0) return true

        if (mark.points.size > 1) {
            val reveal = (landed / mark.moveMs.coerceAtLeast(1)).coerceIn(0f, 1f)
            val fade = ((landed - mark.moveMs) / FADE_MS).coerceIn(0f, 1f)
            drawStreak(canvas, mark.points, reveal, 1f - fade)
        }
        val pop = (landed / RIPPLE_MS).coerceIn(0f, 1f)
        val radius = (10f + 30f * ease(pop)) * density
        ring.color = withAlpha(TRAIL_VIOLET, ((1f - pop) * 255).toInt())
        canvas.drawCircle(target.x, target.y, radius, ring)
        dot.color = withAlpha(ORB_CYAN, ((1f - pop) * 140).toInt())
        canvas.drawCircle(target.x, target.y, radius * 0.55f, dot)
        return landed < maxOf(RIPPLE_MS, mark.moveMs + FADE_MS)
    }

    private fun drawFlight(canvas: Canvas, from: PointF, to: Point, progress: Float) {
        if (progress >= 1f + TAIL) return
        val head = ease(progress.coerceAtMost(1f))
        val tail = (progress - TAIL).coerceIn(0f, 1f).let(::ease)
        val (cx, cy) = control(from, to)
        val steps = TRAIL_SEGMENTS
        var px = 0f
        var py = 0f
        for (i in 0..steps) {
            val u = tail + (head - tail) * i / steps
            val inv = 1 - u
            val x = inv * inv * from.x + 2 * inv * u * cx + u * u * to.x
            val y = inv * inv * from.y + 2 * inv * u * cy + u * u * to.y
            if (i > 0) {
                val share = i / steps.toFloat()
                streak.color = withAlpha(blendTrail(share), (30 + 225 * share).toInt())
                streak.strokeWidth = (1f + 6f * share) * density
                canvas.drawLine(px, py, x, y, streak)
            }
            px = x
            py = y
        }
        if (progress < 1f) {
            dot.color = withAlpha(ORB_CYAN, 90)
            canvas.drawCircle(px, py, 11f * density, dot)
            dot.color = withAlpha(0xFFFFFFFF.toInt(), 240)
            canvas.drawCircle(px, py, 4.5f * density, dot)
        }
    }

    private fun drawStreak(canvas: Canvas, points: List<Point>, reveal: Float, opacity: Float) {
        if (opacity <= 0f) return
        val shown = (1 + ((points.size - 1) * reveal).toInt()).coerceAtMost(points.size)
        path.reset()
        path.moveTo(points[0].x, points[0].y)
        for (i in 1 until shown) path.lineTo(points[i].x, points[i].y)
        streak.color = withAlpha(TRAIL_VIOLET, (opacity * 70).toInt())
        streak.strokeWidth = 14f * density
        canvas.drawPath(path, streak)
        streak.color = withAlpha(ORB_CYAN, (opacity * 220).toInt())
        streak.strokeWidth = 5f * density
        canvas.drawPath(path, streak)
        val head = points[shown - 1]
        dot.color = withAlpha(0xFFFFFFFF.toInt(), (opacity * 230).toInt())
        canvas.drawCircle(head.x, head.y, 6f * density, dot)
    }

    private fun drawSpot(canvas: Canvas, b: Bounds, now: Long) {
        val phase = ((now - spotSince) % PULSE_MS) / PULSE_MS.toFloat()
        val grow = (6f + 10f * phase) * density
        spotRing.alpha = ((1f - phase) * 255).toInt().coerceIn(60, 255)
        canvas.drawRoundRect(b.left - grow, b.top - grow, b.right + grow, b.bottom + grow, 16f * density, 16f * density, spotRing)
        val from = spotFrom ?: return
        val to = Point(b.centerX, b.centerY)
        val (cx, cy) = control(from, to)
        path.reset()
        path.moveTo(from.x, from.y)
        path.quadTo(cx, cy, to.x, to.y)
        spotPath.pathEffect = DashPathEffect(floatArrayOf(10f * density, 8f * density), -phase * 18f * density)
        spotPath.alpha = 200
        canvas.drawPath(path, spotPath)
    }

    /** Bows the path to one side so it reads as a throw rather than a ruler line. */
    private fun control(from: PointF, to: Point): Pair<Float, Float> {
        val mx = (from.x + to.x) / 2
        val my = (from.y + to.y) / 2
        val dx = to.x - from.x
        val dy = to.y - from.y
        val side = if (dx >= 0) -1f else 1f
        return Pair(mx + side * dy * BOW, my - side * dx * BOW)
    }

    private fun blendTrail(share: Float): Int {
        fun ch(shift: Int) = ((ORB_CYAN shr shift and 0xFF) + (((TRAIL_VIOLET shr shift and 0xFF) - (ORB_CYAN shr shift and 0xFF)) * (1 - share)).toInt()) shl shift
        return ch(16) or ch(8) or ch(0)
    }

    private fun ease(x: Float) = 1f - (1f - x) * (1f - x)

    private companion object {
        const val FLIGHT_MS = 230f
        const val TAIL = 0.6f
        const val TRAIL_SEGMENTS = 24
        const val RIPPLE_MS = 450f
        const val FADE_MS = 450f
        const val PRESS_MS = 60L
        const val PULSE_MS = 1100L
        const val MIN_FLIGHT_DP = 48f
        const val BOW = 0.18f
        const val SPOT_AMBER = 0xFFFACC15.toInt()
    }
}

package dev.jetstream.core.agent

import dev.jetstream.core.device.DeviceController
import dev.jetstream.core.device.PixelArea
import dev.jetstream.core.device.Screenshot
import dev.jetstream.core.tools.ImagePoint
import kotlinx.coroutines.delay
import kotlin.math.abs

/**
 * How the screen stood just before a touch. [picture] is the last look, when nothing has been done since it was taken.
 * [signature] is null when the element list could not be read.
 */
class ScreenBefore(val app: String?, val signature: Int?, val changes: Long, val picture: Screenshot?)

/** Whether a touch did anything, told from the app in front, the element list, the system's change reports and the picture. */
class TouchCheck(private val device: DeviceController) {

    suspend fun before(picture: Screenshot?): ScreenBefore {
        // A picture is only worth keeping on a device that can read one back.
        val comparable = picture?.takeIf { quietly { device.pixels(it, PixelArea(0, 0, 1, 1)) } != null }
        return ScreenBefore(device.currentPackage(), quietly { ScreenFinder.signature(device.uiTree()) }, device.screenChanges(), comparable)
    }

    /**
     * True once the screen has changed since [before], false when it stayed the same for [waitMs], and null when this
     * device gives nothing to tell by: no change reports and no picture to compare with. With [reportsCount] false a
     * change report alone is not enough, which is for waits long enough that an app's own updates would come in.
     * [drawnIn] is the part of the picture a stroke went over, looked at closely so a faint line counts.
     */
    suspend fun changed(
        before: ScreenBefore,
        waitMs: Long = WAIT_MS,
        reportsCount: Boolean = true,
        drawnIn: PixelArea? = null,
    ): Boolean? {
        if (before.signature == null) return null
        if (before.picture == null && before.changes < 0) {
            device.awaitIdle(POLL_MS, waitMs)
            return if (listChanged(before)) true else null
        }
        // Reading the element list can take most of a second on a busy screen, so it is read only when the system
        // reports a change, and the time it takes counts against the wait.
        var seen = Long.MIN_VALUE
        var waited = 0L
        while (true) {
            val reports = device.screenChanges()
            if (before.changes < 0 || reports != seen || waited >= waitMs) {
                seen = reports
                val started = System.nanoTime()
                if (listChanged(before)) return true
                waited += (System.nanoTime() - started) / 1_000_000
            }
            if (reportsCount && before.picture == null && before.changes >= 0 && reports > before.changes) return true
            if (waited >= waitMs) break
            delay(POLL_MS)
            waited += POLL_MS
        }
        val picture = before.picture ?: return if (reportsCount) false else null
        val now = try {
            device.screenshot(picture.imageSize, JPEG_QUALITY)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return if (before.changes < 0) null else device.screenChanges() > before.changes
        }
        val differs = quietly {
            Pictures.differ(device, picture, now)?.let { it || (drawnIn != null && Pictures.faintIn(device, picture, now, drawnIn) == true) }
        }
        return differs ?: (if (before.changes < 0) null else device.screenChanges() > before.changes)
    }

    suspend fun globeMoved(before: ScreenBefore): Boolean? {
        val picture = before.picture ?: return null
        delay(1000)
        if (device.currentPackage() != before.app) return false
        val now = quietly { device.screenshot(picture.imageSize, JPEG_QUALITY) } ?: return null
        return quietly { Pictures.globeMoved(device, picture, now) }
    }

    /** A list that cannot be read is taken as changed: nothing is pressed again on a screen that is not known. */
    private suspend fun listChanged(before: ScreenBefore): Boolean =
        device.currentPackage() != before.app || (quietly { ScreenFinder.signature(device.uiTree()) } ?: return true) != before.signature

    private suspend fun <T> quietly(read: suspend () -> T): T? = try {
        read()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    companion object {
        const val WAIT_MS = 900L
        const val POLL_MS = 150L
        private const val JPEG_QUALITY = 70
    }
}

/** Compares two screenshots of the same size, leaving out the status bar, whose clock and icons change on their own. */
object Pictures {
    suspend fun differ(device: DeviceController, a: Screenshot, b: Screenshot): Boolean? {
        if (a.imageSize != b.imageSize) return true
        val top = (a.imageSize.height * STATUS_BAR_SHARE).toInt()
        val area = PixelArea(0, top, a.imageSize.width, a.imageSize.height - top)
        val one = device.pixels(a, area) ?: return null
        val two = device.pixels(b, area) ?: return null
        return differ(one, two)
    }

    /**
     * True when a few sampled pixels changed by more than JPEG noise does. A static screen captured twice comes out the
     * same, so even a word that changes counts; a blinking caret or a spinner counts too, which only means no retry.
     */
    fun differ(one: IntArray, two: IntArray): Boolean {
        if (one.size != two.size) return true
        var sampled = 0
        var changed = 0
        var i = 0
        while (i < one.size) {
            sampled++
            if (distance(one[i], two[i]) > NOISE) changed++
            i += STEP
        }
        return sampled > 0 && changed >= maxOf(MIN_CHANGED, sampled / CHANGED_ONE_IN)
    }

    suspend fun globeMoved(device: DeviceController, a: Screenshot, b: Screenshot): Boolean? {
        if (a.imageSize != b.imageSize) return null
        val width = a.imageSize.width
        val height = a.imageSize.height
        val area = PixelArea(width * 45 / 100, height * 20 / 100, width * 45 / 100, height * 60 / 100)
        val one = device.pixels(a, area) ?: return null
        val two = device.pixels(b, area) ?: return null
        return globeMoved(one, two)
    }

    fun globeMoved(one: IntArray, two: IntArray): Boolean {
        if (one.size != two.size || one.isEmpty()) return false
        var sampled = 0
        var changed = 0
        for (i in one.indices step 4) {
            sampled++
            if (distance(one[i], two[i]) > 30) changed++
        }
        return changed * 100 >= sampled * 3
    }

    /** True when a few pixels in [area] changed even slightly, as a thin light line does on a canvas. */
    suspend fun faintIn(device: DeviceController, a: Screenshot, b: Screenshot, area: PixelArea): Boolean? {
        if (a.imageSize != b.imageSize) return true
        val left = area.left.coerceIn(0, a.imageSize.width)
        val top = area.top.coerceIn(0, a.imageSize.height)
        val width = (area.left + area.width).coerceIn(left, a.imageSize.width) - left
        val height = (area.top + area.height).coerceIn(top, a.imageSize.height) - top
        if (width == 0 || height == 0) return false
        val inside = PixelArea(left, top, width, height)
        val one = device.pixels(a, inside) ?: return null
        val two = device.pixels(b, inside) ?: return null
        return faint(one, two)
    }

    fun faint(one: IntArray, two: IntArray): Boolean {
        if (one.size != two.size) return true
        var changed = 0
        for (i in one.indices) if (distance(one[i], two[i]) > FAINT_NOISE && ++changed >= FAINT_CHANGED) return true
        return false
    }

    /** The box around a stroke's points, with room for the line's width. */
    fun around(points: List<ImagePoint>): PixelArea? {
        if (points.isEmpty()) return null
        val left = points.minOf { it.x }.toInt() - STROKE_MARGIN
        val top = points.minOf { it.y }.toInt() - STROKE_MARGIN
        return PixelArea(left, top, points.maxOf { it.x }.toInt() + STROKE_MARGIN - left, points.maxOf { it.y }.toInt() + STROKE_MARGIN - top)
    }

    private fun distance(p: Int, q: Int): Int =
        maxOf(abs((p shr 16 and 0xFF) - (q shr 16 and 0xFF)), abs((p shr 8 and 0xFF) - (q shr 8 and 0xFF)), abs((p and 0xFF) - (q and 0xFF)))

    private const val STATUS_BAR_SHARE = 0.06f
    private const val STEP = 2
    private const val NOISE = 60
    private const val MIN_CHANGED = 6
    private const val CHANGED_ONE_IN = 50_000

    // A screen captured twice encodes the same, so inside a stroke's box a small change is the stroke.
    private const val FAINT_NOISE = 12
    private const val FAINT_CHANGED = 8
    private const val STROKE_MARGIN = 24
}

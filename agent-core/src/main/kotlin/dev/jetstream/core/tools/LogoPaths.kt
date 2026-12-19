package dev.jetstream.core.tools

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal object LogoPaths {
    private val shapes = mapOf(
        "batman_oval" to List(40) { index ->
            val angle = 2 * PI * index / 40
            ImagePoint(50 + 50 * cos(angle), 50 + 50 * sin(angle))
        },
        "batman_bat" to points(
            18, 16, 23, 27, 30, 35, 37, 38, 42, 34, 45, 16, 48, 29, 52, 29, 55, 16,
            58, 34, 63, 38, 70, 35, 77, 27, 82, 16, 88, 25, 93, 36, 96, 50, 92, 63,
            86, 74, 79, 81, 78, 69, 74, 62, 68, 61, 63, 65, 60, 73, 60, 82, 55, 77,
            52, 82, 50, 93, 48, 82, 45, 77, 40, 82, 40, 73, 37, 65, 32, 61, 26, 62,
            22, 69, 21, 81, 14, 74, 8, 63, 4, 50, 7, 36, 12, 25,
        ),
        "superman_shield" to points(20, 0, 80, 0, 100, 25, 50, 100, 0, 25),
        "superman_inner" to points(23, 8, 77, 8, 91, 25, 50, 88, 9, 25),
        "superman_s" to points(
            34, 12, 73, 12, 82, 25, 69, 25, 66, 20, 58, 18, 48, 19, 39, 22, 35, 26,
            37, 30, 44, 33, 55, 35, 65, 39, 71, 44, 70, 49, 66, 55, 60, 63, 53, 73,
            48, 76, 42, 67, 34, 55, 46, 55, 49, 60, 54, 60, 59, 55, 59, 51, 55, 47,
            45, 44, 34, 41, 27, 37, 22, 31, 21, 26, 24, 20, 29, 15,
        ),
    )

    val parts = shapes.keys.toList()

    fun outline(part: String, topLeft: ImagePoint, bottomRight: ImagePoint): AgentAction.MultiTouch? {
        val shape = shapes[part] ?: return null
        val width = bottomRight.x - topLeft.x
        val height = bottomRight.y - topLeft.y
        val closed = shape + shape.take(2)
        val scaled = closed.map { point ->
            ImagePoint(topLeft.x + width * point.x / 100, topLeft.y + height * point.y / 100)
        }
        return AgentAction.MultiTouch(listOf(StrokeSpec(scaled, startMs = 0, durationMs = 3000)))
    }

    private fun points(vararg coordinates: Int): List<ImagePoint> =
        coordinates.toList().chunked(2).map { (x, y) -> ImagePoint(x.toDouble(), y.toDouble()) }
}

package dev.jetstream.core.tools

import dev.jetstream.core.device.IntentKind
import dev.jetstream.core.device.IntentRequest
import dev.jetstream.core.device.MediaKey
import dev.jetstream.core.device.SystemSetting
import dev.jetstream.core.agent.PlanItem
import dev.jetstream.core.agent.ScrollDirection
import dev.jetstream.core.agent.PlanStatus
import dev.jetstream.core.device.SettingsPage
import dev.jetstream.core.gesture.Gesture
import dev.jetstream.core.screen.Size

sealed interface ParseResult {
    data class Ok(val action: AgentAction) : ParseResult
    data class Invalid(val reason: String) : ParseResult
}

/**
 * Validates raw tool input before anything touches the device. The API's strict mode already
 * constrains the shape; this re-checks it and adds the range checks a JSON schema cannot express.
 */
class ToolInputParser(private val image: Size) {

    fun parse(call: ToolCall): ParseResult = try {
        ParseResult.Ok(parseOrThrow(call))
    } catch (e: InvalidInput) {
        ParseResult.Invalid(e.message ?: "invalid input")
    }

    private class InvalidInput(message: String) : Exception(message)

    private fun parseOrThrow(call: ToolCall): AgentAction {
        val input = Fields(call.input)
        val action = when (call.name) {
            ToolCatalog.TAP -> AgentAction.Tap(input.point("x", "y"))
            ToolCatalog.DOUBLE_TAP -> AgentAction.DoubleTap(input.point("x", "y"))
            ToolCatalog.LONG_PRESS ->
                AgentAction.LongPress(input.point("x", "y"), input.long("duration_ms", 300, 5000))
            ToolCatalog.SWIPE -> AgentAction.Swipe(
                input.point("x1", "y1"), input.point("x2", "y2"), input.long("duration_ms", 50, 5000)
            )
            ToolCatalog.DRAG -> AgentAction.Drag(
                input.point("x1", "y1"), input.point("x2", "y2"), input.long("hold_ms", 0, 5000)
            )
            ToolCatalog.PINCH -> AgentAction.Pinch(
                input.point("center_x", "center_y"),
                input.distance("start_distance"),
                input.distance("end_distance"),
            )
            ToolCatalog.MULTI_TOUCH -> AgentAction.MultiTouch(strokes(input.list("strokes", 1, Gesture.MAX_STROKES)))
            ToolCatalog.DRAW_LOGO_PART -> {
                val part = input.string("part", 32)
                val topLeft = input.point("left", "top")
                val bottomRight = input.point("right", "bottom")
                if (topLeft.x >= bottomRight.x || topLeft.y >= bottomRight.y) {
                    throw InvalidInput("logo bounds must have a positive width and height")
                }
                LogoPaths.outline(part, topLeft, bottomRight)
                    ?: throw InvalidInput("part must be one of " + LogoPaths.parts.joinToString())
            }
            ToolCatalog.TYPE_TEXT -> AgentAction.TypeText(
                input.string("text", MAX_TEXT, allowEmpty = true),
                input.boolean("replace"),
                input.boolean("submit"),
            )
            ToolCatalog.PRESS_KEY -> {
                val name = input.string("key", 32)
                val key = Key.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                    ?: throw InvalidInput("key must be one of ${ToolCatalog.KEYS.joinToString()}")
                AgentAction.PressKey(key)
            }
            ToolCatalog.OPEN_APP -> AgentAction.OpenApp(input.string("name", 100))
            ToolCatalog.WAIT -> AgentAction.Wait(input.long("ms", 100, 10_000))
            ToolCatalog.SCREENSHOT -> AgentAction.TakeScreenshot
            ToolCatalog.ASK_USER -> AgentAction.AskUser(input.string("question", 500))
            ToolCatalog.ASK_USER_TO_TAP -> AgentAction.AskUserToTap(input.string("label", MAX_LABEL), input.optionalPoint("x", "y"))
            ToolCatalog.UPDATE_PLAN -> AgentAction.UpdatePlan(planItems(input.list("items", 1, ToolCatalog.MAX_PLAN_ITEMS)))
            ToolCatalog.TAP_TEXT -> AgentAction.TapText(input.string("text", MAX_LABEL), input.long("nth", 1, 20).toInt())
            ToolCatalog.SET_TOGGLE -> AgentAction.SetToggle(input.string("label", MAX_LABEL), input.boolean("on"))
            ToolCatalog.OPEN_SETTINGS -> {
                val page = input.string("page", 32)
                AgentAction.OpenSettings(
                    SettingsPage.of(page) ?: throw InvalidInput("page must be one of ${ToolCatalog.SETTINGS_PAGES.joinToString()}")
                )
            }
            ToolCatalog.SCROLL -> {
                val direction = input.string("direction", 8)
                AgentAction.Scroll(
                    ScrollDirection.entries.firstOrNull { it.name.equals(direction, true) } ?: throw InvalidInput("direction must be down, up, left or right"),
                    input.string("in", MAX_LABEL, allowEmpty = true),
                    input.long("pages", 1, 5).toInt(),
                )
            }
            ToolCatalog.SCROLL_TO_TEXT -> {
                val direction = input.string("direction", 8)
                if (direction != "down" && direction != "up") throw InvalidInput("direction must be down or up")
                AgentAction.ScrollToText(input.string("text", MAX_LABEL), direction == "down")
            }
            ToolCatalog.FINISH -> AgentAction.Finish(input.string("message", 500))
            ToolCatalog.SET_TIMER ->
                AgentAction.SetTimer(input.long("seconds", 1, 86_400).toInt(), input.string("label", MAX_LABEL, allowEmpty = true))
            ToolCatalog.SET_ALARM -> AgentAction.SetAlarm(
                input.long("hour", 0, 23).toInt(),
                input.long("minute", 0, 59).toInt(),
                input.string("label", MAX_LABEL, allowEmpty = true),
            )
            ToolCatalog.OPEN_URL -> {
                val url = input.string("url", 2000).trim()
                if (ToolCatalog.URL_SCHEMES.none { url.startsWith("$it:", ignoreCase = true) }) {
                    throw InvalidInput("url must start with one of ${ToolCatalog.URL_SCHEMES.joinToString { "$it:" }}")
                }
                AgentAction.OpenUrl(url)
            }
            ToolCatalog.SET_SYSTEM -> {
                val setting = SystemSetting.of(input.string("setting", 32))
                    ?: throw InvalidInput("setting must be one of ${ToolCatalog.SYSTEM_SETTINGS.joinToString()}")
                AgentAction.SetSystem(setting, input.long("value", 0, 100).toInt())
            }
            ToolCatalog.MEDIA_KEY -> {
                val name = input.string("key", 16)
                AgentAction.PressMediaKey(
                    MediaKey.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                        ?: throw InvalidInput("key must be one of ${ToolCatalog.MEDIA_KEYS.joinToString()}")
                )
            }
            ToolCatalog.START_INTENT -> {
                val name = input.string("kind", 32)
                val kind = IntentKind.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                    ?: throw InvalidInput("kind must be one of ${ToolCatalog.INTENT_KINDS.joinToString()}")
                val data = input.optionalString("data", 2000).trim()
                val text = input.optionalString("text", 4000)
                if (kind == IntentKind.VIEW && ToolCatalog.VIEW_SCHEMES.none { data.startsWith("$it:", ignoreCase = true) }) {
                    throw InvalidInput("data must start with one of ${ToolCatalog.VIEW_SCHEMES.joinToString { "$it:" }}")
                }
                if (kind != IntentKind.VIEW && text.isBlank()) throw InvalidInput("text must not be empty for $name")
                AgentAction.StartIntent(IntentRequest(kind, data, text, input.optionalString("package", 200).trim(), input.strings("extras")))
            }
            ToolCatalog.SET_CLIPBOARD -> AgentAction.SetClipboard(input.string("text", 10_000))
            else -> throw InvalidInput("unknown tool \"${call.name}\"")
        }
        input.rejectUnknown()
        return action
    }

    private fun planItems(raw: List<Any?>): List<PlanItem> = raw.mapIndexed { i, item ->
        val fields = Fields(item as? Map<*, *> ?: throw InvalidInput("items[$i] must be an object"))
        val status = fields.string("status", 32)
        PlanItem(
            fields.string("title", MAX_PLAN_TITLE).trim(),
            PlanStatus.of(status) ?: throw InvalidInput("status must be one of ${ToolCatalog.PLAN_STATUSES.joinToString()}"),
        ).also { fields.rejectUnknown() }
    }

    private fun strokes(raw: List<Any?>): List<StrokeSpec> {
        val strokes = raw.mapIndexed { i, item ->
            val fields = Fields(item as? Map<*, *> ?: throw InvalidInput("strokes[$i] must be an object"))
            val points = fields.list("points", 1, MAX_POINTS).mapIndexed { j, p ->
                val pf = Fields(p as? Map<*, *> ?: throw InvalidInput("strokes[$i].points[$j] must be an object"))
                pf.point("x", "y").also { pf.rejectUnknown() }
            }
            StrokeSpec(points, fields.long("start_ms", 0, 10_000), fields.long("duration_ms", 20, 10_000))
                .also { fields.rejectUnknown() }
        }
        if (strokes.maxOf { it.startMs + it.durationMs } > Gesture.MAX_DURATION_MS) {
            throw InvalidInput("gesture is longer than ${Gesture.MAX_DURATION_MS} ms")
        }
        val down = strokes.maxOf { s -> strokes.count { it.startMs <= s.startMs && s.startMs < it.startMs + it.durationMs } }
        if (down > Gesture.MAX_FINGERS) {
            throw InvalidInput("$down strokes overlap in time; at most ${Gesture.MAX_FINGERS} fingers can be down at once, so start each line after the last ends")
        }
        return strokes
    }

    private inner class Fields(private val map: Map<*, *>) {
        private val seen = mutableSetOf<String>()

        private fun raw(name: String): Any {
            seen += name
            return map[name] ?: throw InvalidInput("missing \"$name\"")
        }

        fun rejectUnknown() {
            val unknown = map.keys.map { it.toString() } - seen
            if (unknown.isNotEmpty()) throw InvalidInput("unexpected field(s): ${unknown.joinToString()}")
        }

        fun number(name: String): Double {
            val value = (raw(name) as? Number)?.toDouble() ?: throw InvalidInput("\"$name\" must be a number")
            if (value.isNaN() || value.isInfinite()) throw InvalidInput("\"$name\" must be finite")
            return value
        }

        fun long(name: String, min: Long, max: Long): Long {
            val value = number(name)
            if (value != Math.floor(value)) throw InvalidInput("\"$name\" must be a whole number")
            if (value < min || value > max) throw InvalidInput("\"$name\" must be between $min and $max")
            return value.toLong()
        }

        fun point(xName: String, yName: String): ImagePoint {
            val x = number(xName)
            val y = number(yName)
            if (x < 0 || x > image.width || y < 0 || y > image.height) {
                throw InvalidInput(
                    "($x, $y) is outside the ${image.width}x${image.height} screenshot; " +
                        "use pixel coordinates of the latest screenshot"
                )
            }
            return ImagePoint(x, y)
        }

        /** Both coordinates, or neither: left out or negative. */
        fun optionalPoint(xName: String, yName: String): ImagePoint? {
            seen += xName
            seen += yName
            val x = map[xName] as? Number
            val y = map[yName] as? Number
            if ((x == null || x.toDouble() < 0) && (y == null || y.toDouble() < 0)) return null
            return point(xName, yName)
        }

        fun distance(name: String): Double {
            val value = number(name)
            val max = 2.0 * maxOf(image.width, image.height)
            if (value < 0 || value > max) throw InvalidInput("\"$name\" must be between 0 and ${max.toInt()}")
            return value
        }

        fun string(name: String, maxLength: Int, allowEmpty: Boolean = false): String {
            val value = raw(name) as? String ?: throw InvalidInput("\"$name\" must be a string")
            if (!allowEmpty && value.isBlank()) throw InvalidInput("\"$name\" must not be empty")
            if (value.length > maxLength) throw InvalidInput("\"$name\" is longer than $maxLength characters")
            return value
        }

        fun optionalString(name: String, maxLength: Int): String {
            seen += name
            val value = map[name] ?: return ""
            if (value !is String) throw InvalidInput("\"$name\" must be a string")
            if (value.length > maxLength) throw InvalidInput("\"$name\" is longer than $maxLength characters")
            return value
        }

        /** An optional object whose values are all short strings. */
        fun strings(name: String): Map<String, String> {
            seen += name
            val value = map[name] ?: return emptyMap()
            val entries = (value as? Map<*, *>)?.entries ?: throw InvalidInput("\"$name\" must be an object")
            if (entries.size > 12) throw InvalidInput("\"$name\" has too many entries")
            return entries.associate { (key, item) ->
                if (item !is String || item.length > 2000) throw InvalidInput("\"$name\" values must be short strings")
                key.toString() to item
            }
        }

        fun boolean(name: String): Boolean =
            raw(name) as? Boolean ?: throw InvalidInput("\"$name\" must be true or false")

        fun list(name: String, min: Int, max: Int): List<Any?> {
            val value = raw(name) as? List<*> ?: throw InvalidInput("\"$name\" must be an array")
            if (value.size < min || value.size > max) throw InvalidInput("\"$name\" must have $min to $max items")
            return value
        }
    }

    companion object {
        const val MAX_TEXT = 4000
        const val MAX_POINTS = 50
        const val MAX_PLAN_TITLE = 80
        const val MAX_LABEL = 120
    }
}

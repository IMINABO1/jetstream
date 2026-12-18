package dev.jetstream.core.agent

import dev.jetstream.core.tools.ToolCall
import dev.jetstream.core.tools.ToolCatalog

/**
 * The few words the overlay shows beside the orb while a tool runs. Labels read off the screen may appear, but never
 * what the user said or what is being typed: those stay hidden unless the user turns text on.
 */
object ActionCaption {
    const val MAX_LABEL = 24

    /** Null for a tool that should leave the caption as it was. */
    fun of(call: ToolCall): String? = when (call.name) {
        ToolCatalog.TAP_TEXT -> labelled("Tapping", call.input["text"])
        ToolCatalog.TAP -> "Tapping"
        ToolCatalog.DOUBLE_TAP -> "Double-tapping"
        ToolCatalog.LONG_PRESS -> "Pressing and holding"
        ToolCatalog.SET_TOGGLE -> labelled("Switching", call.input["label"])
        ToolCatalog.SWIPE -> "Swiping"
        ToolCatalog.SCROLL -> "Scrolling"
        ToolCatalog.SCROLL_TO_TEXT -> labelled("Looking for", call.input["text"])
        ToolCatalog.DRAG -> "Dragging"
        ToolCatalog.PINCH -> "Zooming"
        ToolCatalog.MULTI_TOUCH -> "Gesturing"
        ToolCatalog.TYPE_TEXT -> "Typing"
        ToolCatalog.PRESS_KEY -> when (call.input["key"]?.toString()?.lowercase()) {
            "back" -> "Going back"
            "home" -> "Going home"
            else -> "Pressing a key"
        }
        ToolCatalog.OPEN_APP -> labelled("Opening", call.input["name"]) ?: "Opening an app"
        ToolCatalog.OPEN_SETTINGS -> "Opening Settings"
        ToolCatalog.OPEN_URL -> "Opening a link"
        ToolCatalog.START_INTENT -> "Opening"
        ToolCatalog.SET_SYSTEM -> "Changing a setting"
        ToolCatalog.SET_TIMER -> "Setting a timer"
        ToolCatalog.SET_ALARM -> "Setting an alarm"
        ToolCatalog.MEDIA_KEY -> "Media controls"
        ToolCatalog.SET_CLIPBOARD -> "Copying"
        ToolCatalog.WAIT -> "Waiting"
        ToolCatalog.SCREENSHOT -> "Looking"
        ToolCatalog.ASK_USER -> "Asking you"
        ToolCatalog.ASK_USER_TO_TAP -> "Your turn"
        ToolCatalog.FINISH -> "Finishing"
        ToolCatalog.UPDATE_PLAN -> null
        else -> "Working"
    }

    private fun labelled(verb: String, label: Any?): String? {
        val text = label?.toString()?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
        if (text.isEmpty()) return if (verb == "Opening") null else verb
        val short = if (text.length <= MAX_LABEL) text else text.take(MAX_LABEL - 1).trimEnd() + "…"
        return "$verb $short"
    }
}

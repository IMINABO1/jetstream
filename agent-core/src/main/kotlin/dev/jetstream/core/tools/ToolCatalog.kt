package dev.jetstream.core.tools

import dev.jetstream.core.agent.PlanStatus
import dev.jetstream.core.device.IntentKind
import dev.jetstream.core.device.MediaKey
import dev.jetstream.core.device.SettingsPage
import dev.jetstream.core.device.SystemSetting

/** A tool definition: name, description and a strict JSON schema, as plain maps. */
data class ToolSpec(val name: String, val description: String, val inputSchema: Map<String, Any>, val strict: Boolean = true)

object ToolCatalog {
    const val TAP = "tap"
    const val DOUBLE_TAP = "double_tap"
    const val LONG_PRESS = "long_press"
    const val SWIPE = "swipe"
    const val DRAG = "drag"
    const val PINCH = "pinch"
    const val MULTI_TOUCH = "multi_touch"
    const val DRAW_LOGO_PART = "draw_logo_part"
    const val TYPE_TEXT = "type_text"
    const val PRESS_KEY = "press_key"
    const val OPEN_APP = "open_app"
    const val WAIT = "wait"
    const val SCREENSHOT = "screenshot"
    const val ASK_USER = "ask_user"
    const val ASK_USER_TO_TAP = "ask_user_to_tap"
    const val UPDATE_PLAN = "update_plan"
    const val TAP_TEXT = "tap_text"
    const val SET_TOGGLE = "set_toggle"
    const val OPEN_SETTINGS = "open_settings"
    const val SCROLL_TO_TEXT = "scroll_to_text"
    const val SCROLL = "scroll"
    const val FINISH = "finish"
    const val SET_TIMER = "set_timer"
    const val SET_ALARM = "set_alarm"
    const val OPEN_URL = "open_url"
    const val SET_SYSTEM = "set_system"
    const val MEDIA_KEY = "media_key"
    const val START_INTENT = "start_intent"
    const val SET_CLIPBOARD = "set_clipboard"

    val SYSTEM_SETTINGS: List<String> = SystemSetting.entries.map { it.wire }
    val MEDIA_KEYS: List<String> = MediaKey.entries.map { it.name.lowercase() }
    val INTENT_KINDS: List<String> = IntentKind.entries.map { it.name.lowercase() }

    /** What a view intent may carry: the link schemes, plus turn-by-turn navigation and an app's store page. */
    val VIEW_SCHEMES: List<String> = listOf("https", "http", "geo", "mailto", "sms", "smsto", "tel", "google.navigation", "market")

    /** Links that only open something for the user to look at or finish; none of them sends or calls by itself. */
    val URL_SCHEMES: List<String> = listOf("https", "http", "geo", "mailto", "sms", "smsto", "tel")

    val KEYS: List<String> = Key.entries.map { it.name.lowercase() }
    val PLAN_STATUSES: List<String> = PlanStatus.entries.map { it.wire }
    const val MAX_PLAN_ITEMS = 12
    val SETTINGS_PAGES: List<String> = SettingsPage.entries.map { it.wire }

    private val number = mapOf("type" to "number")
    private val integer = mapOf("type" to "integer")
    private val string = mapOf("type" to "string")
    private val boolean = mapOf("type" to "boolean")

    private fun described(base: Map<String, Any>, description: String) = base + ("description" to description)

    private fun obj(vararg properties: Pair<String, Map<String, Any>>): Map<String, Any> = mapOf(
        "type" to "object",
        "properties" to linkedMapOf(*properties),
        "required" to properties.map { it.first },
        "additionalProperties" to false,
    )

    private const val PX = "in pixels of the latest screenshot"

    val all: List<ToolSpec> = listOf(
        ToolSpec(
            OPEN_SETTINGS,
            "Jump straight to a page of the system Settings app. Much faster than opening Settings and " +
                "browsing or searching. Use page main for anything not listed.",
            obj("page" to mapOf("type" to "string", "enum" to SETTINGS_PAGES)),
        ),
        ToolSpec(
            SET_TOGGLE,
            "Put a switch or checkbox in the wanted state by its label, e.g. \"Dark theme\". It finds the " +
                "control on the current screen (waiting briefly for a page that is still opening), reads it, taps " +
                "only if it has to, and confirms the new state in its result. May follow open_settings or " +
                "open_app in the same turn.",
            obj(
                "label" to described(string, "The text beside the switch, as it reads on screen"),
                "on" to described(boolean, "true to turn it on, false to turn it off"),
            ),
        ),
        ToolSpec(
            TAP_TEXT,
            "Tap the button, row, tab or link with this label. Prefer it to tap whenever the target has " +
                "visible text: it needs no coordinates and waits briefly for a screen that is still loading, so " +
                "it can follow another action in the same turn.",
            obj(
                "text" to described(string, "The label, or the start of it. Case does not matter."),
                "nth" to described(integer, "Which match to tap when several share the label, in reading order. Normally 1."),
            ),
        ),
        ToolSpec(
            SCROLL,
            "Scroll one part of the screen, the right way to scroll whenever the screen has more than one pane. It scrolls the " +
                "pane that holds the text you name, never the middle of the display, and says at once when nothing moved.",
            obj(
                "direction" to mapOf("type" to "string", "enum" to listOf("down", "up", "left", "right")),
                "in" to described(string, "Text of anything visible inside the pane or list to scroll. Empty scrolls the pane last touched, or the largest."),
                "pages" to described(integer, "How many screenfuls, 1 to 5. Normally 1."),
            ),
            strict = false,
        ),
        ToolSpec(
            SCROLL_TO_TEXT,
            "Scroll the main list until an element with this label is on screen. The result says whether it was found.",
            obj(
                "text" to described(string, "The label to look for"),
                "direction" to mapOf("type" to "string", "enum" to listOf("down", "up")),
            ),
        ),
        ToolSpec(
            SET_TIMER,
            "Start a countdown timer in the clock app directly, without opening it. Confirms its own result.",
            obj(
                "seconds" to described(integer, "Length of the countdown in seconds, 1 to 86400"),
                "label" to described(string, "A name for the timer, or an empty string"),
            ),
        ),
        ToolSpec(
            SET_ALARM,
            "Set an alarm in the clock app directly, for the next time the clock reads this hour and minute. Confirms its own result.",
            obj(
                "hour" to described(integer, "Hour of the day, 0 to 23"),
                "minute" to described(integer, "Minute, 0 to 59"),
                "label" to described(string, "A name for the alarm, or an empty string"),
            ),
        ),
        ToolSpec(
            OPEN_URL,
            "Open a link in the app that handles it: a web page or web search (https), a place or route in the maps app " +
                "(geo:0,0?q=...), a new email (mailto:), a new text message ready to edit (sms:), or a number in the dialer " +
                "(tel:). Faster than opening the app and typing. Nothing is sent or called until a later action does it.",
            obj("url" to described(string, "The full link, starting with https:, http:, geo:, mailto:, sms:, smsto: or tel:")),
        ),
        ToolSpec(
            SET_SYSTEM,
            "Change a system setting outright, with no screen involved: do_not_disturb and flashlight (value 0 for off, " +
                "100 for on), brightness, media_volume, ring_volume and alarm_volume (value 0 to 100, a percentage). " +
                "The result states what the device reports afterwards. Always prefer this to opening Settings or Quick " +
                "Settings for these. If it reports that it cannot, do it on screen instead.",
            obj(
                "setting" to mapOf("type" to "string", "enum" to SYSTEM_SETTINGS),
                "value" to described(integer, "0 to 100"),
            ),
            strict = false,
        ),
        ToolSpec(
            MEDIA_KEY,
            "Press a media button for whatever is playing: play_pause, next or previous. No screen involved.",
            obj("key" to mapOf("type" to "string", "enum" to MEDIA_KEYS)),
            strict = false,
        ),
        ToolSpec(
            START_INTENT,
            "Hand a request straight to another app instead of opening it and tapping through it. view opens data (a link: " +
                "https, geo:0,0?q=place, google.navigation:q=destination to start directions, mailto:, sms:, tel:, market:). " +
                "web_search searches the web for text. share_text opens the share sheet, or the app named in package, with text. " +
                "new_calendar_event opens a new event titled text; extras may hold beginTime and endTime (milliseconds since " +
                "1970), eventLocation and description. Nothing is sent, called or saved until a later action does it. Look at " +
                "the screen afterwards.",
            obj(
                "kind" to mapOf("type" to "string", "enum" to INTENT_KINDS),
                "data" to described(string, "The link for view; otherwise an empty string"),
                "text" to described(string, "The search, the text to share or the event title; otherwise an empty string"),
                "package" to described(string, "The package name of the app that must handle it, or an empty string for the default app"),
                "extras" to mapOf("type" to "object", "additionalProperties" to string, "description" to "Extra named values, all as strings; usually empty"),
            ),
            strict = false,
        ),
        ToolSpec(
            SET_CLIPBOARD,
            "Put text on the clipboard, ready to paste. No screen involved.",
            obj("text" to string),
            strict = false,
        ),
        ToolSpec(
            FINISH,
            "End the task without another look at the screen. Only valid as the last call of a turn whose " +
                "other calls all confirm their own result: open_app, open_settings, set_toggle, set_timer, " +
                "set_alarm, set_system, media_key, set_clipboard, press_key, wait and update_plan. If every one of them succeeds, the message is spoken and the task ends " +
                "at once; if any fails, or the turn holds any other kind of action, you get the screen back as usual.",
            obj("message" to described(string, "One short spoken sentence saying what was done, worded for the case where all of it worked")),
        ),
        ToolSpec(
            TAP,
            "Tap once at a point. Use for buttons, links, list items and focusing text fields. The result says whether " +
                "the screen changed; when it did not, other ways of pressing were tried and are listed.",
            obj("x" to described(number, "X $PX"), "y" to described(number, "Y $PX")),
        ),
        ToolSpec(
            DOUBLE_TAP,
            "Tap twice quickly at a point, e.g. to zoom a map or photo or select a word.",
            obj("x" to described(number, "X $PX"), "y" to described(number, "Y $PX")),
        ),
        ToolSpec(
            LONG_PRESS,
            "Press and hold at a point, e.g. to open a context menu or start a selection.",
            obj(
                "x" to described(number, "X $PX"),
                "y" to described(number, "Y $PX"),
                "duration_ms" to described(integer, "Hold time in milliseconds, 300 to 5000. Use 700 if unsure."),
            ),
        ),
        ToolSpec(
            SWIPE,
            "Slide one finger from a start point to an end point. Use for scrolling (swipe up to scroll " +
                "down), paging and flicks. A short duration is a flick, a long one a slow scroll.",
            obj(
                "x1" to described(number, "Start X $PX"),
                "y1" to described(number, "Start Y $PX"),
                "x2" to described(number, "End X $PX"),
                "y2" to described(number, "End Y $PX"),
                "duration_ms" to described(integer, "Travel time in milliseconds, 50 to 5000. Use 300 if unsure."),
            ),
        ),
        ToolSpec(
            DRAG,
            "Press and hold at a start point, then move to an end point and release. Use to move icons, " +
                "reorder lists and drag sliders, where a plain swipe would scroll instead.",
            obj(
                "x1" to described(number, "Start X $PX"),
                "y1" to described(number, "Start Y $PX"),
                "x2" to described(number, "End X $PX"),
                "y2" to described(number, "End Y $PX"),
                "hold_ms" to described(integer, "Hold time before moving, 0 to 5000 ms. Use 600 to pick up an item."),
            ),
        ),
        ToolSpec(
            PINCH,
            "Two-finger pinch around a centre point. end_distance larger than start_distance zooms in; " +
                "smaller zooms out.",
            obj(
                "center_x" to described(number, "Centre X $PX"),
                "center_y" to described(number, "Centre Y $PX"),
                "start_distance" to described(number, "Distance between the fingers at the start, $PX"),
                "end_distance" to described(number, "Distance between the fingers at the end, $PX"),
            ),
        ),
        ToolSpec(
            MULTI_TOUCH,
            "Generic multi-finger gesture for anything the other tools cannot express (rotation, " +
                "three-finger swipes), and for drawing. Each stroke is one finger following its points in order; " +
                "strokes whose times overlap are fingers down together, so to draw separate lines start each " +
                "stroke after the previous one ends.",
            obj(
                "strokes" to mapOf(
                    "type" to "array",
                    "description" to "1 to 20 finger paths, at most 10 of them down at the same time",
                    "items" to obj(
                        "points" to mapOf(
                            "type" to "array",
                            "description" to "Path of this finger, 1 to 50 points $PX",
                            "items" to obj("x" to number, "y" to number),
                        ),
                        "start_ms" to described(integer, "When this finger touches down, ms from gesture start"),
                        "duration_ms" to described(integer, "How long this finger takes to travel its path, ms"),
                    ),
                ),
            ),
        ),
        ToolSpec(
            DRAW_LOGO_PART,
            "Trace one precomputed closed logo outline with the active brush on the drawing canvas. " +
                "Use the same bounding rectangle for all parts of a logo, then fill inside each shape with the drawing app.",
            obj(
                "part" to mapOf("type" to "string", "enum" to LogoPaths.parts),
                "left" to described(number, "Left edge of the entire logo $PX"),
                "top" to described(number, "Top edge of the entire logo $PX"),
                "right" to described(number, "Right edge of the entire logo $PX"),
                "bottom" to described(number, "Bottom edge of the entire logo $PX"),
            ),
            strict = false,
        ),
        ToolSpec(
            TYPE_TEXT,
            "Type into the text field that currently has focus. Tap the field first if nothing is " +
                "focused. Typing into password fields is refused.",
            obj(
                "text" to described(string, "The text to enter"),
                "replace" to described(boolean, "true replaces the field's content; false appends to it"),
                "submit" to described(boolean, "true presses the keyboard's enter/search/send key afterwards"),
            ),
        ),
        ToolSpec(
            PRESS_KEY,
            "Press a system key. back and home navigate; recents shows open apps; notifications and " +
                "quick_settings open the shade; enter presses the keyboard action key.",
            obj("key" to mapOf("type" to "string", "enum" to KEYS)),
        ),
        ToolSpec(
            OPEN_APP,
            "Open an installed app by its name, e.g. \"Settings\" or \"YouTube\". Prefer this over " +
                "hunting for the icon on the home screen.",
            obj("name" to described(string, "App name as shown under its icon")),
        ),
        ToolSpec(
            WAIT,
            "Wait for the screen to finish loading or animating before the next screenshot.",
            obj("ms" to described(integer, "Milliseconds to wait, 100 to 10000")),
            strict = false,
        ),
        ToolSpec(
            SCREENSHOT,
            "Look at the screen again without doing anything. A fresh screenshot already follows " +
                "every action, so this is only needed to re-check a screen that changes on its own.",
            obj(),
            strict = false,
        ),
        ToolSpec(
            ASK_USER,
            "Ask the user a question and wait for the spoken or typed answer. Use it for the confirmations " +
                "your instructions require, and when the request is ambiguous in a way that matters.",
            obj("question" to described(string, "One short question, read aloud to the user")),
        ),
        ToolSpec(
            ASK_USER_TO_TAP,
            "Ask the user to tap one control themselves, then carry on. Only for a control that ignored JetStream's own " +
                "presses (a tap result said nothing happened after every way was tried) and that cannot be reached another way. " +
                "The user is shown what to tap and where, and the task waits until the screen changes.",
            obj(
                "label" to described(string, "What to tap, as it reads on screen, e.g. the name of an account"),
                "x" to described(number, "X $PX of the control, or -1 if you cannot see it"),
                "y" to described(number, "Y $PX of the control, or -1 if you cannot see it"),
            ),
            strict = false,
        ),
        ToolSpec(
            UPDATE_PLAN,
            "Show the user your checklist for this request, replacing the previous one. Use it when the " +
                "request has more than one goal or needs more than a few steps, and call it again whenever " +
                "an item changes status. Send it in the same turn as your next action.",
            obj(
                "items" to mapOf(
                    "type" to "array",
                    "description" to "The whole checklist in order, 1 to $MAX_PLAN_ITEMS items",
                    "items" to obj(
                        "title" to described(string, "A few words naming the goal, e.g. \"Turn on dark theme\""),
                        "status" to mapOf("type" to "string", "enum" to PLAN_STATUSES),
                    ),
                ),
            ),
        ),
    )

    val names: Set<String> = all.map { it.name }.toSet()

    /**
     * The API accepts this many strict tools in one request. The two simplest tools give theirs up;
     * [ToolInputParser] checks every input either way.
     */
    const val MAX_STRICT_TOOLS = 20
}

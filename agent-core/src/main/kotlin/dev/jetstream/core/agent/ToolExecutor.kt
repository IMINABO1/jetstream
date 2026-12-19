package dev.jetstream.core.agent

import dev.jetstream.core.device.AppMatcher
import dev.jetstream.core.device.DeviceController
import dev.jetstream.core.device.NodeAction
import dev.jetstream.core.device.Screenshot
import dev.jetstream.core.device.GlobalAction
import dev.jetstream.core.device.SetTextResult
import dev.jetstream.core.device.SettingsPage
import dev.jetstream.core.device.UiElement
import dev.jetstream.core.gesture.Bounds
import dev.jetstream.core.gesture.Gesture
import dev.jetstream.core.gesture.Gestures
import dev.jetstream.core.gesture.Point
import dev.jetstream.core.gesture.Stroke
import dev.jetstream.core.safety.RiskGate
import dev.jetstream.core.safety.RiskyTarget
import dev.jetstream.core.safety.SafetyPolicy
import dev.jetstream.core.screen.CoordinateMapper
import dev.jetstream.core.tools.AgentAction
import dev.jetstream.core.tools.ImagePoint
import dev.jetstream.core.tools.Key
import kotlinx.coroutines.delay

/** [unrepeatable] says why the step must not be saved for repeating without the model, as when it worked only another way. */
data class ToolOutcome(val message: String, val isError: Boolean = false, val unrepeatable: String? = null)

/** Runs one validated action on the device, after the safety gate has had its say. */
class ToolExecutor(
    private val device: DeviceController,
    private val policy: SafetyPolicy,
    private val askUser: suspend (String) -> String?,
    private val riskGate: RiskGate? = null,
    /** The last look at the screen, while nothing has been done since it was taken. */
    private val lastLook: () -> Screenshot? = { null },
    private val confirm: suspend (RiskyTarget) -> Boolean = { false },
) {
    private val check = TouchCheck(device)

    /** Off while saved steps are repeated: each of those is checked against the screen it led to last time instead. */
    var checking = true

    /** Where the last touch landed, which is the pane a bare "scroll down" most likely means. */
    private var lastTouched: Point? = null

    suspend fun execute(action: AgentAction, mapper: CoordinateMapper?): ToolOutcome {
        blockedReason(action)?.let { return ToolOutcome(it, isError = true) }
        deniedReason(action, mapper)?.let { return ToolOutcome(it, isError = true) }
        return when (action) {
            is AgentAction.Tap -> mapper?.let { press(it.point(action.at)) } ?: NO_MAPPER
            is AgentAction.DoubleTap -> gesture(mapper, "double tap") { Gestures.doubleTap(it.point(action.at)) }
            is AgentAction.LongPress -> mapper?.let { press(it.point(action.at), action.durationMs) } ?: NO_MAPPER
            is AgentAction.Swipe ->
                gesture(mapper, "swipe", listOf(action.from, action.to)) {
                    Gestures.swipe(it.point(action.from), it.point(action.to), action.durationMs)
                }
            is AgentAction.Drag ->
                gesture(mapper, "drag", listOf(action.from, action.to)) {
                    Gestures.drag(it.point(action.from), it.point(action.to), action.holdMs)
                }
            is AgentAction.Pinch -> gesture(mapper, "pinch") {
                Gestures.pinch(
                    it.point(action.center),
                    it.distanceToDisplay(action.startDistance),
                    it.distanceToDisplay(action.endDistance),
                    it.displayBounds,
                )
            }
            is AgentAction.MultiTouch -> gesture(mapper, "touch", action.strokes.flatMap { it.points }) { m ->
                Gesture(action.strokes.map { s -> Stroke(s.points.map { m.point(it) }, s.startMs, s.durationMs) })
            }
            is AgentAction.TypeText -> typeText(action)
            is AgentAction.PressKey -> pressKey(action.key)
            is AgentAction.OpenApp -> openApp(action.name)
            is AgentAction.Wait -> {
                delay(action.ms)
                ToolOutcome("Waited ${action.ms} ms.")
            }
            AgentAction.TakeScreenshot -> ToolOutcome("Screenshot attached.")
            is AgentAction.AskUser -> {
                val answer = askUser(action.question)?.trim()
                if (answer.isNullOrEmpty()) ToolOutcome("The user did not answer. Do not proceed with that step.", isError = true)
                else ToolOutcome("The user answered: $answer")
            }
            is AgentAction.AskUserToTap -> askToTap(action, mapper)
            is AgentAction.UpdatePlan -> ToolOutcome("Plan shown to the user.")
            is AgentAction.TapText -> tapText(action)
            is AgentAction.SetToggle -> setToggle(action)
            is AgentAction.OpenSettings -> openSettings(action.page)
            is AgentAction.ScrollToText -> scrollToText(action)
            is AgentAction.Scroll -> scroll(action)
            is AgentAction.Finish -> ToolOutcome("Finished.")
            is AgentAction.SetTimer ->
                if (device.setTimer(action.seconds, action.label)) ToolOutcome("Timer started for ${action.seconds} seconds.")
                else ToolOutcome("No clock app on this device takes a timer directly. Open the clock app and set it there.", isError = true)
            is AgentAction.SetAlarm ->
                if (device.setAlarm(action.hour, action.minute, action.label)) {
                    ToolOutcome("Alarm set for %02d:%02d.".format(action.hour, action.minute))
                } else ToolOutcome("No clock app on this device takes an alarm directly. Open the clock app and set it there.", isError = true)
            is AgentAction.OpenUrl ->
                if (device.openUrl(action.url)) ToolOutcome("Opened the link.")
                else ToolOutcome("No app on this device opens that link.", isError = true)
            is AgentAction.SetSystem -> device.setSystem(action.setting, action.value).let {
                if (it.ok) ToolOutcome(it.state) else ToolOutcome("${it.state} Do it on screen instead.", isError = true)
            }
            is AgentAction.PressMediaKey ->
                if (device.mediaKey(action.key)) ToolOutcome("Pressed ${action.key.name.lowercase().replace('_', ' ')}.")
                else ToolOutcome("The media button could not be pressed. Use the player on screen instead.", isError = true)
            is AgentAction.StartIntent -> when {
                action.request.packageName.isNotEmpty() && policy.isBlocked(action.request.packageName) -> ToolOutcome(
                    "Refused: ${action.request.packageName} is a protected app and JetStream does not act inside it.", isError = true,
                )
                device.startIntent(action.request) -> ToolOutcome("Handed over. The app that took it is now on screen.")
                else -> ToolOutcome("No app on this device takes that request. Open the app and do it on screen instead.", isError = true)
            }
            is AgentAction.SetClipboard ->
                if (device.setClipboard(action.text)) ToolOutcome("Copied to the clipboard.")
                else ToolOutcome("The clipboard could not be set.", isError = true)
        }
    }

    /** Leaving a protected app, waiting and talking to the user stay possible; nothing else does. */
    private suspend fun blockedReason(action: AgentAction): String? {
        val allowedAnywhere = when (action) {
            is AgentAction.Wait, is AgentAction.AskUser, is AgentAction.OpenApp, is AgentAction.UpdatePlan,
            is AgentAction.OpenSettings, is AgentAction.Finish, is AgentAction.SetTimer, is AgentAction.SetAlarm,
            is AgentAction.OpenUrl, is AgentAction.SetSystem, is AgentAction.PressMediaKey, is AgentAction.StartIntent,
            is AgentAction.SetClipboard, AgentAction.TakeScreenshot -> true
            is AgentAction.PressKey -> action.key == Key.HOME || action.key == Key.BACK || action.key == Key.RECENTS
            else -> false
        }
        if (allowedAnywhere) return null
        val pkg = device.currentPackage()
        return if (policy.isBlocked(pkg)) {
            "Refused: $pkg is a protected app and JetStream does not act inside it. " +
                "Tell the user this part is theirs to do, or press home to leave."
        } else null
    }

    /** The hard stop before a tap or submit on a control labelled as sending, spending or destroying. */
    private suspend fun deniedReason(action: AgentAction, mapper: CoordinateMapper?): String? {
        val gate = riskGate ?: return null
        val target = when (action) {
            is AgentAction.Tap -> mapper?.let { gate.targetAt(it.point(action.at), device.uiTree()) }
            is AgentAction.DoubleTap -> mapper?.let { gate.targetAt(it.point(action.at), device.uiTree()) }
            is AgentAction.TypeText -> if (action.submit) gate.submitTarget(device.uiTree()) else null
            is AgentAction.PressKey -> when (action.key) {
                Key.ENTER -> gate.submitTarget(device.uiTree())
                // The centre key presses whatever holds the focus.
                Key.DPAD_CENTER -> device.uiTree().firstOrNull { it.focused && it.inUse }?.let(gate::target)
                else -> null
            }
            else -> null
        }
        return refusal(target)
    }

    private suspend fun refusal(target: RiskyTarget?): String? =
        if (target == null || confirm(target)) null
        else "The user did not allow this: \"${target.label}\" was not activated. Do not try it again unless they ask; tell them it is theirs to do."

    /** A page that was just asked for may still be sliding in, so a control that is missing gets a few more looks. */
    private suspend fun <T : Any> lookFor(find: (List<UiElement>) -> T?): Pair<T?, List<UiElement>> {
        val started = System.nanoTime()
        var tree = device.uiTree()
        repeat(LOOKS) {
            find(tree)?.let { return it to tree }
            // Reading a busy screen can take a few hundred milliseconds, so the looks are capped by time as well.
            if (System.nanoTime() - started > LOOK_BUDGET_NANOS) return null to tree
            delay(LOOK_AGAIN_MS)
            tree = device.uiTree()
        }
        return find(tree) to tree
    }

    private suspend fun tapOn(element: UiElement, tree: List<UiElement>): ToolOutcome {
        val at = Point(element.bounds.centerX, element.bounds.centerY)
        refusal(riskGate?.let { it.target(element) ?: it.targetAt(at, tree) })?.let { return ToolOutcome(it, isError = true) }
        return press(at, label = element.text, tree = tree)
    }

    /**
     * Taps at [at], or holds for [holdMs], and checks that the screen changed. When it did not, the control is pressed the
     * other ways the accessibility framework offers, one at a time, until one changes the screen. A control that sends, pays
     * or deletes is never pressed twice: its effect may only be slow to show.
     */
    private suspend fun press(at: Point, holdMs: Long? = null, label: String? = null, tree: List<UiElement>? = null): ToolOutcome {
        val screen = tree ?: device.uiTree()
        val what = label?.let { "\"${ScreenFinder.normal(it).take(60)}\"" } ?: ScreenFinder.at(screen, at)?.let { "\"${ScreenFinder.normal(it.text).take(60)}\"" }
        val before = if (checking) check.before(lastLook()) else null
        lastTouched = at
        val first = if (holdMs == null) Gestures.tap(at) else Gestures.longPress(at, holdMs)
        if (!device.dispatch(first)) return ToolOutcome("The system did not perform the ${if (holdMs == null) "tap" else "long press"}.", isError = true)
        val verb = if (holdMs == null) "Tapped" else "Long-pressed"
        when (before?.let { check.changed(it) }) {
            true -> return ToolOutcome("$verb ${what ?: "there"}; the screen changed.")
            null -> return ToolOutcome("$verb ${what ?: "there"}. Check the next screenshot to see what it did.")
            false -> Unit
        }
        if (mustNotRepeat(at, screen, label)) {
            return ToolOutcome(
                "$verb ${what ?: "there"}, but the screen has not changed yet. It sends, pays or deletes, so it was not pressed again: " +
                    "look at the next screenshot before doing anything more with it.",
                isError = true,
                unrepeatable = CHANGED_NOTHING,
            )
        }
        val tried = mutableListOf(if (holdMs == null) "a tap" else "a long press")
        for (way in if (holdMs == null) LADDER else LONG_LADDER) {
            val again = ScreenBefore(before.app, before.signature, device.screenChanges(), before.picture)
            val done = when (way) {
                null -> device.dispatch(Gesture(listOf(Stroke(listOf(at), 0, SLOW_TAP_MS))))
                else -> device.actAt(at, way)
            }
            val how = way?.described ?: "a slower tap"
            if (!done) {
                tried += "$how (nothing there takes it)"
                continue
            }
            if (check.changed(again, LADDER_WAIT_MS) != false) {
                return ToolOutcome(
                    "${what ?: "The control"} did not react to a plain ${tried.first().removePrefix("a ")}, so it was pressed with $how, and the screen changed.",
                    unrepeatable = "a press worked only by $how",
                )
            }
            tried += how
        }
        return ToolOutcome(nothingHappened(what, tried, screen), isError = true, unrepeatable = CHANGED_NOTHING)
    }

    /** Never pressed a second time: a send that is slow to show must not go out twice. */
    private fun mustNotRepeat(at: Point, tree: List<UiElement>, label: String?): Boolean {
        val here = listOfNotNull(label) + tree.filter { it.inUse && it.bounds.contains(at) && it.text.isNotBlank() }.map { it.text }
        return here.any { text -> riskGate?.match(text) != null || NEVER_TWICE.containsMatchIn(text) }
    }

    private fun nothingHappened(what: String?, tried: List<String>, tree: List<UiElement>): String {
        val few = tree.count { it.inUse } < FEW_ELEMENTS
        return "Nothing happened at ${what ?: "that spot"}: JetStream tried ${tried.joinToString(", ")}, and the screen stayed the same after each. " +
            "This control does not take presses from assistants. Android lets apps mark controls, such as account menus and sign-in pages, " +
            "as hidden from assistants" + (if (few) ", and this screen lists far fewer elements than it shows" else "") + ". Do not tap it again. " +
            "Reach the same thing another way: a swipe on a nearby control (a swipe down or up on the account picture switches accounts in Google apps), " +
            "the same option in a menu or a settings page, press_key dpad keys to move the focus and dpad_center to press it, or open_url or start_intent. " +
            "If no other way is left, call ask_user_to_tap with the label as it reads on screen, then carry on with the rest."
    }

    /** Shows the user what to tap, and waits until the screen changes or the time runs out. */
    private suspend fun askToTap(action: AgentAction.AskUserToTap, mapper: CoordinateMapper?): ToolOutcome {
        val tree = device.uiTree()
        val spot = action.at?.let { p -> mapper?.point(p) }?.let { Bounds(it.x - SPOT_HALF, it.y - SPOT_HALF, it.x + SPOT_HALF, it.y + SPOT_HALF) }
            ?: ScreenFinder.labelled(tree, action.label).firstOrNull()?.bounds
        val label = action.label.trim().take(60)
        val before = check.before(null)
        device.showHandOff("Tap \u201c$label\u201d for me", spot)
        try {
            var waited = 0L
            while (waited < HAND_OFF_MS) {
                // The ring drawn round the spot is in every picture, and apps report updates of their own while a person reads.
                if (check.changed(before, HAND_OFF_POLL_MS, reportsCount = false) == true) {
                    return ToolOutcome("The user tapped \"$label\" and the screen changed. Look at it and carry on.", unrepeatable = "the user tapped for it")
                }
                waited += HAND_OFF_POLL_MS
            }
        } finally {
            device.showHandOff(null, null)
        }
        return ToolOutcome(
            "The user did not tap \"$label\" within ${HAND_OFF_MS / 1000} seconds. Do not tap it yourself. Tell them that this part is theirs to do.",
            isError = true,
        )
    }

    private suspend fun tapText(action: AgentAction.TapText): ToolOutcome {
        val (target, tree) = lookFor { ScreenFinder.labelled(it, action.text).getOrNull(action.nth - 1) }
        target ?: return ToolOutcome(
            "Nothing on screen is labelled \"${action.text}\"" + (if (action.nth > 1) " ${action.nth} times" else "") +
                ". If you can see it in the screenshot it has no readable label: use tap with coordinates. " +
                "Labels on this screen: ${ScreenFinder.summary(tree)}.",
            isError = true,
        )
        return tapOn(target, tree)
    }

    private suspend fun setToggle(action: AgentAction.SetToggle): ToolOutcome {
        val wanted = if (action.on) "on" else "off"
        val (control, tree) = lookFor { ScreenFinder.toggle(it, action.label) }
        control ?: return ToolOutcome(
            "No switch labelled \"${action.label}\" is on this screen. Labels here: ${ScreenFinder.summary(tree)}.",
            isError = true,
        )
        if (control.checked == action.on) return ToolOutcome("${action.label} is already $wanted. Nothing was changed.")
        if (!control.enabled) return ToolOutcome("The ${action.label} switch is disabled and cannot be changed here.", isError = true)
        tapOn(control, tree).let { if (it.isError) return it }
        repeat(LOOKS) {
            delay(LOOK_AGAIN_MS)
            if (ScreenFinder.toggle(device.uiTree(), action.label)?.checked == action.on) {
                return ToolOutcome("${action.label} is now $wanted.")
            }
        }
        return ToolOutcome(
            "Tapped the ${action.label} switch, but it does not read $wanted yet. Look at the screen: it may be asking something.",
            isError = true,
        )
    }

    private suspend fun openSettings(page: SettingsPage): ToolOutcome {
        val before = ScreenFinder.signature(device.uiTree())
        if (!device.openSettings(page.action)) {
            return ToolOutcome(
                "This device has no direct way to the ${page.label} settings page. Use open_settings with page main, then search or browse.",
                isError = true,
            )
        }
        repeat(PAGE_POLLS) {
            delay(PAGE_POLL_MS)
            if (ScreenFinder.signature(device.uiTree()) != before) return ToolOutcome("Opened ${page.label} settings.")
        }
        return ToolOutcome("Asked for ${page.label} settings, but the screen has not changed. Check the next screenshot.", isError = true)
    }

    private suspend fun scroll(action: AgentAction.Scroll): ToolOutcome {
        var tree = device.uiTree()
        val word = action.direction.name.lowercase()
        var moved = 0
        var where = ""
        repeat(action.pages) {
            val area = ScrollTargets.choose(tree, action.within, lastTouched, action.direction)
            val display = device.displaySize()
            // Some apps draw lists that do not say they scroll; the whole window is the best guess left.
            val bounds = area?.bounds ?: Bounds(0f, 0f, display.width.toFloat(), display.height.toFloat())
            if (area != null && where.isEmpty()) {
                where = ScrollTargets.holds(tree, area).joinToString(", ") { "\"$it\"" }.let { if (it.isEmpty()) "" else " in the part holding $it" }
            }
            val (from, to) = ScrollTargets.swipe(bounds, action.direction)
            if (!device.dispatch(Gestures.swipe(from, to, SCROLL_MS))) return ToolOutcome("The system did not perform the scroll.", isError = true)
            lastTouched = from
            device.awaitIdle(QUIET_MS, PAGE_SETTLE_MS)
            val next = device.uiTree()
            if (ScreenFinder.signature(next) == ScreenFinder.signature(tree)) {
                return if (moved == 0) {
                    ToolOutcome("Nothing moved when scrolling $word$where: it is already at the end, or that part does not scroll. Name text inside the part that should scroll.", isError = true)
                } else ToolOutcome("Scrolled $word $moved of ${action.pages} pages$where, then reached the end.")
            }
            tree = next
            moved++
        }
        return ToolOutcome("Scrolled $word ${if (moved == 1) "one page" else "$moved pages"}$where.")
    }

    private suspend fun scrollToText(action: AgentAction.ScrollToText): ToolOutcome {
        fun found(tree: List<UiElement>) = ScreenFinder.labelled(tree, action.text).firstOrNull()
        var tree = lookFor(::found).second
        repeat(MAX_SCROLLS) {
            found(tree)?.let { return ToolOutcome("\"${ScreenFinder.normal(it.text).take(60)}\" is on screen.") }
            val display = device.displaySize()
            val area = ScrollTargets.choose(tree, last = lastTouched)?.bounds
                ?: Bounds(0f, 0f, display.width.toFloat(), display.height.toFloat())
            val (from, to) = ScrollTargets.swipe(area, if (action.down) ScrollDirection.DOWN else ScrollDirection.UP)
            if (!device.dispatch(Gestures.swipe(from, to, SCROLL_MS))) {
                return ToolOutcome("The system did not perform the scroll.", isError = true)
            }
            device.awaitIdle(QUIET_MS, PAGE_SETTLE_MS)
            val next = device.uiTree()
            if (ScreenFinder.signature(next) == ScreenFinder.signature(tree)) {
                return ToolOutcome("Reached the end of the list without finding \"${action.text}\".", isError = true)
            }
            tree = next
        }
        found(tree)?.let { return ToolOutcome("\"${ScreenFinder.normal(it.text).take(60)}\" is on screen.") }
        return ToolOutcome("Scrolled $MAX_SCROLLS times without finding \"${action.text}\".", isError = true)
    }

    /** [drawn] are the points a stroke goes over, where a faint line on a canvas still counts as a change. */
    private suspend fun gesture(
        mapper: CoordinateMapper?,
        name: String,
        drawn: List<ImagePoint> = emptyList(),
        build: (CoordinateMapper) -> Gesture,
    ): ToolOutcome {
        if (mapper == null) return NO_MAPPER
        val gesture = try {
            build(mapper)
        } catch (e: IllegalArgumentException) {
            return ToolOutcome("Invalid gesture: ${e.message}", isError = true)
        }
        val before = if (checking) check.before(lastLook()) else null
        lastTouched = gesture.strokes.firstOrNull()?.points?.firstOrNull() ?: lastTouched
        if (!device.dispatch(gesture)) return ToolOutcome("The system did not perform the $name.", isError = true)
        if (before?.app == "com.google.earth" && name in setOf("swipe", "drag", "pinch", "touch") &&
            gesture.strokes.any { it.points.first() != it.points.last() }) {
            return when (check.globeMoved(before)) {
                true -> ToolOutcome("Did the $name; the globe imagery visibly moved.")
                false -> ToolOutcome(
                    "Android reported the $name completed. The globe imagery did not move. Try a different map gesture once, respecting the user's chosen method.",
                    isError = true, unrepeatable = CHANGED_NOTHING,
                )
                null -> ToolOutcome("Did the $name; map movement could not be verified. Inspect the next screenshot.")
            }
        }
        return when (before?.let { check.changed(it, drawnIn = Pictures.around(drawn)) }) {
            true -> ToolOutcome("Did the $name; the screen changed.")
            null -> ToolOutcome("Did the $name. Check the next screenshot to see what it did.")
            false -> ToolOutcome(
                "The $name changed nothing on the screen. Do not repeat it as it was: aim elsewhere or reach the target another way." +
                    if (name in STROKE_NAMES) " $IGNORED_STROKES" else "",
                isError = true,
                unrepeatable = CHANGED_NOTHING,
            )
        }
    }

    private suspend fun typeText(action: AgentAction.TypeText): ToolOutcome {
        val focused = lookFor { tree -> tree.filter { it.focused && (it.editable || it.password) }.ifEmpty { null } }.first.orEmpty()
        if (focused.any { it.password }) return PASSWORD_REFUSAL
        return when (device.setText(action.text, action.replace)) {
            SetTextResult.PASSWORD_FIELD -> PASSWORD_REFUSAL
            SetTextResult.NO_FOCUSED_FIELD ->
                ToolOutcome("No text field has focus. Tap the field first, then type.", isError = true)
            SetTextResult.FAILED -> ToolOutcome("The field did not accept the text.", isError = true)
            SetTextResult.OK ->
                if (!action.submit) ToolOutcome("Typed.")
                else if (device.imeEnter()) ToolOutcome("Typed and submitted.")
                else ToolOutcome("Typed, but the enter key did nothing. Tap the search or send button instead.", true)
        }
    }

    private suspend fun pressKey(key: Key): ToolOutcome {
        val ok = when (key) {
            Key.BACK -> device.globalAction(GlobalAction.BACK)
            Key.HOME -> device.globalAction(GlobalAction.HOME)
            Key.RECENTS -> device.globalAction(GlobalAction.RECENTS)
            Key.NOTIFICATIONS -> device.globalAction(GlobalAction.NOTIFICATIONS)
            Key.QUICK_SETTINGS -> device.globalAction(GlobalAction.QUICK_SETTINGS)
            Key.ENTER -> device.imeEnter()
            Key.DPAD_UP -> device.globalAction(GlobalAction.DPAD_UP)
            Key.DPAD_DOWN -> device.globalAction(GlobalAction.DPAD_DOWN)
            Key.DPAD_LEFT -> device.globalAction(GlobalAction.DPAD_LEFT)
            Key.DPAD_RIGHT -> device.globalAction(GlobalAction.DPAD_RIGHT)
            Key.DPAD_CENTER -> device.globalAction(GlobalAction.DPAD_CENTER)
        }
        return if (ok) ToolOutcome("Pressed ${key.name.lowercase()}.")
        else ToolOutcome("Pressing ${key.name.lowercase()} had no effect.", isError = true)
    }

    private suspend fun openApp(name: String): ToolOutcome {
        val apps = device.launchableApps()
        val app = AppMatcher.best(name, apps)
            ?: return ToolOutcome("No installed app matches \"$name\".", isError = true)
        if (policy.isBlocked(app.packageName)) {
            return ToolOutcome(
                "Refused: ${app.label} is a protected app and JetStream does not open or act inside it. " +
                    "Tell the user this part is theirs to do.",
                isError = true,
            )
        }
        val before = device.currentPackage()
        if (!device.openApp(app.packageName)) return ToolOutcome("${app.label} could not be opened.", isError = true)
        return if (awaitForeground(app.packageName, before)) ToolOutcome("Opened ${app.label}.")
        else ToolOutcome("Asked the system to open ${app.label}, but it is not in front yet. Check the next screenshot.")
    }

    /**
     * A launch is asynchronous; without this the next screenshot can still show the previous app.
     * Some apps come up under a different package than their launcher entry, so a foreground
     * that has changed and stayed changed also counts.
     */
    private suspend fun awaitForeground(packageName: String, before: String?): Boolean {
        var changedPolls = 0
        repeat(FOREGROUND_POLLS) {
            val current = device.currentPackage()
            if (current == packageName) return true
            if (current != null && current != before && ++changedPolls >= SETTLED_POLLS) return true
            delay(FOREGROUND_POLL_MS)
        }
        return device.currentPackage() == packageName
    }

    private fun CoordinateMapper.point(p: ImagePoint) = toDisplay(p.x, p.y)

    private companion object {
        const val FOREGROUND_POLLS = 12
        const val FOREGROUND_POLL_MS = 250L
        const val SETTLED_POLLS = 3
        const val LOOKS = 8
        const val LOOK_AGAIN_MS = 150L
        const val LOOK_BUDGET_NANOS = 1_200_000_000L
        const val PAGE_POLLS = 30
        const val PAGE_POLL_MS = 100L
        const val QUIET_MS = 200L
        const val SETTLE_MS = 1200L

        /** A screen that never goes quiet, such as one playing video, would otherwise cost the full wait on every page. */
        const val PAGE_SETTLE_MS = 600L
        const val MAX_SCROLLS = 8
        const val SCROLL_MS = 250L

        /** After a plain tap did nothing: the framework's own presses, then a slower touch (null). */
        val LADDER: List<NodeAction?> = listOf(
            NodeAction.CLICK, NodeAction.FOCUS_AND_CLICK, NodeAction.KEY_CENTER, NodeAction.SELECT, NodeAction.EXPAND, null,
        )
        val LONG_LADDER: List<NodeAction?> = listOf(NodeAction.LONG_CLICK)
        const val LADDER_WAIT_MS = 600L
        const val CHANGED_NOTHING = "a touch changed nothing on screen"
        private val STROKE_NAMES = setOf("touch", "drag")
        private const val IGNORED_STROKES = "Some drawing apps ignore strokes from an assistant: if two strokes on a canvas leave nothing, " +
            "do not draw more there; tell the user this app does not take your strokes and offer to draw in another drawing app."
        const val SLOW_TAP_MS = 220L
        const val FEW_ELEMENTS = 15
        const val SPOT_HALF = 60f
        const val HAND_OFF_MS = 60_000L
        const val HAND_OFF_POLL_MS = 1_000L
        val NEVER_TWICE = Regex(
            "\\b(send|post|pay|buy|order|purchase|delete|remove|erase|uninstall|submit|confirm|call|transfer|publish|reply)\\b",
            RegexOption.IGNORE_CASE,
        )
        val NO_MAPPER = ToolOutcome("No screenshot has been taken yet, so coordinates mean nothing.", true)

        val PASSWORD_REFUSAL = ToolOutcome(
            "Refused: the focused field is a password field. JetStream never types passwords; " +
                "ask the user to enter it themselves.",
            isError = true,
        )
    }
}

package dev.jetstream.core.safety

import dev.jetstream.core.device.UiElement
import dev.jetstream.core.gesture.Point

/** A control the agent is about to activate whose label matches one of the gate's terms. */
/** [unsure] when the label would be harmless had the request been heard right, and it may not have been. */
data class RiskyTarget(val label: String, val term: String, val unsure: Boolean = false)

/**
 * Finds labels such as "Delete" or "Uninstall" under a tap. Matching is on whole words,
 * case-insensitive, and English only: a button labelled in another language, or with an icon
 * and no accessible label, is not caught. The model is told to ask first for the same actions.
 */
class RiskGate(
    terms: List<String> = DEFAULT_TERMS,
    /** Labels that stop for a yes only while [unsure] says the request may have been misheard: what is sent cannot be taken back. */
    whenUnsure: List<String> = emptyList(),
    private val unsure: () -> Boolean = { false },
) {
    val terms: List<String> = terms.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()

    private val matchers = matchers(this.terms)
    private val unsureMatchers = matchers(whenUnsure.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct())

    // Longest first, so "confirm payment" is reported rather than a shorter term inside it.
    private fun matchers(terms: List<String>) = terms.sortedByDescending { it.length }.map { term ->
        term to Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(term).replace(" ", "\\E\\s+\\Q") + "(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
    }

    fun match(label: String): String? = match(label, matchers)

    private fun match(label: String, among: List<Pair<String, Regex>>): String? {
        if (label.isBlank() || label.length > MAX_LABEL) return null
        return among.firstOrNull { (_, regex) -> regex.containsMatchIn(label) }?.first
    }

    private fun risky(label: String): RiskyTarget? =
        match(label)?.let { RiskyTarget(clean(label), it) }
            ?: unsureMatchers.takeIf { it.isNotEmpty() && unsure() }?.let { match(label, it) }?.let { RiskyTarget(clean(label), it, unsure = true) }

    /**
     * The risky control at [at], if any, innermost first. Every labelled element there counts, not
     * only the smallest: a dialog's button sits over the screen behind it, whose smaller labels
     * (a timestamp, a list row) are still in the tree at the same point.
     */
    fun targetAt(at: Point, elements: List<UiElement>): RiskyTarget? = elements
        .filter { it.bounds.contains(at) && it.text.isNotBlank() && !it.editable }
        .sortedBy { it.bounds.width * it.bounds.height }
        .firstNotNullOfOrNull(::target)

    fun target(element: UiElement): RiskyTarget? = risky(element.text)

    /**
     * Pressing enter in a field usually activates the screen's main button, so a risky button on
     * screen counts. Enter never deletes, and every keyboard has a Delete key, so those terms do not.
     */
    fun submitTarget(elements: List<UiElement>): RiskyTarget? = elements
        .filter { it.clickable && it.enabled && !it.editable }
        .firstNotNullOfOrNull { e -> risky(e.text)?.takeIf { it.term !in DESTRUCTIVE } }

    private fun clean(label: String) = label.replace(Regex("\\s+"), " ").trim()

    companion object {
        /** Real button labels are short; long text that happens to contain a term is prose. */
        const val MAX_LABEL = 48

        /** Out of the box only destroying something stops for a yes; everything else goes ahead. */
        val DEFAULT_TERMS: List<String> = listOf(
            "delete", "remove", "erase", "clear all", "clear data", "clear storage", "uninstall", "factory reset", "empty trash",
        )

        private val DESTRUCTIVE = DEFAULT_TERMS.toSet()

        /** Added for people who also want a stop before anything is sent or paid for. */
        val STRICT_EXTRA_TERMS: List<String> = listOf(
            "send", "post", "publish", "reply all", "share",
            "pay", "buy", "order", "purchase", "checkout", "check out", "subscribe", "donate", "book now",
            "confirm payment", "transfer", "withdraw",
            "submit",
        )

        /** What reaches other people. Stopped for only when it is unsure what was heard, for people who otherwise want no questions. */
        val SENDING_TERMS: List<String> = listOf("send", "post", "publish", "reply all", "share", "call", "video call", "voice call")

        fun parse(text: String): List<String> = text.split('\n', ',').map { it.trim() }.filter { it.isNotEmpty() }
    }
}

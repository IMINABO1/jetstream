package dev.jetstream.core.attention

import dev.jetstream.core.agent.PlanItem

/** What JetStream is in the middle of when something is heard. */
sealed interface Moment {
    data object Idle : Moment

    data class Working(val request: String, val plan: List<PlanItem> = emptyList(), val doing: String = "") : Moment

    /** A question is waiting. [number] tells one question from the next, so that an answer cannot land on a later one. */
    data class Asking(val question: String, val number: Int = 0) : Moment

    /** A risky press is waiting for Allow or Deny. */
    data class Confirming(val number: Int = 0) : Moment
}

/** One finished request and what JetStream said at the end of it. */
data class Exchange(val request: String, val reply: String, val secondsAgo: Long)

/** [moment] and what came just before it: everything the judge is told besides the words themselves. */
data class Scene(
    val moment: Moment,
    val recent: List<Exchange> = emptyList(),
    val activeSecondsAgo: Long? = null,
    val known: Known? = null,
)

/** What helps to work out a sentence the recognizer got wrong: the apps, the names it could have been, and the recognizer's other readings. */
data class Known(val apps: List<String> = emptyList(), val names: List<String> = emptyList(), val alternatives: List<String> = emptyList())

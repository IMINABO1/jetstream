package dev.jetstream.core.agent

import dev.jetstream.core.tools.ToolCall

sealed interface Part {
    /** [passing] text describes the screen at one moment, and is of no use once a later turn shows the screen again. */
    data class Text(val text: String, val passing: Boolean = false) : Part
    class Image(val jpeg: ByteArray) : Part
}

data class ToolResult(val toolUseId: String, val parts: List<Part>, val isError: Boolean = false)

/** One user message: answers to the previous turn's tool calls first, then free content. */
data class UserTurn(val toolResults: List<ToolResult> = emptyList(), val parts: List<Part> = emptyList()) {
    /** The turn as a conversation may keep it once it is answered: what was said and done, without the screen as it then was. */
    fun settled(): UserTurn = UserTurn(toolResults.map { it.copy(parts = settled(it.parts)) }, settled(parts))

    private fun settled(parts: List<Part>): List<Part> {
        val kept = parts.filter { it is Part.Text && !it.passing }
        return if (kept.size == parts.size) parts else kept + Part.Text(SCREEN_LEFT_OUT)
    }

    companion object {
        const val SCREEN_LEFT_OUT = "(The screen as it was at this point is left out. The latest one is further down.)"
    }
}

enum class StopKind { END_TURN, TOOL_USE, MAX_TOKENS, REFUSAL, OTHER }

/** How long a reply took: [firstByteMs] until the model started answering, [totalMs] until it finished. */
data class ReplyTiming(val firstByteMs: Long = 0, val totalMs: Long = 0)

data class ModelTurn(
    val text: String,
    val toolCalls: List<ToolCall>,
    val stop: StopKind,
    val stopDetail: String? = null,
    val usage: Usage = Usage(),
    val timing: ReplyTiming = ReplyTiming(),
)

/**
 * Where the time of one round trip went, in milliseconds. [observeMs] is the screenshot and
 * element list that fed the request, [actMs] the actions the reply asked for, [settleMs] the
 * wait for the screen to come to rest afterwards.
 */
data class StepTiming(
    val step: Int,
    val observeMs: Long,
    val firstByteMs: Long,
    val replyMs: Long,
    val actMs: Long,
    val settleMs: Long,
    val tools: List<String>,
    val usage: Usage,
) {
    val totalMs: Long get() = observeMs + replyMs + actMs + settleMs
}

enum class ModelErrorKind { AUTH, PERMISSION, RATE_LIMIT, OVERLOADED, NETWORK, BAD_REQUEST, SERVER, TIMEOUT, UNKNOWN }

class ModelException(val kind: ModelErrorKind, val userMessage: String, cause: Throwable? = null) :
    Exception(userMessage, cause)

/**
 * A conversation with the model. Implementations own the history: a turn is committed once the
 * model has answered it. A turn that fails, is cancelled, is refused ([StopKind.REFUSAL]) or is
 * cut off ([StopKind.MAX_TOKENS]) is not committed, so the caller may send its tool results again.
 * What is committed changes only in ways that leave everything before the change as it was, so
 * a provider's prompt cache still holds up to there.
 */
interface ModelSession {
    /** @throws ModelException when the request fails. */
    suspend fun send(turn: UserTurn, onText: (String) -> Unit = {}): ModelTurn

    /** The conversation as it stands, for [rewind]; null from a session that cannot go back. */
    fun mark(): Any? = null

    /** Puts the conversation back to what it was at [mark], as if nothing since had been sent. */
    fun rewind(mark: Any) {}

    /**
     * Replaces everything since [mark] with what the user [asked] and an account of what was [done]. A finished
     * task's screens and tool calls are dead weight in every later request; what it was about is not.
     */
    fun condense(mark: Any, asked: String, done: String) {}
}

/** The session for whichever provider [config] names. */
object ModelSessions {
    fun create(apiKey: String, config: AgentConfig): ModelSession = when (config.provider) {
        Provider.GEMINI -> dev.jetstream.core.gemini.GeminiModelSession.create(apiKey, config)
        Provider.SMARTSTUDY -> dev.jetstream.core.openai.OpenAiModelSession.create(apiKey, config)
        Provider.OPENAI -> dev.jetstream.core.openai.OpenAiModelSession.create(apiKey, config)
        Provider.ANTHROPIC, Provider.OPENROUTER -> dev.jetstream.core.claude.ClaudeModelSession.create(apiKey, config)
    }
}

/** Replays a fixed list of model turns. Used by tests and the on-device self-test. */
class ScriptedModelSession(turns: List<ModelTurn>, private val marks: Boolean = false) : ModelSession {
    private val remaining = ArrayDeque(turns)
    val received = mutableListOf<UserTurn>()

    /** Each [condense] call: what was asked, and the account of what was done. */
    val condensed = mutableListOf<Pair<String, String>>()

    override fun mark(): Any? = received.size.takeIf { marks }

    override fun condense(mark: Any, asked: String, done: String) {
        condensed += asked to done
    }

    override suspend fun send(turn: UserTurn, onText: (String) -> Unit): ModelTurn {
        val reply = remaining.removeFirstOrNull()
            ?: throw ModelException(ModelErrorKind.UNKNOWN, "The script has no more turns.")
        if (reply.stop != StopKind.REFUSAL && reply.stop != StopKind.MAX_TOKENS) received += turn
        if (reply.text.isNotEmpty()) onText(reply.text)
        return reply
    }
}

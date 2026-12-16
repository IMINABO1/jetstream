package dev.jetstream.core.triage

import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicException
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.MessageCreateParams
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.jetstream.core.agent.ModelErrorKind
import dev.jetstream.core.agent.ModelException
import dev.jetstream.core.agent.Provider
import dev.jetstream.core.agent.SpeechKind
import dev.jetstream.core.agent.Triage
import dev.jetstream.core.agent.UtteranceJudge
import dev.jetstream.core.agent.UtteranceRepair
import dev.jetstream.core.agent.Verdict
import dev.jetstream.core.attention.Known
import dev.jetstream.core.attention.Moment
import dev.jetstream.core.attention.Scene
import dev.jetstream.core.claude.ClaudeModelSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Which small model sorts speech. Each sends the utterance and the [Scene] to [host]. */
enum class JudgeChoice(val label: String, val model: String, val provider: Provider) {
    HAIKU("Claude Haiku 5.5", "claude-haiku-5-5", Provider.ANTHROPIC),
    LUNA("GPT-6 Luna", "gpt-6-luna", Provider.OPENAI),

    /** A decision model: it picks a label and says how sure it is, and writes no text, so it cannot answer questions. */
    JEV("Jev 1.13, through OpenRouter", "typesafe/jev-1.13", Provider.OPENROUTER);

    val host: String get() = provider.host
}

object Judges {
    fun create(choice: JudgeChoice, apiKey: String): UtteranceJudge = when (choice) {
        JudgeChoice.HAIKU -> ClaudeJudge(apiKey, choice.model)
        JudgeChoice.LUNA -> OpenAiJudge(apiKey, choice.model)
        JudgeChoice.JEV -> JevJudge(apiKey, choice.model)
    }

    /** Only OpenAI's small model has been measured at repairing; null leaves what was heard as it is. */
    fun repair(choice: JudgeChoice, apiKey: String): UtteranceRepair? = if (choice == JudgeChoice.LUNA) OpenAiRepair(apiKey, choice.model) else null

    internal val JSON = ObjectMapper()
    internal val MEDIA = "application/json".toMediaType()
    internal val http: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
    }

    internal suspend fun post(url: String, apiKey: String, body: Map<String, Any>, http: OkHttpClient = this.http): JsonNode {
        val request = Request.Builder().url(url).header("Authorization", "Bearer $apiKey")
            .post(JSON.writeValueAsBytes(body).toRequestBody(MEDIA)).build()
        return try {
            runInterruptible(Dispatchers.IO) {
                http.newCall(request).execute().use { reply ->
                    if (!reply.isSuccessful) throw ModelException(ModelErrorKind.UNKNOWN, "The triage model answered ${reply.code}.")
                    JSON.readTree(reply.body!!.byteStream())
                }
            }
        } catch (e: IOException) {
            throw ModelException(ModelErrorKind.NETWORK, "The triage model could not be reached.", e)
        }
    }
}

class ClaudeJudge(private val apiKey: String, private val model: String) : UtteranceJudge {
    override suspend fun judge(utterance: String, scene: Scene): Verdict {
        val params = MessageCreateParams.builder()
            .model(model)
            .maxTokens(MAX_TOKENS)
            .systemOfBetaTextBlockParams(listOf(BetaTextBlockParam.builder().text(Triage.prompt(scene.moment)).build()))
            .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW).build())
            .putAdditionalBodyProperty("thinking", JsonValue.from(mapOf("type" to "disabled")))
            .addUserMessageOfContentBlockParams(
                listOf(BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text(Triage.describe(scene, utterance)).build()))
            )
            .build()
        val message = try {
            runInterruptible(Dispatchers.IO) { ClaudeModelSession.sharedClient(apiKey, Provider.ANTHROPIC).beta().messages().create(params) }
        } catch (e: AnthropicException) {
            throw ModelException(ModelErrorKind.UNKNOWN, "The triage model could not be reached.", e)
        }
        return Triage.parse(message.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString(""), scene.moment)
    }

    private companion object {
        const val MAX_TOKENS = 60L
    }
}

class OpenAiJudge(
    private val apiKey: String,
    private val model: String,
    private val url: String = "https://api.openai.com/v1/responses",
    private val http: OkHttpClient = Judges.http,
) : UtteranceJudge {
    override suspend fun judge(utterance: String, scene: Scene): Verdict {
        val reply = Judges.post(
            url, apiKey,
            mapOf(
                "model" to model,
                "instructions" to Triage.prompt(scene.moment),
                "input" to Triage.describe(scene, utterance),
                "reasoning" to mapOf("effort" to "none"),
                "max_output_tokens" to 60,
                "store" to false,
            ),
            http,
        )
        val text = reply.path("output").filter { it.path("type").asText() == "message" }
            .flatMap { it.path("content").toList() }.joinToString("") { it.path("text").asText("") }
        return Triage.parse(text, scene.moment)
    }
}

class OpenAiRepair(
    private val apiKey: String,
    private val model: String,
    private val url: String = "https://api.openai.com/v1/responses",
    private val http: OkHttpClient = Judges.http,
) : UtteranceRepair {
    override suspend fun repair(utterance: String, known: Known): String? {
        val reply = Judges.post(
            url, apiKey,
            mapOf(
                "model" to model,
                "instructions" to Triage.REPAIR_PROMPT,
                "input" to Triage.describe(known, utterance),
                "reasoning" to mapOf("effort" to "none"),
                "max_output_tokens" to 120,
                "store" to false,
            ),
            http,
        )
        return reply.path("output").filter { it.path("type").asText() == "message" }
            .flatMap { it.path("content").toList() }.joinToString("") { it.path("text").asText("") }.takeIf { it.isNotBlank() }
    }
}

class JevJudge(
    private val apiKey: String,
    private val model: String,
    private val url: String = "https://openrouter.ai/api/v1/decisions",
    private val http: OkHttpClient = Judges.http,
) : UtteranceJudge {
    override suspend fun judge(utterance: String, scene: Scene): Verdict {
        val prompt = Triage.prompt(scene.moment)
        val criteria = Triage.LABEL.findAll(prompt).associate { it.groupValues[1] to it.groupValues[2] }
        val reply = Judges.post(
            url, apiKey,
            mapOf(
                "model" to model,
                "state" to Triage.describe(scene, utterance),
                "questions" to mapOf("kind" to mapOf("type" to "choice", "instructions" to prompt.substringBefore("\n\n"), "criteria" to criteria)),
            ),
            http,
        )
        val answer = reply.path("answers").path("kind")
        val kind = Triage.kinds(scene.moment).firstOrNull { it.name == answer.path("choice").asText() } ?: SpeechKind.UNSURE
        val sure = answer.path("probabilities").path(kind.name).asDouble(0.0)
        // Acting on side talk is always costly, so that needs a confident answer. Dropping a sentence is costly only during a task.
        val needsToBeSure = kind in ACTING || (kind == SpeechKind.IGNORE && scene.moment is Moment.Working)
        return when {
            needsToBeSure && sure < FLOOR -> Verdict(SpeechKind.UNSURE, source = "judge")
            // It writes no text, so a question goes to the model doing the task.
            kind == SpeechKind.QUESTION -> Verdict(SpeechKind.NEW_GOAL, source = "judge")
            else -> Verdict(kind, source = "judge")
        }
    }

    companion object {
        const val FLOOR = 0.9
        private val ACTING = setOf(SpeechKind.CORRECTION, SpeechKind.STOP, SpeechKind.REQUEST, SpeechKind.ANSWER)
    }
}

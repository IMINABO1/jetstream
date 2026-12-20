package dev.jetstream.core.openai

import dev.jetstream.core.cancellableHttp
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.jetstream.core.agent.AgentConfig
import dev.jetstream.core.agent.Effort
import dev.jetstream.core.agent.ModelErrorKind
import dev.jetstream.core.agent.ModelException
import dev.jetstream.core.agent.ModelSession
import dev.jetstream.core.agent.ModelTurn
import dev.jetstream.core.agent.Provider
import dev.jetstream.core.agent.Part
import dev.jetstream.core.agent.ReplyTiming
import dev.jetstream.core.agent.StopKind
import dev.jetstream.core.agent.SystemPrompt
import dev.jetstream.core.agent.Usage
import dev.jetstream.core.agent.UserTurn
import dev.jetstream.core.tools.ToolCall
import dev.jetstream.core.tools.ToolCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * A conversation with an OpenAI model over the Responses API, streamed. Nothing is stored on
 * OpenAI's side: the whole conversation is sent each time, and what the model returned (its
 * tool calls, and its reasoning in the encrypted form the API hands back) is echoed unchanged.
 */
class OpenAiModelSession(
    private val http: OkHttpClient,
    private val apiKey: String,
    private val config: AgentConfig,
    private val url: String = if (config.provider == Provider.AZURE) config.azureEndpoint else URL,
) : ModelSession {

    private var history: List<Any> = emptyList()

    override fun mark(): Any = history

    @Suppress("UNCHECKED_CAST")
    override fun rewind(mark: Any) {
        history = mark as List<Any>
    }

    @Suppress("UNCHECKED_CAST")
    override fun condense(mark: Any, asked: String, done: String) {
        history = (mark as List<Any>) + mapOf("role" to "user", "content" to asked) + mapOf("role" to "assistant", "content" to done)
    }

    override suspend fun send(turn: UserTurn, onText: (String) -> Unit): ModelTurn {
        if (config.provider == Provider.AZURE) {
            if (config.model.isBlank()) {
                throw ModelException(ModelErrorKind.BAD_REQUEST, "Enter your Azure deployment name in Settings.")
            }
            val endpoint = url.toHttpUrlOrNull()
            if (endpoint == null || (!endpoint.isHttps && endpoint.host != "127.0.0.1" && endpoint.host != "localhost")) {
                throw ModelException(ModelErrorKind.BAD_REQUEST, "Set a valid HTTPS Azure Responses endpoint in Settings.")
            }
        }
        val input = history + items(turn)
        val request = Request.Builder().url(url)
            .header(if (config.provider == Provider.AZURE) "api-key" else "Authorization", if (config.provider == Provider.AZURE) apiKey else "Bearer $apiKey")
            .post(JSON.writeValueAsBytes(body(input)).toRequestBody(MEDIA))
            .build()
        val started = System.nanoTime()
        var firstByteAt = 0L
        val response = try {
            cancellableHttp(http, request) { reply ->
                if (!reply.isSuccessful) throw failure(reply.code, reply.body?.string().orEmpty(), config.provider.label)
                read(reply.body!!.source(), onText) { if (firstByteAt == 0L) firstByteAt = System.nanoTime() }
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw ModelException(ModelErrorKind.NETWORK, "Could not reach ${config.provider.label}. Check the connection and try again.", e)
        }
        val timing = ReplyTiming(
            firstByteMs = if (firstByteAt == 0L) 0 else (firstByteAt - started) / 1_000_000,
            totalMs = (System.nanoTime() - started) / 1_000_000,
        )
        val output = response.path("output").toList()
        val calls = output.filter { it.path("type").asText() == "function_call" }.map(::toolCall)
        val text = output.filter { it.path("type").asText() == "message" }
            .flatMap { it.path("content").toList() }
            .filter { it.path("type").asText() == "output_text" }
            .joinToString("") { it.path("text").asText() }.trim()
        val refused = output.any { item -> item.path("content").any { it.path("type").asText() == "refusal" } }
        val stop = when {
            refused -> StopKind.REFUSAL
            response.path("status").asText() == "incomplete" -> StopKind.MAX_TOKENS
            calls.isNotEmpty() -> StopKind.TOOL_USE
            else -> StopKind.END_TURN
        }
        if (stop == StopKind.REFUSAL || stop == StopKind.MAX_TOKENS) {
            return ModelTurn(text, emptyList(), stop, usage = usage(response), timing = timing)
        }
        // Kept without the screen it showed: the next turn brings a newer one, and every later request would carry this one again.
        history = history + items(turn.settled()) + output.map { JSON.convertValue(it, Map::class.java) }
        return ModelTurn(text, calls, stop, usage = usage(response), timing = timing)
    }

    /** Reads the event stream to its end and returns the finished response object. */
    private fun read(source: okio.BufferedSource, onText: (String) -> Unit, onFirstByte: () -> Unit): JsonNode {
        while (true) {
            val line = source.readUtf8Line() ?: break
            if (!line.startsWith("data:")) continue
            onFirstByte()
            val event = JSON.readTree(line.substring(5).trim())
            when (event.path("type").asText()) {
                "response.output_text.delta" -> onText(event.path("delta").asText())
                "response.completed", "response.incomplete" -> return event.path("response")
                "response.failed" -> throw ModelException(
                    ModelErrorKind.SERVER,
                    "${config.provider.label} could not finish the reply: ${event.path("response").path("error").path("message").asText("no reason given")}",
                )
                "error" -> throw ModelException(ModelErrorKind.SERVER, "${config.provider.label} reported an error: ${event.path("message").asText()}")
            }
        }
        throw ModelException(ModelErrorKind.NETWORK, "The connection dropped before the model finished. Try again.")
    }

    private fun body(input: List<Any>): Map<String, Any> = mapOf(
        "model" to config.model,
        "instructions" to SystemPrompt.text(config.strictApprovals, config.spokenReplies, config.askBeforeDeleting),
        "input" to input,
        "tools" to TOOLS,
        // Some Azure deployments require reasoning; use low instead of disabling it.
        "reasoning" to mapOf("effort" to if (config.quickThinking) {
            if (config.provider == Provider.AZURE) "low" else "none"
        } else effort(config.effort)),
        "max_output_tokens" to MAX_OUTPUT_TOKENS,
        "stream" to true,
        "store" to false,
        "include" to listOf("reasoning.encrypted_content"),
        // Sends every request with this prompt to the same cache, so the warm-up and the task share it.
        "prompt_cache_key" to CACHE_KEY,
    ).let { if (config.provider == Provider.AZURE) it - "prompt_cache_key" else it } +
        if (config.priorityTier && config.provider == Provider.OPENAI) mapOf("service_tier" to "priority") else emptyMap()

    /** Tool results first, in the order the calls were made, then the new message. */
    private fun items(turn: UserTurn): List<Any> {
        val results = turn.toolResults.map { result ->
            mapOf(
                "type" to "function_call_output",
                "call_id" to result.toolUseId,
                "output" to result.parts.filterIsInstance<Part.Text>().joinToString("\n") { it.text }
                    .let { if (result.isError && !it.startsWith("error", ignoreCase = true)) "error: $it" else it }
                    .ifEmpty { "Done." },
            )
        }
        val content = (turn.toolResults.flatMap { r -> r.parts.filterIsInstance<Part.Image>() } + turn.parts).map(::content)
        return if (content.isEmpty()) results else results + mapOf("role" to "user", "content" to content)
    }

    private fun content(part: Part): Map<String, Any> = when (part) {
        is Part.Text -> mapOf("type" to "input_text", "text" to part.text)
        // Coordinates are read off the picture, so it is sent at the size it was taken.
        is Part.Image -> mapOf(
            "type" to "input_image",
            "image_url" to "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(part.jpeg),
            "detail" to if (config.provider == Provider.AZURE) "high" else "original",
        )
    }

    private fun toolCall(item: JsonNode): ToolCall {
        val input = try {
            JSON.readValue(item.path("arguments").asText("{}"), Map::class.java)
        } catch (e: IOException) {
            emptyMap<Any?, Any?>()
        }
        return ToolCall(item.path("call_id").asText(), item.path("name").asText(), input.entries.associate { it.key.toString() to it.value })
    }

    /** OpenAI counts cached tokens inside the input total; JetStream keeps them apart. */
    private fun usage(response: JsonNode): Usage {
        val usage = response.path("usage")
        val cached = usage.path("input_tokens_details").path("cached_tokens").asLong(0)
        val written = usage.path("input_tokens_details").path("cache_write_tokens").asLong(0)
        return Usage(
            inputTokens = (usage.path("input_tokens").asLong(0) - cached - written).coerceAtLeast(0),
            cacheReadTokens = cached,
            cacheWriteTokens = written,
            outputTokens = usage.path("output_tokens").asLong(0),
        )
    }

    companion object {
        const val URL = "https://api.openai.com/v1/responses"
        const val MAX_OUTPUT_TOKENS = 16_000

        private val JSON = ObjectMapper()
        private val MEDIA = "application/json".toMediaType()

        /**
         * Not strict: OpenAI's strict mode wants every property listed as required, and these
         * tools have optional ones. Inputs are validated on the device either way.
         */
        private val TOOLS: List<Map<String, Any>> = ToolCatalog.all.map {
            mapOf("type" to "function", "name" to it.name, "description" to it.description, "parameters" to it.inputSchema, "strict" to false)
        }

        private val shared: OkHttpClient by lazy {
            OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()
        }

        private val azureShared: OkHttpClient by lazy { shared.newBuilder().followRedirects(false).build() }

        fun create(apiKey: String, config: AgentConfig): OpenAiModelSession =
            OpenAiModelSession(if (config.provider == Provider.AZURE) azureShared else shared, apiKey, config)

        const val CACHE_KEY = "jetstream-agent"

        @Volatile
        private var warm: Pair<String, Long>? = null

        /** OpenAI keeps a cached prompt for five to ten minutes after its last use. */
        private const val WARM_FOR_NANOS = 240_000_000_000L

        /**
         * Sends the tools and instructions ahead of the first request, with a reply of a few tokens.
         * That opens the connection the task will reuse and puts the fixed part of the prompt in the
         * cache. Skipped while both are still warm from recent use.
         */
        suspend fun warm(apiKey: String, config: AgentConfig, http: OkHttpClient = shared, url: String = URL) {
            val key = "${config.model}/${config.strictApprovals}/${config.askBeforeDeleting}/${config.spokenReplies}/${config.priorityTier}"
            warm?.let { (warmed, at) -> if (warmed == key && System.nanoTime() - at < WARM_FOR_NANOS) return }
            warm = key to System.nanoTime()
            val session = OpenAiModelSession(http, apiKey, config, url)
            val body = session.body(listOf(mapOf("role" to "user", "content" to "."))) +
                mapOf("stream" to false, "max_output_tokens" to WARM_OUTPUT_TOKENS, "reasoning" to mapOf("effort" to "none"))
            val request = Request.Builder().url(url).header("Authorization", "Bearer $apiKey")
                .post(JSON.writeValueAsString(body).toRequestBody(MEDIA)).build()
            try {
                runInterruptible(Dispatchers.IO) { http.newCall(request).execute().use { if (!it.isSuccessful) warm = null } }
            } catch (e: IOException) {
                // The request that follows will report whatever is wrong.
                warm = null
            }
        }

        /** The smallest reply the API accepts. */
        private const val WARM_OUTPUT_TOKENS = 16

        private fun effort(effort: Effort) = effort.name.lowercase()

        internal fun failure(status: Int, body: String, provider: String = "OpenAI"): ModelException {
            val error = try {
                JSON.readTree(body).path("error")
            } catch (e: IOException) {
                null
            }
            val code = error?.path("code")?.asText().orEmpty()
            val detail = error?.path("message")?.asText().orEmpty()
            val parameter = error?.path("param")?.takeUnless { it.isNull }?.asText().orEmpty()
            val context = listOf("HTTP $status", code, parameter).filter { it.isNotBlank() }.joinToString(", ")
            return when {
                status == 401 -> ModelException(ModelErrorKind.AUTH, "$provider rejected the API key. Check it in JetStream's settings.")
                status == 403 -> ModelException(ModelErrorKind.PERMISSION, "This API key is not allowed to use the selected model.")
                status == 404 -> ModelException(ModelErrorKind.BAD_REQUEST, "The selected model was not found. Pick another in settings.")
                status == 429 && ("exhausted" in code || "limit_exceeded" in code || "quota" in code) ->
                    ModelException(ModelErrorKind.PERMISSION, "The $provider account is out of credit or over its spending limit.")
                status == 429 -> ModelException(ModelErrorKind.RATE_LIMIT, "Rate limit reached. Wait a moment and try again.")
                status == 503 -> ModelException(ModelErrorKind.OVERLOADED, "$provider is overloaded right now. Try again shortly.")
                status >= 500 -> ModelException(ModelErrorKind.SERVER, "$provider had a server error. Try again shortly.")
                else -> ModelException(ModelErrorKind.BAD_REQUEST, "$provider did not accept the request ($context): $detail")
            }
        }
    }
}

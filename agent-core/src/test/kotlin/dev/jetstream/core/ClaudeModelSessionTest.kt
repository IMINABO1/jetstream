package dev.jetstream.core

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import dev.jetstream.core.agent.AgentConfig
import dev.jetstream.core.agent.Effort
import dev.jetstream.core.agent.ModelErrorKind
import dev.jetstream.core.agent.ModelException
import dev.jetstream.core.agent.Part
import dev.jetstream.core.agent.Provider
import dev.jetstream.core.agent.StopKind
import dev.jetstream.core.agent.ToolResult
import dev.jetstream.core.agent.Usage
import dev.jetstream.core.agent.UserTurn
import dev.jetstream.core.claude.ClaudeModelSession
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Drives the real SDK client against a local HTTP server that speaks the streaming wire format. */
class ClaudeModelSessionTest {
    private val json = ObjectMapper()
    private val requests = mutableListOf<JsonNode>()
    private val betaHeaders = mutableListOf<String>()
    private val headers = mutableListOf<Map<String, String>>()
    private val responses = ArrayDeque<Pair<Int, String>>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/v1/messages") { exchange ->
            requests.add(json.readTree(exchange.requestBody.readBytes()))
            betaHeaders.add(exchange.requestHeaders["anthropic-beta"].orEmpty().joinToString(","))
            headers.add(exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") })
            val (status, body) = responses.removeFirst()
            exchange.responseHeaders.add("content-type", if (status == 200) "text/event-stream" else "application/json")
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    @AfterTest
    fun stop() = server.stop(0)

    private fun session(config: AgentConfig = AgentConfig()) = ClaudeModelSession(
        AnthropicOkHttpClient.builder()
            .apiKey("test-key")
            .baseUrl("http://127.0.0.1:${server.address.port}")
            .maxRetries(0)
            .build(),
        config,
    )

    private fun openRouterSession(config: AgentConfig) = ClaudeModelSession(
        ClaudeModelSession.openRouter(AnthropicOkHttpClient.builder(), "or-test-key")
            .baseUrl("http://127.0.0.1:${server.address.port}")
            .maxRetries(0)
            .build(),
        config,
    )

    private fun sse(stopReason: String, vararg blocks: String, stopDetails: String = "null", cost: String = ""): String {
        val events = mutableListOf(
            """{"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","model":"claude-fable-5-2","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":1}}}"""
        )
        blocks.forEachIndexed { i, block ->
            events += block.replace("\$i", i.toString()).lines()
        }
        events += """{"type":"message_delta","delta":{"stop_reason":"$stopReason","stop_sequence":null,"stop_details":$stopDetails},"usage":{"output_tokens":20$cost}}"""
        events += """{"type":"message_stop"}"""
        return events.joinToString("") { "event: ${json.readTree(it)["type"].asText()}\ndata: $it\n\n" }
    }

    private val thinking = listOf(
        """{"type":"content_block_start","index":${'$'}i,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
        """{"type":"content_block_delta","index":${'$'}i,"delta":{"type":"signature_delta","signature":"sig-abc"}}""",
        """{"type":"content_block_stop","index":${'$'}i}""",
    ).joinToString("\n")

    private fun textBlock(vararg pieces: String) = (
        listOf("""{"type":"content_block_start","index":${'$'}i,"content_block":{"type":"text","text":""}}""") +
            pieces.map { """{"type":"content_block_delta","index":${'$'}i,"delta":{"type":"text_delta","text":"$it"}}""" } +
            """{"type":"content_block_stop","index":${'$'}i}"""
        ).joinToString("\n")

    private fun toolBlock(id: String, name: String, vararg jsonPieces: String) = (
        listOf("""{"type":"content_block_start","index":${'$'}i,"content_block":{"type":"tool_use","id":"$id","name":"$name","input":{}}}""") +
            jsonPieces.map {
                """{"type":"content_block_delta","index":${'$'}i,"delta":{"type":"input_json_delta","partial_json":${json.writeValueAsString(it)}}}"""
            } +
            """{"type":"content_block_stop","index":${'$'}i}"""
        ).joinToString("\n")

    @Test
    fun `the fixed part of the prompt has its own cache breakpoint, and thinking is turned down where the model allows`() = runBlocking {
        repeat(4) { responses += 200 to sse("end_turn", textBlock("Hi")) }
        val turn = UserTurn(parts = listOf(Part.Text("hello")))
        session(AgentConfig(model = "claude-haiku-5-5")).send(turn)
        session(AgentConfig(model = "claude-sonnet-5-5")).send(turn)
        session(AgentConfig(model = "claude-fable-5-2")).send(turn)
        session(AgentConfig(model = "claude-haiku-5-5", quickThinking = false)).send(turn)

        assertEquals("ephemeral", requests[0]["system"][0]["cache_control"]["type"].asText())
        assertEquals("disabled", requests[0]["thinking"]["type"].asText())
        assertEquals("between_tools", requests[1]["thinking"]["type"].asText())
        assertEquals(1, requests[1]["thinking"].size(), "between_tools takes no other field")
        assertFalse(requests[2].has("thinking"), "this model always thinks")
        assertFalse(requests[3].has("thinking"))
    }

    @Test
    fun `request carries the model, strict tools, caching, effort and the refusal fallback`() = runBlocking {
        responses += 200 to sse("end_turn", textBlock("Hi"))
        session(AgentConfig(effort = Effort.LOW)).send(UserTurn(parts = listOf(Part.Text("hello"), Part.Image(byteArrayOf(1, 2)))))

        val body = requests.single()
        assertEquals("claude-fable-5-2", body["model"].asText())
        assertTrue(body["stream"].asBoolean())
        assertEquals("low", body["output_config"]["effort"].asText())
        assertEquals("ephemeral", body["cache_control"]["type"].asText())
        assertEquals("default", body["fallbacks"].asText())
        assertTrue("server-side-fallback-2026-07-01" in betaHeaders.single())
        assertFalse(body.has("thinking"))
        assertFalse(body.has("speed"))
        assertFalse(body.has("tool_choice"))
        assertFalse(body.has("temperature"))
        assertTrue("untrusted" in body["system"][0]["text"].asText())

        val tools = body["tools"]
        assertEquals(29, tools.size())
        tools.forEach { tool ->
            assertEquals(tool["name"].asText() !in setOf("wait", "screenshot", "set_system", "media_key", "start_intent", "set_clipboard", "scroll", "ask_user_to_tap", "draw_logo_part"), tool["strict"].asBoolean(), tool["name"].asText())
            assertEquals("object", tool["input_schema"]["type"].asText())
            assertFalse(tool["input_schema"]["additionalProperties"].asBoolean(true))
            assertEquals(tool["input_schema"]["properties"].size(), tool["input_schema"]["required"].size())
        }

        val content = body["messages"][0]["content"]
        assertEquals("user", body["messages"][0]["role"].asText())
        assertEquals("hello", content[0]["text"].asText())
        assertEquals("image/jpeg", content[1]["source"]["media_type"].asText())
        assertEquals("AQI=", content[1]["source"]["data"].asText())
    }

    @Test
    fun `OpenRouter gets a bearer key, its own model name and none of the Anthropic-only features`() = runBlocking {
        responses += 200 to sse("end_turn", textBlock("Hi"), cost = ""","cost":0.0125""")
        val config = AgentConfig(model = Provider.OPENROUTER.defaultModel, provider = Provider.OPENROUTER, fastMode = true)
        val reply = openRouterSession(config).send(UserTurn(parts = listOf(Part.Text("hello"))))

        val body = requests.single()
        assertEquals("anthropic/claude-fable-5.2", body["model"].asText())
        assertEquals(4096, body["max_tokens"].asInt())
        assertEquals("Bearer or-test-key", headers.single()["authorization"])
        assertFalse("x-api-key" in headers.single())
        assertEquals("JetStream", headers.single()["x-openrouter-title"])
        assertFalse(body.has("fallbacks"))
        assertFalse(body.has("speed"))
        assertEquals("", betaHeaders.single())
        assertEquals("low", body["output_config"]["effort"].asText())
        assertEquals("ephemeral", body["cache_control"]["type"].asText())
        assertEquals(29, body["tools"].size())
        assertEquals(0.0125, reply.usage.costUsd)
    }

    @Test
    fun `Anthropic reports no cost, and costs add up across replies`() = runBlocking {
        responses += 200 to sse("end_turn", textBlock("Hi"))
        assertEquals(null, session().send(UserTurn(parts = listOf(Part.Text("x")))).usage.costUsd)
        assertEquals(null, (Usage() + Usage()).costUsd)
        assertEquals(0.03, (Usage(costUsd = 0.01) + Usage() + Usage(costUsd = 0.02)).costUsd!!, 1e-9)
    }

    @Test
    fun `an OpenRouter account without credit is named in the message`() = runBlocking {
        responses += 402 to """{"type":"error","error":{"type":"billing_error","message":"Insufficient credits"}}"""
        val config = AgentConfig(model = Provider.OPENROUTER.defaultModel, provider = Provider.OPENROUTER)
        val e = assertFailsWith<ModelException> { openRouterSession(config).send(UserTurn(parts = listOf(Part.Text("x")))) }
        assertEquals(ModelErrorKind.PERMISSION, e.kind)
        assertTrue("OpenRouter" in e.userMessage, e.userMessage)
        assertFalse("or-test-key" in e.userMessage)
    }

    @Test
    fun `fast mode and fallbacks follow the selected model`() = runBlocking {
        responses += 200 to sse("end_turn", textBlock("a"))
        responses += 200 to sse("end_turn", textBlock("b"))
        session(AgentConfig(fastMode = true)).send(UserTurn(parts = listOf(Part.Text("x"))))
        session(AgentConfig(model = "claude-haiku-5-5", fastMode = true)).send(UserTurn(parts = listOf(Part.Text("x"))))
        assertEquals("fast", requests[0]["speed"].asText())
        assertFalse(requests[1].has("speed"))
        assertFalse(requests[1].has("fallbacks"))
        assertEquals("", betaHeaders[1])
    }

    @Test
    fun `streams text, parses tool calls, and replays the assistant turn unchanged`() = runBlocking {
        responses += 200 to sse(
            "tool_use",
            thinking,
            textBlock("Opening ", "Settings."),
            toolBlock("toolu_1", "open_app", "{\"na", "me\": \"Settings\"}"),
            toolBlock("toolu_2", "tap", "{\"x\": 12, \"y\": 34.5}"),
        )
        responses += 200 to sse("end_turn", textBlock("Done."))
        val session = session()
        val streamed = mutableListOf<String>()
        val first = session.send(UserTurn(parts = listOf(Part.Text("open settings")))) { streamed += it }

        assertEquals(StopKind.TOOL_USE, first.stop)
        assertEquals(listOf("Opening ", "Settings."), streamed)
        assertEquals("Opening Settings.", first.text)
        assertEquals(listOf("open_app", "tap"), first.toolCalls.map { it.name })
        assertEquals(mapOf<String, Any?>("name" to "Settings"), first.toolCalls[0].input)
        assertEquals(12, (first.toolCalls[1].input["x"] as Number).toInt())
        assertEquals(34.5, (first.toolCalls[1].input["y"] as Number).toDouble())

        val second = session.send(
            UserTurn(
                toolResults = listOf(
                    ToolResult("toolu_1", listOf(Part.Text("Opened Settings."))),
                    ToolResult("toolu_2", listOf(Part.Text("Refused."), Part.Image(byteArrayOf(9))), isError = true),
                ),
                parts = listOf(Part.Text("The user says: hurry")),
            )
        )
        assertEquals("Done.", second.text)

        val messages = requests[1]["messages"]
        assertEquals(listOf("user", "assistant", "user"), messages.map { it["role"].asText() })
        assertEquals(requests[0]["messages"][0], messages[0], "earlier history must be byte-for-byte unchanged")
        val assistant = messages[1]["content"]
        assertEquals(listOf("thinking", "text", "tool_use", "tool_use"), assistant.map { it["type"].asText() })
        assertEquals("sig-abc", assistant[0]["signature"].asText())
        assertEquals("Settings", assistant[2]["input"]["name"].asText())
        val results = messages[2]["content"]
        assertEquals(listOf("tool_result", "tool_result", "image", "text"), results.map { it["type"].asText() })
        assertEquals("toolu_2", results[1]["tool_use_id"].asText())
        assertTrue(results[1]["is_error"].asBoolean())
        assertEquals(listOf("text"), results[1]["content"].map { it["type"].asText() }, "the API rejects an image inside a failed result")
    }

    @Test
    fun `a refusal or a truncated reply is reported and not committed to history`() = runBlocking {
        responses += 200 to sse("refusal", stopDetails = """{"type":"refusal","category":"cyber","explanation":"no"}""")
        responses += 200 to sse("max_tokens", toolBlock("toolu_9", "tap", "{\"x\": 1"))
        responses += 200 to sse("end_turn", textBlock("ok"))
        val session = session()
        val refused = session.send(UserTurn(parts = listOf(Part.Text("one"))))
        assertEquals(StopKind.REFUSAL, refused.stop)
        assertEquals("category: cyber", refused.stopDetail)
        val cut = session.send(UserTurn(parts = listOf(Part.Text("two"))))
        assertEquals(StopKind.MAX_TOKENS, cut.stop)
        assertTrue(cut.toolCalls.isEmpty())
        session.send(UserTurn(parts = listOf(Part.Text("three"))))
        assertEquals(1, requests[2]["messages"].size())
        assertEquals("three", requests[2]["messages"][0]["content"][0]["text"].asText())
    }

    @Test
    fun `http errors map to typed, user-facing failures and leave history untouched`() = runBlocking {
        fun error(type: String) = """{"type":"error","error":{"type":"$type","message":"nope"}}"""
        val cases = listOf(
            401 to "authentication_error" to ModelErrorKind.AUTH,
            403 to "permission_error" to ModelErrorKind.PERMISSION,
            404 to "not_found_error" to ModelErrorKind.BAD_REQUEST,
            429 to "rate_limit_error" to ModelErrorKind.RATE_LIMIT,
            400 to "invalid_request_error" to ModelErrorKind.BAD_REQUEST,
            529 to "overloaded_error" to ModelErrorKind.OVERLOADED,
            500 to "api_error" to ModelErrorKind.SERVER,
        )
        val session = session()
        for ((response, kind) in cases) {
            responses += response.first to error(response.second)
            val e = assertFailsWith<ModelException> { session.send(UserTurn(parts = listOf(Part.Text("x")))) }
            assertEquals(kind, e.kind, "status ${response.first}")
            assertFalse("test-key" in e.userMessage)
        }
        responses += 200 to sse("end_turn", textBlock("ok"))
        session.send(UserTurn(parts = listOf(Part.Text("y"))))
        assertEquals(1, requests.last()["messages"].size())
    }

    @Test
    fun `an unreachable server is a network error`() = runBlocking {
        server.stop(0)
        val e = assertFailsWith<ModelException> { session().send(UserTurn(parts = listOf(Part.Text("x")))) }
        assertEquals(ModelErrorKind.NETWORK, e.kind)
    }
}

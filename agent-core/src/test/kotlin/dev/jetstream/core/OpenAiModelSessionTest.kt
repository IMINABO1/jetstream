package dev.jetstream.core

import com.fasterxml.jackson.databind.ObjectMapper
import dev.jetstream.core.agent.AgentConfig
import dev.jetstream.core.agent.ModelErrorKind
import dev.jetstream.core.agent.ModelException
import dev.jetstream.core.agent.Part
import dev.jetstream.core.agent.Provider
import dev.jetstream.core.agent.StopKind
import dev.jetstream.core.agent.ToolResult
import dev.jetstream.core.agent.UserTurn
import dev.jetstream.core.openai.OpenAiModelSession
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import dev.jetstream.core.tools.ToolCatalog
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OpenAiModelSessionTest {
    private val server = MockWebServer()
    private val json = ObjectMapper()
    private val config = AgentConfig(model = "gpt-6.1-terra", provider = Provider.OPENAI)
    private fun session(config: AgentConfig = this.config) =
        OpenAiModelSession(OkHttpClient(), "test-key", config, server.url("/v1/responses").toString())

    @AfterTest
    fun shutDown() = server.shutdown()

    private fun stream(vararg events: String) =
        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(events.joinToString("") { "data: $it\n\n" })

    private val toolReply = """{"type":"response.completed","response":{"status":"completed","output":[
        {"type":"reasoning","id":"rs_1","encrypted_content":"abc"},
        {"type":"function_call","id":"fc_1","call_id":"call_1","name":"open_settings","arguments":"{\"page\":\"display\"}"}],
        "usage":{"input_tokens":1000,"input_tokens_details":{"cached_tokens":800},"output_tokens":20}}}""".replace("\n", "")

    private val textReply = """{"type":"response.completed","response":{"status":"completed","output":[
        {"type":"message","role":"assistant","content":[{"type":"output_text","text":"Done."}]}],
        "usage":{"input_tokens":10,"output_tokens":2}}}""".replace("\n", "")

    @Test
    fun `a request carries the tools, the picture at full size and no stored state, and a tool call comes back parsed`() = runBlocking {
        server.enqueue(stream("""{"type":"response.created"}""", toolReply))
        val turn = session().send(UserTurn(parts = listOf(Part.Text("turn on dark theme"), Part.Image(byteArrayOf(1, 2, 3)))))

        assertEquals(StopKind.TOOL_USE, turn.stop)
        assertEquals("open_settings", turn.toolCalls.single().name)
        assertEquals("call_1", turn.toolCalls.single().id)
        assertEquals("display", turn.toolCalls.single().input["page"])
        assertEquals(200, turn.usage.inputTokens)
        assertEquals(800, turn.usage.cacheReadTokens)

        val sent = server.takeRequest()
        assertEquals("Bearer test-key", sent.getHeader("Authorization"))
        val body = json.readTree(sent.body.readUtf8())
        assertEquals("gpt-6.1-terra", body["model"].asText())
        assertEquals(false, body["store"].asBoolean())
        assertEquals("none", body["reasoning"]["effort"].asText())
        assertEquals(29, body["tools"].size())
        assertEquals("function", body["tools"][0]["type"].asText())
        val content = body["input"][0]["content"]
        assertEquals("input_text", content[0]["type"].asText())
        assertEquals("original", content[1]["detail"].asText())
        assertTrue(content[1]["image_url"].asText().startsWith("data:image/jpeg;base64,"))
    }

    @Test
    fun `the next request echoes what the model returned and answers its call`() = runBlocking {
        server.enqueue(stream(toolReply))
        server.enqueue(stream("""{"type":"response.output_text.delta","delta":"Done."}""", textReply))
        val session = session(config.copy(quickThinking = false))
        session.send(UserTurn(parts = listOf(Part.Text("go"))))
        val heard = StringBuilder()
        val last = session.send(
            UserTurn(listOf(ToolResult("call_1", listOf(Part.Text("Opened Display settings.")))), listOf(Part.Text("screen"))),
        ) { heard.append(it) }

        assertEquals(StopKind.END_TURN, last.stop)
        assertEquals("Done.", last.text)
        assertEquals("Done.", heard.toString())
        server.takeRequest()
        val body = json.readTree(server.takeRequest().body.readUtf8())
        assertEquals("low", body["reasoning"]["effort"].asText())
        val types = body["input"].map { it.path("type").asText(it.path("role").asText()) }
        assertEquals(listOf("user", "reasoning", "function_call", "function_call_output", "user"), types)
        assertEquals("abc", body["input"][1]["encrypted_content"].asText())
        assertEquals("call_1", body["input"][3]["call_id"].asText())
    }

    @Test
    fun `a failed request is not kept, and errors are explained`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"Incorrect API key provided"}}"""))
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"code":"credit_balance_exhausted"}}"""))
        server.enqueue(stream(textReply))
        val session = session()
        assertEquals(ModelErrorKind.AUTH, assertFailsWith<ModelException> { session.send(UserTurn(parts = listOf(Part.Text("a")))) }.kind)
        assertEquals(ModelErrorKind.PERMISSION, assertFailsWith<ModelException> { session.send(UserTurn(parts = listOf(Part.Text("a")))) }.kind)
        session.send(UserTurn(parts = listOf(Part.Text("a"))))
        repeat(2) { server.takeRequest() }
        assertEquals(1, json.readTree(server.takeRequest().body.readUtf8())["input"].size())
    }

    @Test
    fun `the priority tier is asked for only when it is switched on`() = runBlocking {
        repeat(2) { server.enqueue(stream(textReply)) }
        session().send(UserTurn(parts = listOf(Part.Text("hello"))))
        session(config.copy(priorityTier = true)).send(UserTurn(parts = listOf(Part.Text("hello"))))

        assertTrue(json.readTree(server.takeRequest().body.readUtf8()).path("service_tier").isMissingNode)
        assertEquals("priority", json.readTree(server.takeRequest().body.readUtf8())["service_tier"].asText())
    }

    @Test
    fun `a warm-up sends the same tools and instructions under the same cache key, once`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        val url = server.url("/v1/responses").toString()
        val warmed = config.copy(model = "gpt-warm-test")
        repeat(2) { OpenAiModelSession.warm("test-key", warmed, OkHttpClient(), url) }

        assertEquals(1, server.requestCount)
        val body = json.readTree(server.takeRequest().body.readUtf8())
        assertEquals(OpenAiModelSession.CACHE_KEY, body["prompt_cache_key"].asText())
        assertEquals(ToolCatalog.all.size, body["tools"].size())
        assertEquals(false, body["stream"].asBoolean())
    }

    @Test
    fun `a reply that is rewound leaves no trace in the next request`() = runBlocking {
        repeat(3) { server.enqueue(stream(textReply)) }
        val session = session()
        session.send(UserTurn(parts = listOf(Part.Text("first"))))
        val mark = session.mark()
        session.send(UserTurn(parts = listOf(Part.Text("did you feed the dog"))))
        session.rewind(mark)
        session.send(UserTurn(parts = listOf(Part.Text("second"))))

        repeat(2) { server.takeRequest() }
        val sent = server.takeRequest().body.readUtf8()
        assertTrue("first" in sent && "second" in sent)
        assertTrue("did you feed the dog" !in sent)
    }

    @Test
    fun `an answered turn is kept without the screen it showed, and what came before it is sent unchanged`() = runBlocking {
        server.enqueue(stream(toolReply))
        server.enqueue(stream(toolReply))
        server.enqueue(stream(textReply))
        val session = session()
        fun screen(n: Int) = listOf(Part.Image(byteArrayOf(n.toByte())), Part.Text("screen $n elements", passing = true))
        session.send(UserTurn(parts = listOf(Part.Text("turn on dark mode")) + screen(1)))
        session.send(UserTurn(listOf(ToolResult("call_1", listOf(Part.Text("Opened.")) + screen(2)))))
        session.send(UserTurn(listOf(ToolResult("call_1", listOf(Part.Text("Switched on.")) + screen(3)))))

        val first = server.takeRequest().body.readUtf8()
        val second = server.takeRequest().body.readUtf8()
        val third = server.takeRequest().body.readUtf8()
        assertTrue("screen 1 elements" in first && "input_image" in first)
        assertTrue("screen 1 elements" !in second && "screen 2 elements" in second && "turn on dark mode" in second)
        assertTrue("screen 2 elements" !in third && "screen 3 elements" in third && "Opened." in third && UserTurn.SCREEN_LEFT_OUT in third)
        assertEquals(1, Regex("input_image").findAll(third).count())
        // The prompt cache holds only if the earlier part of the conversation is byte for byte what was sent before.
        val kept = second.substringAfter("\"input\":[").substringBefore("screen 2 elements").substringBeforeLast("{\"type\":\"function_call_output\"")
        assertTrue(kept.length > 50 && kept in third, kept)
    }

    @Test
    fun `a finished task is condensed to what was asked and done`() = runBlocking {
        repeat(3) { server.enqueue(stream(textReply)) }
        val session = session()
        session.send(UserTurn(parts = listOf(Part.Text("first"))))
        val mark = session.mark()
        session.send(UserTurn(parts = listOf(Part.Text("open the display page"), Part.Text("a long list of elements", passing = true))))
        session.condense(mark, "open the display page", "Opened it. (Steps taken: open_settings \"display\")")
        session.send(UserTurn(parts = listOf(Part.Text("do that again"))))

        repeat(2) { server.takeRequest() }
        val sent = server.takeRequest().body.readUtf8()
        assertTrue("first" in sent && "open the display page" in sent && "Steps taken: open_settings" in sent && "do that again" in sent)
        assertTrue("a long list of elements" !in sent && UserTurn.SCREEN_LEFT_OUT !in sent)
    }
}

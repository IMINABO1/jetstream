package dev.jetstream.core

import com.fasterxml.jackson.databind.ObjectMapper
import dev.jetstream.core.agent.*
import dev.jetstream.core.gemini.GeminiModelSession
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.*

class GeminiModelSessionTest {
    private val server = MockWebServer()
    private val json = ObjectMapper()
    private val config = AgentConfig(provider = Provider.GEMINI, model = Provider.GEMINI.defaultModel)
    private fun session() = GeminiModelSession(OkHttpClient(), "gemini-test", config, server.url("/generate").toString())
    private fun stream(parts: String, finish: String = "STOP") = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody("data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":$parts},\"finishReason\":\"$finish\"}],\"usageMetadata\":{\"promptTokenCount\":100,\"cachedContentTokenCount\":70,\"candidatesTokenCount\":5,\"thoughtsTokenCount\":3}}\n\n")
    @AfterTest fun close() = server.shutdown()

    @Test fun `screenshots tools signatures and parallel results round trip`() = runBlocking {
        server.enqueue(stream("""[{"functionCall":{"name":"open_settings","args":{"page":"display"}},"thoughtSignature":"opaque"},{"functionCall":{"name":"wait","args":{"ms":100}}}]"""))
        server.enqueue(stream("""[{"text":"Done."}]"""))
        val session = session()
        val reply = session.send(UserTurn(parts = listOf(Part.Text("go"), Part.Image(byteArrayOf(1, 2)))))
        assertEquals(StopKind.TOOL_USE, reply.stop)
        assertEquals(2, reply.toolCalls.size)
        assertEquals(30, reply.usage.inputTokens)
        assertEquals(8, reply.usage.outputTokens)
        val first = server.takeRequest()
        assertEquals("gemini-test", first.getHeader("x-goog-api-key"))
        assertNull(first.getHeader("Authorization"))
        val body = json.readTree(first.body.readUtf8())
        assertEquals("image/jpeg", body["contents"][0]["parts"][1]["inlineData"]["mimeType"].asText())
        assertEquals(28, body["tools"][0]["functionDeclarations"].size())
        val spoken = StringBuilder()
        session.send(UserTurn(toolResults = reply.toolCalls.map { ToolResult(it.id, listOf(Part.Text("done"))) })) { spoken.append(it) }
        assertEquals("Done.", spoken.toString())
        val second = json.readTree(server.takeRequest().body.readUtf8())
        assertEquals("opaque", second["contents"][1]["parts"][0]["thoughtSignature"].asText())
        assertEquals("open_settings", second["contents"][2]["parts"][0]["functionResponse"]["name"].asText())
        assertFalse(second["contents"][0]["parts"].any { it.has("inlineData") })
    }

    @Test fun `refusal truncation and dropped streams do not commit history or expose tools`() = runBlocking {
        val session = session()
        for (finish in listOf("SAFETY", "MAX_TOKENS")) {
            server.enqueue(stream("""[{"functionCall":{"name":"tap","args":{"x":1,"y":2}}}]""", finish))
            val result = session.send(UserTurn(parts = listOf(Part.Text("discard"))))
            assertTrue(result.toolCalls.isEmpty())
        }
        server.enqueue(MockResponse().setBody("data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"partial\"}]}}]}\n\n"))
        assertFailsWith<ModelException> { session.send(UserTurn(parts = listOf(Part.Text("drop")))) }
        server.enqueue(stream("""[{"text":"ok"}]"""))
        session.send(UserTurn(parts = listOf(Part.Text("keep"))))
        repeat(3) { server.takeRequest() }
        assertEquals(1, json.readTree(server.takeRequest().body.readUtf8())["contents"].size())
    }

    @Test fun `rewind restores pending calls and condensation clears old screens`() = runBlocking {
        val session = session()
        val initial = session.mark()
        server.enqueue(stream("""[{"functionCall":{"id":"a","name":"wait","args":{"ms":10}}}]"""))
        session.send(UserTurn(parts = listOf(Part.Text("go"))))
        val pending = session.mark()
        server.enqueue(stream("""[{"text":"done"}]"""))
        session.send(UserTurn(listOf(ToolResult("a", listOf(Part.Text("ok"))))))
        session.rewind(pending)
        server.enqueue(stream("""[{"text":"again"}]"""))
        session.send(UserTurn(listOf(ToolResult("a", listOf(Part.Text("ok"))))))
        session.condense(initial, "task", "summary")
        server.enqueue(stream("""[{"text":"new"}]"""))
        session.send(UserTurn(parts = listOf(Part.Text("next"))))
        repeat(3) { server.takeRequest() }
        val body = json.readTree(server.takeRequest().body.readUtf8())
        assertEquals(3, body["contents"].size())
        assertEquals("summary", body["contents"][1]["parts"][0]["text"].asText())
    }

    @Test fun `quota errors are classified and thoughts are not spoken`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setBody("{}"))
        assertEquals(ModelErrorKind.RATE_LIMIT, assertFailsWith<ModelException> { session().send(UserTurn(parts = listOf(Part.Text("hi")))) }.kind)
        server.enqueue(stream("""[{"text":"internal","thought":true,"thoughtSignature":"sig"},{"text":"Hello"}]"""))
        val spoken = StringBuilder()
        val result = session().send(UserTurn(parts = listOf(Part.Text("hi")))) { spoken.append(it) }
        assertEquals("Hello", result.text)
        assertEquals("Hello", spoken.toString())
    }

    @Test fun `cancelling a silent socket returns promptly and leaves history unchanged`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
        val session = session()
        val sending = launch { session.send(UserTurn(parts = listOf(Part.Text("cancel")))) }
        withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)) }
        withTimeout(2000) { sending.cancelAndJoin() }
        server.enqueue(stream("""[{"text":"ok"}]"""))
        session.send(UserTurn(parts = listOf(Part.Text("retry"))))
        val body = json.readTree(server.takeRequest().body.readUtf8())
        assertEquals(1, body["contents"].size())
        assertEquals("retry", body["contents"][0]["parts"][0]["text"].asText())
    }

    @Test fun `text chunks and signature-only chunks are preserved across turns`() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Hel\"}]}}]}\n\n" +
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"lo\"},{\"thoughtSignature\":\"last\"}]},\"finishReason\":\"STOP\"}]}\n\n",
        ))
        val session = session()
        val pieces = mutableListOf<String>()
        assertEquals("Hello", session.send(UserTurn(parts = listOf(Part.Text("hi")))) { pieces += it }.text)
        assertEquals(listOf("Hel", "lo"), pieces)
        server.enqueue(stream("""[{"text":"ok"}]"""))
        session.send(UserTurn(parts = listOf(Part.Text("next"))))
        server.takeRequest()
        val body = json.readTree(server.takeRequest().body.readUtf8())
        assertEquals("last", body["contents"][1]["parts"][2]["thoughtSignature"].asText())
    }
}

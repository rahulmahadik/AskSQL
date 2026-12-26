package com.rahulmahadik.asksql.ide.llm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.rahulmahadik.asksql.ide.errors.AskSqlException
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Authenticator
import java.net.CookieHandler
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters

class TemperatureFallbackTest {

    private val claudeRejects = """{"type":"error","error":{"type":"invalid_request_error","message":"`temperature` is deprecated for this model."}}"""
    private val claudeAnswer =
        "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"SELECT 1\"}}\n\n"
    private val geminiAnswer = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"SELECT 1\"}]}}]}\n\n"
    private val openAiAnswer = "data: {\"choices\":[{\"delta\":{\"content\":\"SELECT 1\"}}]}\n\ndata: [DONE]\n\n"

    /** Hosted providers refuse a loopback base URL, so their requests are redirected. */
    private class Redirecting(private val port: Int) : HttpClient() {
        private val real = newHttpClient()
        private fun local(r: HttpRequest): HttpRequest {
            val uri = URI("http", null, "127.0.0.1", port, r.uri().path, r.uri().query, null)
            return HttpRequest.newBuilder(r) { _, _ -> true }.uri(uri).build()
        }
        override fun <T> send(r: HttpRequest, h: HttpResponse.BodyHandler<T>): HttpResponse<T> = real.send(local(r), h)
        override fun <T> sendAsync(r: HttpRequest, h: HttpResponse.BodyHandler<T>): CompletableFuture<HttpResponse<T>> = real.sendAsync(local(r), h)
        override fun <T> sendAsync(r: HttpRequest, h: HttpResponse.BodyHandler<T>, p: HttpResponse.PushPromiseHandler<T>?): CompletableFuture<HttpResponse<T>> = real.sendAsync(local(r), h, p)
        override fun cookieHandler(): Optional<CookieHandler> = real.cookieHandler()
        override fun connectTimeout(): Optional<Duration> = real.connectTimeout()
        override fun followRedirects(): Redirect = real.followRedirects()
        override fun proxy(): Optional<ProxySelector> = real.proxy()
        override fun sslContext(): SSLContext = real.sslContext()
        override fun sslParameters(): SSLParameters = real.sslParameters()
        override fun authenticator(): Optional<Authenticator> = real.authenticator()
        override fun version(): Version = real.version()
        override fun executor(): Optional<Executor> = real.executor()
    }

    private fun JsonObject.temperature() =
        get("temperature") ?: getAsJsonObject("generationConfig")?.get("temperature")

    private fun recording(ok: String, rejection: String, rejects: (JsonObject) -> Boolean, block: (HttpClient) -> Unit): List<JsonObject> {
        val seen = mutableListOf<JsonObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val body = JsonParser.parseString(ex.requestBody.readBytes().decodeToString()).asJsonObject
            seen += body
            val rejected = rejects(body)
            val bytes = (if (rejected) rejection else ok).toByteArray()
            ex.sendResponseHeaders(if (rejected) 400 else 200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block(Redirecting(server.address.port))
        } finally {
            server.stop(0)
        }
        return seen
    }

    private fun claude(http: HttpClient) = AnthropicClient(ProviderConfig(ProviderKind.ANTHROPIC, "any-claude", "k"), http)
    private fun gemini(http: HttpClient) = GeminiClient(ProviderConfig(ProviderKind.GOOGLE, "any-gemini", "k"), http)
    private fun openAi(http: HttpClient) = OpenAiCompatibleClient(ProviderConfig(ProviderKind.OPENAI, "any-model", "k"), http)

    private fun assertRecovers(ok: String, rejection: String, client: (HttpClient) -> LlmClient) {
        val tokens = StringBuilder()
        val seen = recording(ok, rejection, { it.temperature() != null }) { http ->
            assertEquals("SELECT 1", runBlocking { client(http).chat("sys", "user") { tokens.append(it) } }.text)
        }
        assertEquals("one re-send, no more", 2, seen.size)
        assertTrue(seen[1].temperature() == null)
        assertEquals("the answer streams once", "SELECT 1", tokens.toString())
        val first = seen[0].deepCopy().apply { remove("temperature"); remove("generationConfig") }
        assertEquals(first, seen[1])
    }

    private fun assertUnchanged(ok: String, client: (HttpClient) -> LlmClient) {
        val seen = recording(ok, "", { false }) { http ->
            assertEquals("SELECT 1", runBlocking { client(http).chat("sys", "user") }.text)
        }
        assertEquals("a model that accepts temperature costs one request", 1, seen.size)
        assertEquals(0.0, seen[0].temperature()!!.asDouble, 0.0)
    }

    @Test fun `claude recovers when the model rejects temperature`() = assertRecovers(claudeAnswer, claudeRejects, ::claude)

    @Test fun `gemini recovers when the model rejects temperature`() =
        assertRecovers(geminiAnswer, """{"error":{"code":400,"message":"temperature is not supported for this model"}}""", ::gemini)

    @Test fun `openai recovers when the model rejects temperature`() =
        assertRecovers(openAiAnswer, """{"error":{"message":"Unsupported value: 'temperature' does not support 0 with this model."}}""", ::openAi)

    @Test fun `claude models that accept temperature are sent exactly one request`() = assertUnchanged(claudeAnswer, ::claude)

    @Test fun `gemini models that accept temperature are sent exactly one request`() = assertUnchanged(geminiAnswer, ::gemini)

    @Test fun `openai models that accept temperature are sent exactly one request`() = assertUnchanged(openAiAnswer, ::openAi)

    @Test fun `any other rejection is reported and not re-sent`() {
        val other = """{"type":"error","error":{"type":"invalid_request_error","message":"Your credit balance is too low."}}"""
        val seen = recording(claudeAnswer, other, { true }) { http ->
            val e = assertThrows(AskSqlException::class.java) { runBlocking { claude(http).chat("s", "u") } }
            assertTrue(e.userMessage, e.userMessage.contains("credit balance"))
        }
        assertEquals(1, seen.size)
    }

    @Test fun `a provider that keeps rejecting is not asked a third time`() {
        val seen = recording(claudeAnswer, claudeRejects, { true }) { http ->
            assertThrows(AskSqlException::class.java) { runBlocking { claude(http).chat("s", "u") } }
        }
        assertEquals(2, seen.size)
    }

    @Test fun `an out-of-range temperature is not mistaken for an unsupported one`() {
        fun matches(m: String) = LlmClients.isUnsupportedTemperatureError(RuntimeException(m))
        assertFalse(matches("temperature: Input should be less than or equal to 1"))
        assertFalse(matches("temperature must be between 0 and 2"))
        assertFalse(matches("temperature: only values between 0 and 2 are valid"))
        assertTrue(matches("invalid temperature: only 1 is allowed for this model"))
        assertTrue(matches("`temperature` is deprecated for this model."))
    }
}

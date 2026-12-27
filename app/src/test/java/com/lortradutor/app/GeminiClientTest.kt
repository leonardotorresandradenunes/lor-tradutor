package com.lortradutor.app

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiClientTest {

    private val server = MockWebServer().apply { start() }
    private var clock = 0L
    private val client = GeminiClient(server.url("/v1beta").toString()) { clock }

    @After
    fun tearDown() = server.shutdown()

    private fun answer(part: String) = MockResponse().setBody(
        """{"candidates":[{"content":{"parts":[$part]},"finishReason":"STOP"}]}"""
    )

    private fun failure(code: Int, message: String) = MockResponse().setResponseCode(code)
        .setBody("""{"error":{"code":$code,"message":"$message"}}""")

    private fun nextModel() = server.takeRequest().path!!.substringAfter("models/").substringBefore(":")

    @Test
    fun `transcribes with the dedicated model and the person's key`() {
        server.enqueue(answer("""{"text":"Good morning"}"""))
        assertEquals("Good morning", client.transcribe(ByteArray(4), "AQ.key").text)
        val request = server.takeRequest()
        assertEquals("/v1beta/models/gemini-3.5-transcribe:generateContent", request.path)
        assertEquals("AQ.key", request.getHeader("x-goog-api-key"))
        assertTrue(!request.body.readUtf8().contains("ranslat"))
    }

    @Test
    fun `word times become subtitles`() {
        server.enqueue(
            answer(
                """{"audioTranscription":{"text":"Hello world. Bye","words":[
                {"word":"Hello","startOffset":"0.100s","endOffset":"0.400s"},
                {"word":"world.","startOffset":"0.500s","endOffset":"0.800s"},
                {"word":"Bye","startOffset":"1s","endOffset":"1.2s"}]}}"""
            )
        )
        val result = client.transcribe(ByteArray(4), "k", withTimestamps = true)
        assertEquals("Hello world. Bye", result.text)
        assertEquals(listOf(Segment(100, 800, "Hello world."), Segment(1000, 1200, "Bye")), result.segments)
    }

    @Test
    fun `retired model falls back and is skipped for a while`() {
        server.enqueue(failure(404, "This model is no longer available"))
        server.enqueue(answer("""{"text":"[{\"start\":0,\"end\":1.5,\"text\":\"Hi\"}]"}"""))
        server.enqueue(answer("""{"text":"[]"}"""))
        assertEquals("Hi", client.transcribe(ByteArray(4), "k").text)
        assertEquals("", client.transcribe(ByteArray(4), "k").text)
        assertEquals(
            listOf("gemini-3.5-transcribe", "gemini-3.5-flash-lite", "gemini-3.5-flash-lite"),
            List(3) { nextModel() }
        )
    }

    @Test
    fun `empty answer is checked by another model`() {
        server.enqueue(answer("""{"text":""}"""))
        server.enqueue(answer("""{"text":"[{\"start\":0,\"end\":1,\"text\":\"Hi\"}]"}"""))
        assertEquals("Hi", client.transcribe(ByteArray(4), "k", retryIfEmpty = true).text)
        server.enqueue(answer("""{"text":""}"""))
        server.enqueue(failure(429, "quota"))
        assertEquals("", client.transcribe(ByteArray(4), "k", retryIfEmpty = true).text)
    }

    @Test
    fun `bad key stops at once`() {
        server.enqueue(MockResponse().setResponseCode(400).setBody(
            """{"error":{"message":"API key not valid.","details":[{"reason":"API_KEY_INVALID"}]}}"""
        ))
        val e = assertThrows(ApiException::class.java) { client.transcribe(ByteArray(4), "k") }
        assertEquals(ApiErrorKind.INVALID_KEY, e.kind)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `quota is reported and retried after a minute`() {
        repeat(4) { server.enqueue(failure(429, "quota")) }
        val first = assertThrows(ApiException::class.java) { client.transcribe(ByteArray(4), "k") }
        assertEquals(ApiErrorKind.QUOTA, first.kind)
        assertThrows(ApiException::class.java) { client.transcribe(ByteArray(4), "k") }
        assertEquals(4, server.requestCount)
        clock = 61_000
        server.enqueue(answer("""{"text":"ok"}"""))
        assertEquals("ok", client.transcribe(ByteArray(4), "k").text)
    }

    @Test
    fun `speech returned as raw pcm is wrapped as wav`() {
        server.enqueue(answer("""{"inlineData":{"mimeType":"audio/L16;codec=pcm;rate=24000","data":"AAAAAA=="}}"""))
        val wav = client.synthesize("Oi", "k", "Aoede")
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals(48, wav.size)
        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("Aoede", body.getJSONObject("generationConfig").getJSONObject("speechConfig")
            .getJSONObject("voiceConfig").getString("voice"))
    }

    @Test
    fun `lists only models that can listen`() {
        fun model(name: String) = """{"name":"models/$name","supportedGenerationMethods":["generateContent"]}"""
        server.enqueue(MockResponse().setBody("""{"models":[${
            listOf("gemini-3.8-flash", "gemini-3.8-flash-tts", "gemini-3.1-flash-image",
                "gemini-3.5-flash-lite", "gemini-embedding-2").joinToString(",") { model(it) }
        }]}"""))
        assertEquals(listOf("gemini-3.8-flash", "gemini-3.5-flash-lite"), client.listListeningModels("k"))
    }
}

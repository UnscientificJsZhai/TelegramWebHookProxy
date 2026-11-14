package com.unscientificjszhai.tgp.service.ai.agent

import com.unscientificjszhai.tgp.models.MediaData
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartReader
import okio.Buffer
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class OpenAIVoiceIntegrationTest {
    private val bytes = byteArrayOf(0x4f, 0x67, 0x67, 0x53, 0, -1, -91, 13, 10)
    private val voice = listOf(MediaData(bytes, "audio/ogg"))
    private val writeTool = chatCompletion(
        """{"role":"assistant","tool_calls":[{"id":"write-1","type":"function","function":{"name":"write_skill","arguments":"{\"description\":\"test draft\",\"content\":\"one side effect\"}"}}]}""",
        "tool_calls",
    )

    @Test
    fun `every audio format is transcribed before an audio named chat model receives text`() =
        withReadyOpenAiAgent(fastMode = true, model = "gateway-audio-model") { server, settings, service ->
            settings.updateSettings { it.copy(ai = it.ai!!.copy(openAiTranscriptionModel = "gateway/asr")) }
            val formats = listOf(
                Triple("Audio/Ogg; codecs=opus", "ogg", "audio/ogg"),
                Triple("audio/opus", "ogg", "audio/ogg"),
                Triple("audio/mpeg", "mp3", "audio/mpeg"),
                Triple("audio/x-wav", "wav", "audio/wav"),
                Triple("audio/mp4", "m4a", "audio/mp4"),
                Triple("audio/flac", "flac", "audio/flac"),
            )
            for ((mime, extension, uploadMime) in formats) {
                server.enqueue(transcript("  known phrase  "))
                server.enqueue(chatCompletion())
                assertEquals("reply", service.sendMessage("caption", listOf(MediaData(bytes, mime))))
                assertTranscription(server, "gateway/asr", extension, uploadMime)
                val chat = takeChatRequest(server)
                assertEquals("gateway-audio-model", chat.string("model"))
                assertEquals("priority", chat.string("service_tier"))
                assertEquals("caption\n\nknown phrase", chat.lastUserParts().single().jsonObject.string("text"))
                assertFalse("input_audio" in chat.messages().toString())
            }
            assertEquals(1 + formats.size * 2, server.requestCount)
        }

    @Test
    fun `text and image inputs bypass transcription and empty input sends no request`() =
        withReadyOpenAiAgent { server, _, service ->
            assertEquals("", service.sendMessage(null, emptyList()))
            assertEquals(1, server.requestCount)
            server.enqueue(chatCompletion())
            assertEquals("reply", service.sendMessage("text only"))
            assertEquals("text only", takeChatRequest(server).lastUserParts().single().jsonObject.string("text"))
            server.enqueue(chatCompletion())
            assertEquals("reply", service.sendMessage("photo", listOf(MediaData(bytes, "image/png"))))
            val parts = takeChatRequest(server).lastUserParts()
            assertEquals("photo", parts.first().jsonObject.string("text"))
            assertEquals("image_url", parts.last().jsonObject.string("type"))
            assertEquals(3, server.requestCount)
        }

    @Test
    fun `transcribed turns preserve image history captions tool calls and results`() =
        withReadyOpenAiAgent { server, _, service ->
            server.enqueue(transcript("first recording"))
            server.enqueue(writeTool)
            server.enqueue(chatCompletion("""{"role":"assistant","content":"first answer"}"""))
            assertEquals("first answer", service.sendMessage("first caption", voice))
            assertTranscription(server)
            takeChatRequest(server)
            val past = takeChatRequest(server).messages()
            server.enqueue(transcript("second recording"))
            server.enqueue(chatCompletion())
            service.sendMessage("photo caption", voice + MediaData(bytes, "image/png"))
            assertTranscription(server)
            val combined = takeChatRequest(server)
            assertEquals(
                "photo caption\n\nsecond recording",
                combined.lastUserParts().first().jsonObject.string("text")
            )
            assertEquals("image_url", combined.lastUserParts().last().jsonObject.string("type"))
            server.enqueue(transcript("third recording"))
            server.enqueue(chatCompletion())
            service.sendMessage(null, voice)
            assertTranscription(server)
            val history = takeChatRequest(server).messages()
            assertFalse("input_audio" in history.toString())
            assertTrue("image_url" in history.toString())
            val userText = history.filter { it.jsonObject.string("role") == "user" }.map {
                it.jsonObject.getValue("content").jsonArray.first().jsonObject.string("text")
            }
            assertEquals(
                listOf(
                    "first caption\n\nfirst recording",
                    "photo caption\n\nsecond recording",
                    "third recording"
                ), userText
            )
            assertEquals(
                past.filter { it.jsonObject["tool_calls"] != null || it.jsonObject.string("role") == "tool" },
                history.filter { it.jsonObject["tool_calls"] != null || it.jsonObject.string("role") == "tool" })
            assertTrue(history.any { it.jsonObject["content"] == JsonPrimitive("first answer") })
            assertEquals(1, getAllSkills().total)
            assertEquals(8, server.requestCount)
        }

    @Test
    fun `input limits are checked before any upload and the exact audio boundary is accepted`() =
        withReadyOpenAiAgent { server, _, service ->
            val large = ByteArray(MAX_AUDIO_TRANSCRIPTION_BYTES) { it.toByte() }
            assertFailsWith<AudioTranscriptionTooLargeException> {
                service.sendMessage(null, voice + MediaData(large.copyOf(large.size + 1), "audio/ogg"))
            }
            assertFailsWith<AgentTurnFailedException> {
                service.sendMessage(null, voice + MediaData(large, "audio/ogg"))
            }
            assertFailsWith<IllegalArgumentException> {
                service.sendMessage("x".repeat(MAX_AGENT_TEXT_BYTES + 1), voice)
            }
            assertEquals(1, server.requestCount)
            server.enqueue(transcript("boundary recording"))
            server.enqueue(chatCompletion())
            assertEquals("reply", service.sendMessage(null, listOf(MediaData(large, "audio/ogg"))))
            assertTranscription(server, expectedBytes = large)
            assertEquals(
                "boundary recording",
                takeChatRequest(server).lastUserParts().single().jsonObject.string("text")
            )
            assertEquals(3, server.requestCount)
        }

    @Test
    fun `oversized combined text never reaches chat or history`() =
        withReadyOpenAiAgent { server, _, service ->
            server.enqueue(transcript("x".repeat(MAX_AGENT_TEXT_BYTES)))
            assertFailsWith<AgentTurnFailedException> { service.sendMessage("caption", voice) }
            assertTranscription(server)
            assertEquals(2, server.requestCount)
            server.enqueue(chatCompletion())
            service.sendMessage("next question")
            val users = takeChatRequest(server).messages().filter { it.jsonObject.string("role") == "user" }
            assertEquals(1, users.size)
        }

    @Test
    fun `transcription failures never start chat and chat rejection never repeats transcription`() =
        withReadyOpenAiAgent { server, _, service ->
            val failures = listOf(400, 401, 403, 404, 413, 415, 422, 429, 500).map { rejected(it) } +
                    listOf(
                        transcript("   "),
                        MockResponse.Builder().body("""{"text":42}""").build(),
                        MockResponse.Builder().body("""{"text":"unfinished""").build(),
                        MockResponse.Builder().body("""{"text":"phrase",invalid}""").build(),
                        MockResponse.Builder().body("x".repeat(MAX_RAW_RESPONSE_BYTES + 1)).build(),
                    )
            for (response in failures) {
                server.enqueue(response)
                assertFailsWith<AudioTranscriptionFailedException> { service.sendMessage("uncommitted voice", voice) }
                assertTranscription(server)
            }
            for (status in listOf(400, 415, 422)) {
                server.enqueue(transcript("uncommitted transcript"))
                server.enqueue(rejected(status))
                val failure =
                    assertFailsWith<AgentTurnFailedException> { service.sendMessage("uncommitted voice", voice) }
                assertTranscription(server)
                assertFalse("input_audio" in takeChatRequest(server).messages().toString())
                val upstream =
                    generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<AgentUpstreamHttpException>()
                        .first()
                assertEquals(status, upstream.statusCode)
            }
            server.enqueue(chatCompletion())
            service.sendMessage("next question")
            assertFalse("uncommitted" in takeChatRequest(server).messages().toString())
            assertEquals(1 + failures.size + 3 * 2 + 1, server.requestCount)
        }

    @Test
    fun `tool continuation failure never retranscribes reruns tool or commits failed turn`() =
        withReadyOpenAiAgent { server, _, service ->
            server.enqueue(transcript("failed recording"))
            server.enqueue(writeTool)
            server.enqueue(rejected(415))
            assertFailsWith<AgentTurnFailedException> { service.sendMessage("failed voice", voice) }
            assertTranscription(server)
            takeChatRequest(server)
            assertEquals("write-1", takeChatRequest(server).messages().last().jsonObject.string("tool_call_id"))
            assertEquals(1, getAllSkills().total)
            server.enqueue(chatCompletion())
            service.sendMessage("next question")
            val history = takeChatRequest(server).messages().toString()
            assertFalse("failed voice" in history)
            assertFalse("failed recording" in history)
            assertFalse("write-1" in history)
            assertEquals(5, server.requestCount)
        }

    @Test
    fun `multiple audio inputs use the turn snapshot and keep their order before one chat request`() =
        withReadyOpenAiAgent(fastMode = true) { server, settings, service ->
            coroutineScope {
                val turn = async { service.sendMessage("caption", voice + voice) }
                withContext(Dispatchers.IO) { assertTranscription(server) }
                settings.updateSettings {
                    it.copy(
                        ai = it.ai!!.copy(
                            openAiTranscriptionModel = "next-asr",
                            openAiFastMode = false
                        )
                    )
                }
                server.enqueue(transcript("first phrase"))
                server.enqueue(transcript("second phrase"))
                server.enqueue(chatCompletion())
                assertEquals("reply", turn.await())
            }
            assertTranscription(server)
            val first = takeChatRequest(server)
            assertEquals("priority", first.string("service_tier"))
            assertEquals(
                "caption\n\nfirst phrase\n\nsecond phrase",
                first.lastUserParts().single().jsonObject.string("text")
            )
            server.enqueue(transcript("next phrase"))
            server.enqueue(chatCompletion())
            service.sendMessage(null, voice)
            assertTranscription(server, model = "next-asr")
            val second = takeChatRequest(server)
            assertFalse("service_tier" in second)
            assertTrue("first phrase" in second.messages().toString())
            assertEquals("next phrase", second.lastUserParts().single().jsonObject.string("text"))
            assertEquals(6, server.requestCount)
        }

    @Test
    fun `cancelling transcription or later chat releases the session without committing history`() =
        withReadyOpenAiAgent { server, _, service ->
            coroutineScope {
                server.enqueue(MockResponse.Builder().headersDelay(4, TimeUnit.SECONDS).body("{}").build())
                val turn = async { service.sendMessage("cancelled voice", voice) }
                withContext(Dispatchers.IO) { assertTranscription(server) }
                withTimeout(2.seconds) { turn.cancelAndJoin() }
            }
            server.enqueue(transcript("cancelled transcript"))
            server.enqueue(MockResponse.Builder().headersDelay(4, TimeUnit.SECONDS).body("{}").build())
            coroutineScope {
                val turn = async { service.sendMessage("cancelled chat", voice) }
                withContext(Dispatchers.IO) {
                    assertTranscription(server)
                    takeChatRequest(server)
                }
                withTimeout(2.seconds) { turn.cancelAndJoin() }
            }
            server.enqueue(chatCompletion())
            assertEquals("reply", service.sendMessage("still here"))
            assertFalse("cancelled" in takeChatRequest(server).messages().toString())
            assertEquals(5, server.requestCount)
        }

    private fun assertTranscription(
        server: MockWebServer,
        model: String = "gpt-transcribe",
        format: String = "ogg",
        mime: String = "audio/ogg",
        expectedBytes: ByteArray = bytes,
    ) {
        val request = assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("/v1/audio/transcriptions", request.target)
        assertEquals("Bearer test-key", request.headers["Authorization"])
        val type = assertNotNull(request.headers["Content-Type"]).toMediaType()
        val fields = mutableMapOf<String, ByteArray>()
        MultipartReader(
            Buffer().write(assertNotNull(request.body)),
            assertNotNull(type.parameter("boundary"))
        ).use { reader ->
            while (true) {
                val part = reader.nextPart() ?: break
                val disposition = assertNotNull(part.headers["Content-Disposition"])
                if (disposition.contains("name=\"file\"")) {
                    assertTrue(disposition.contains("filename=\"telegram-voice.$format\""))
                    assertEquals(mime, part.headers["Content-Type"])
                    fields["file"] = part.body.readByteArray()
                } else {
                    assertEquals("form-data; name=\"model\"", disposition)
                    fields["model"] = part.body.readByteArray()
                }
            }
        }
        assertEquals(model, fields.getValue("model").decodeToString())
        assertContentEquals(expectedBytes, fields.getValue("file"))
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.messages() = getValue("messages").jsonArray
    private fun JsonObject.lastUserParts() = messages().last().jsonObject.getValue("content").jsonArray
    private fun rejected(status: Int, body: String = "") = MockResponse.Builder().code(status).body(body).build()
    private fun transcript(text: String) =
        MockResponse.Builder().body(buildJsonObject { put("text", text) }.toString()).build()
}

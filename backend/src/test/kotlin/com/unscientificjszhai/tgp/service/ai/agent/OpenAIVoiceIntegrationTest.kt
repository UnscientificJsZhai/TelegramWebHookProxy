package com.unscientificjszhai.tgp.service.ai.agent

import com.unscientificjszhai.tgp.models.MediaData
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartReader
import okio.Buffer
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class OpenAIVoiceIntegrationTest {
    private val bytes = byteArrayOf(0x4f, 0x67, 0x67, 0x53, 0, -1, -91, 13, 10)
    private val voice = listOf(MediaData(bytes, "audio/ogg"))
    private val writeTool = chatCompletion(
        """{"role":"assistant","tool_calls":[{"id":"write-1","type":"function","function":{"name":"write_skill","arguments":"{\"description\":\"test draft\",\"content\":\"one side effect\"}"}}]}""",
        "tool_calls",
    )

    @Test
    fun `arbitrary chat model receives the original audio with its caption and no transcription`() =
        withReadyOpenAiAgent { server, _, service ->
            val formats = listOf("Audio/Ogg; codecs=opus" to "ogg", "audio/opus" to "ogg", "audio/mpeg" to "mp3",
                "audio/x-wav" to "wav", "audio/mp4" to "m4a")
            for ((mime, format) in formats) {
                server.enqueue(chatCompletion())
                assertEquals("reply", service.sendMessage("listen", listOf(MediaData(bytes, mime))))
                val request = takeChatRequest(server)
                assertEquals("gateway-chat-alias", request.string("model"))
                val parts = request.messages().last().jsonObject.getValue("content").jsonArray
                assertEquals("listen", parts.first().jsonObject.string("text"))
                assertAudio(parts.last().jsonObject, format, bytes)
            }
            val large = ByteArray(MAX_AGENT_INLINE_MEDIA_BYTES) { it.toByte() }
            server.enqueue(chatCompletion())
            service.sendMessage(null, listOf(MediaData(large, "audio/ogg")))
            assertAudio(takeChatRequest(server).lastUserParts().single().jsonObject, "ogg", large)
            assertFailsWith<AudioTranscriptionTooLargeException> {
                service.sendMessage(null, listOf(MediaData(large.copyOf(large.size + 1), "audio/ogg")))
            }
            assertEquals(1 + formats.size + 1, server.requestCount)
        }

    @Test
    fun `each rejection sends the same bytes to transcription then text to the original chat model`() =
        withReadyOpenAiAgent(fastMode = true) { server, settings, service ->
            settings.updateSettings { it.copy(ai = it.ai!!.copy(openAiTranscriptionModel = "gateway/asr")) }
            val cases = listOf(
                Triple(400, "audio/ogg; codecs=opus", "ogg"),
                Triple(422, "audio/mpeg", "mp3"),
                Triple(413, "audio/x-wav", "wav"),
                Triple(415, "audio/x-m4a", "m4a"),
            )
            for ((status, mime, format) in cases) {
                server.enqueue(rejected(status, """{"error":{"message":"Invalid request"}}"""))
                server.enqueue(transcript("  known phrase  "))
                server.enqueue(chatCompletion())
                assertEquals("reply", service.sendMessage("caption", listOf(MediaData(bytes, mime))))
                val direct = takeChatRequest(server)
                assertEquals("priority", direct.string("service_tier"))
                assertAudio(direct.lastUserParts().last().jsonObject, format, bytes)
                val expectedMime = mapOf("ogg" to "audio/ogg", "mp3" to "audio/mpeg", "wav" to "audio/wav", "m4a" to "audio/mp4")
                assertTranscription(server, "gateway/asr", format, expectedMime.getValue(format))
                val fallback = takeChatRequest(server)
                assertEquals("gateway-chat-alias", fallback.string("model"))
                assertEquals("priority", fallback.string("service_tier"))
                assertFalse("input_audio" in fallback.messages().toString())
                assertEquals("caption\n\nknown phrase", fallback.lastUserParts().single().jsonObject.string("text"))
            }
            assertEquals(1 + cases.size * 3, server.requestCount)
        }

    @Test
    fun `fallback projects old audio but preserves captions tool calls results and assistant replies`() =
        withReadyOpenAiAgent { server, _, service ->
            server.enqueue(writeTool)
            server.enqueue(chatCompletion("""{"role":"assistant","content":"first answer"}"""))
            assertEquals("first answer", service.sendMessage(null, voice))
            takeChatRequest(server)
            val past = takeChatRequest(server).messages()
            server.enqueue(chatCompletion())
            service.sendMessage("photo caption", listOf(MediaData(bytes, "image/png")))
            assertEquals("image_url", takeChatRequest(server).lastUserParts().last().jsonObject.string("type"))
            server.enqueue(chatCompletion())
            service.sendMessage("old caption", voice)
            takeChatRequest(server)

            server.enqueue(rejected(400, """{"error":{"param":"model","message":"This model supports tools but does not support audio input"}}"""))
            server.enqueue(transcript("only the new recording"))
            server.enqueue(chatCompletion())
            service.sendMessage(null, voice)
            takeChatRequest(server)
            assertTranscription(server, "gpt-transcribe", "ogg", "audio/ogg")
            val history = takeChatRequest(server).messages()
            assertFalse("input_audio" in history.toString())
            assertFalse("image_url" in history.toString())
            val userText = history.filter { it.jsonObject.string("role") == "user" }.map {
                it.jsonObject.getValue("content").jsonArray.single().jsonObject.string("text")
            }
            assertEquals(listOf("[历史语音]", "photo caption", "old caption", "only the new recording"), userText)
            assertEquals(past.filter { it.jsonObject["tool_calls"] != null || it.jsonObject.string("role") == "tool" },
                history.filter { it.jsonObject["tool_calls"] != null || it.jsonObject.string("role") == "tool" })
            assertTrue(history.any { it.jsonObject["content"] == JsonPrimitive("first answer") })
            assertEquals(1, getAllSkills().total)
            assertEquals(8, server.requestCount)
        }

    @Test
    fun `FastAPI content union errors allow transcription even with truncated input echoes`() =
        withReadyOpenAiAgent { server, _, service ->
            val stringBranch = """{"loc":["body","messages",1,"content","str"],"type":"string_type","msg":"Input should be a valid string"}"""
            val listBranch = """{"loc":["body","messages",1,"content","list[union[TextContent,ImageUrlContent]]",0,"TextContent","type"],"type":"literal_error","msg":"Input should be 'text'"}"""
            val audioError = """{"loc":["body","messages",1,"content",0,"input_audio","format"],"msg":"Input should be 'wav' or 'mp3'"}"""
            val cases = listOf(
                422 to """{"detail":[$stringBranch,$listBranch]}""",
                400 to """{"detail":[$listBranch]}""",
                422 to """{"detail":[$stringBranch,$audioError]}""",
                // 第一条诊断已完整读取，后续 input 回显会在传输层的 4 KiB 上限处截断。
                422 to """{"detail":[${stringBranch.dropLast(1)},"input":"${"x".repeat(5000)}"}]}""",
            )
            for ((status, body) in cases) {
                server.enqueue(rejected(status, body))
                server.enqueue(transcript("known phrase"))
                server.enqueue(chatCompletion())
                assertEquals("reply", service.sendMessage("caption", voice))
                takeChatRequest(server)
                assertTranscription(server, "gpt-transcribe", "ogg", "audio/ogg")
                val fallback = takeChatRequest(server)
                assertEquals("gateway-chat-alias", fallback.string("model"))
                assertEquals("caption\n\nknown phrase", fallback.lastUserParts().single().jsonObject.string("text"))
                assertFalse("input_audio" in fallback.messages().toString())
            }
            assertEquals(1 + cases.size * 3, server.requestCount)
        }

    @Test
    fun `explicit unrelated parameters and non input HTTP errors never start transcription`() =
        withReadyOpenAiAgent(fastMode = true) { server, _, service ->
            val cases = listOf(
                400 to """{"error":{"message":"Unsupported parameter: 'service_tier'"}}""",
                422 to """{"error":{"param":"tools[0].function.parameters","message":"Invalid schema"}}""",
                400 to """{"error":{"param":"temperature"}}""",
                400 to """{"error":{"message":"Unrecognized request argument supplied: frequency_penalty"}}""",
                400 to """{"error":{"code":"invalid_api_key"}}""",
                422 to """{"detail":[{"loc":["body","service_tier"],"msg":"Extra inputs are not permitted"}]}""",
                422 to """[{"loc":["body","service_tier"],"msg":"Extra inputs are not permitted"}]""",
                422 to """{"detail":[{"loc":["body","messages",1,"content","str"],"msg":"Input should be a valid string"},{"loc":["body","service_tier"],"msg":"Extra inputs are not permitted"}]}""",
                422 to """{"detail":[{"loc":["body","messages",1,"content","list[TextContent]",0,"type"],"msg":"Input should be 'text'"},{"loc":["body","tools",0,"function","parameters"],"msg":"Invalid schema"},{"loc":["body","messages",1,"content",0,"input_audio","format"],"msg":"Invalid audio format"}]}""",
                400 to """{"error":{"param":"service_tier","message":"${"x".repeat(5000)}"}}""",
                401 to "", 403 to "", 429 to "", 500 to "", 503 to "",
            )
            for ((status, error) in cases) {
                server.enqueue(rejected(status, error))
                val failure = assertFailsWith<AgentTurnFailedException> { service.sendMessage("uncommitted", voice) }
                val upstream = generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<AgentUpstreamHttpException>().first()
                assertEquals(status, upstream.statusCode)
                takeChatRequest(server)
            }
            assertEquals(1 + cases.size, server.requestCount)
        }

    @Test
    fun `tool continuation rejection never reruns tool or commits failed turn`() =
        withReadyOpenAiAgent { server, _, service ->
            server.enqueue(writeTool)
            server.enqueue(rejected(415))
            assertFailsWith<AgentTurnFailedException> { service.sendMessage("failed voice", voice) }
            takeChatRequest(server)
            assertEquals("write-1", takeChatRequest(server).messages().last().jsonObject.string("tool_call_id"))
            assertEquals(1, getAllSkills().total)
            server.enqueue(chatCompletion())
            service.sendMessage("next question")
            val history = takeChatRequest(server).messages()
            assertFalse("failed voice" in history.toString())
            assertFalse("write-1" in history.toString())
            assertEquals(4, server.requestCount)
        }

    @Test
    fun `transcription errors and later chat errors are distinct and neither commits history`() =
        withReadyOpenAiAgent { server, _, service ->
            for (invalid in listOf(rejected(404), transcript("   "))) {
                server.enqueue(rejected(415))
                server.enqueue(invalid)
                assertFailsWith<AudioTranscriptionFailedException> { service.sendMessage("uncommitted voice", voice) }
                takeChatRequest(server)
                assertTranscription(server, "gpt-transcribe", "ogg", "audio/ogg")
            }
            server.enqueue(rejected(415))
            server.enqueue(transcript("uncommitted transcript"))
            server.enqueue(rejected(422))
            assertFailsWith<AgentTurnFailedException> { service.sendMessage("uncommitted voice", voice) }
            takeChatRequest(server)
            assertTranscription(server, "gpt-transcribe", "ogg", "audio/ogg")
            takeChatRequest(server)
            server.enqueue(chatCompletion())
            service.sendMessage("next question")
            assertFalse("uncommitted" in takeChatRequest(server).messages().toString())
            assertEquals(9, server.requestCount)
        }

    @Test
    fun `changing transcription model in flight preserves the turn snapshot and the next turn history`() =
        withReadyOpenAiAgent(fastMode = true) { server, settings, service ->
            coroutineScope {
                val turn = async { service.sendMessage("first caption", voice) }
                val first = withContext(Dispatchers.IO) { takeChatRequest(server) }
                assertEquals("priority", first.string("service_tier"))
                settings.updateSettings { it.copy(ai = it.ai!!.copy(openAiTranscriptionModel = "next-asr", openAiFastMode = false)) }
                server.enqueue(rejected(415))
                server.enqueue(transcript("first phrase"))
                server.enqueue(chatCompletion())
                assertEquals("reply", turn.await())
            }
            assertTranscription(server, "gpt-transcribe", "ogg", "audio/ogg")
            assertEquals("priority", takeChatRequest(server).string("service_tier"))
            server.enqueue(rejected(415))
            server.enqueue(transcript("second phrase"))
            server.enqueue(chatCompletion())
            service.sendMessage(null, voice)
            val second = takeChatRequest(server)
            assertFalse("service_tier" in second)
            assertTrue(second.messages().toString().contains("first phrase"))
            assertTranscription(server, "next-asr", "ogg", "audio/ogg")
            assertFalse("service_tier" in takeChatRequest(server))
        }

    @Test
    fun `slow optional error body allows fallback but cancellation before headers does not`() =
        withReadyOpenAiAgent { server, _, service ->
            server.enqueue(MockResponse.Builder().code(422).body("delayed").bodyDelay(4, TimeUnit.SECONDS).build())
            server.enqueue(transcript("partial error body"))
            server.enqueue(chatCompletion())
            assertEquals("reply", withTimeout(3.seconds) { service.sendMessage(null, voice) })
            takeChatRequest(server)
            assertTranscription(server, "gpt-transcribe", "ogg", "audio/ogg")
            takeChatRequest(server)
            coroutineScope {
                server.enqueue(MockResponse.Builder().code(400).headersDelay(4, TimeUnit.SECONDS).build())
                val turn = async { service.sendMessage("cancelled voice", voice) }
                withContext(Dispatchers.IO) { takeChatRequest(server) }
                withTimeout(2.seconds) { turn.cancelAndJoin() }
            }
            server.enqueue(MockResponse.Builder().code(400).headersDelay(4, TimeUnit.SECONDS).build())
            assertFailsWith<TimeoutCancellationException> {
                withTimeout(750.milliseconds) { service.sendMessage("timed out voice", voice) }
            }
            takeChatRequest(server)
            server.enqueue(chatCompletion())
            service.sendMessage("still here")
            val history = takeChatRequest(server).messages().toString()
            assertFalse("cancelled voice" in history)
            assertFalse("timed out voice" in history)
            assertEquals(7, server.requestCount)
        }

    @Test
    fun `only the first four KiB of an initial audio rejection can affect the fallback decision`() =
        withReadyOpenAiAgent { server, _, service ->
            server.enqueue(rejected(400, " ".repeat(4096) + """{"error":{"param":"service_tier"}}"""))
            server.enqueue(transcript("known phrase"))
            server.enqueue(chatCompletion())
            assertEquals("reply", service.sendMessage(null, voice))
            takeChatRequest(server)
            assertTranscription(server, "gpt-transcribe", "ogg", "audio/ogg")
            assertEquals("known phrase", takeChatRequest(server).lastUserParts().single().jsonObject.string("text"))
        }

    private fun assertTranscription(server: MockWebServer, model: String, format: String, mime: String) {
        val request = assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("/v1/audio/transcriptions", request.target)
        assertEquals("Bearer test-key", request.headers["Authorization"])
        val type = assertNotNull(request.headers["Content-Type"]).toMediaType()
        val fields = mutableMapOf<String, ByteArray>()
        MultipartReader(Buffer().write(assertNotNull(request.body)), assertNotNull(type.parameter("boundary"))).use { reader ->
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
        assertContentEquals(bytes, fields.getValue("file"))
    }

    private fun assertAudio(part: JsonObject, format: String, expected: ByteArray) {
        assertEquals("input_audio", part.string("type"))
        val audio = part.getValue("input_audio").jsonObject
        assertEquals(format, audio.string("format"))
        assertContentEquals(expected, Base64.getDecoder().decode(audio.string("data")))
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.messages() = getValue("messages").jsonArray
    private fun JsonObject.lastUserParts() = messages().last().jsonObject.getValue("content").jsonArray
    private fun rejected(status: Int, body: String = "") = MockResponse.Builder().code(status).body(body).build()
    private fun transcript(text: String) = MockResponse.Builder().body(buildJsonObject { put("text", text) }.toString()).build()
}

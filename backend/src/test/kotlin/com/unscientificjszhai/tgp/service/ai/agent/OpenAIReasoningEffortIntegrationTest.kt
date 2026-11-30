package com.unscientificjszhai.tgp.service.ai.agent

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.unscientificjszhai.tgp.models.MediaData
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** 推理强度由配置决定，不依赖模型名，并在工具续轮中保持一致。 */
class OpenAIReasoningEffortIntegrationTest {
    @Test
    fun `voice transcription is followed by chat with default none for any model name`() =
        withReadyOpenAiAgent(model = "gateway-chat-alias") { server, _, service ->
            server.enqueue(MockResponse.Builder().body("""{"text":"known phrase"}""").build())
            server.enqueue(chatCompletion())
            assertEquals("reply", service.sendMessage(null, listOf(MediaData(byteArrayOf(1), "audio/ogg"))))
            val transcription = assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertEquals("/v1/audio/transcriptions", transcription.target)
            assertFalse("reasoning_effort" in assertNotNull(transcription.body).utf8())
            val chat = takeChatRequest(server)
            assertEquals(JsonPrimitive("none"), chat["reasoning_effort"])
            assertTrue("known phrase" in chat.getValue("messages").toString())
        }

    @Test
    fun `blank reasoning effort omits the field even for formerly hardcoded GPT models`() {
        for (model in listOf("gpt-5.6-luna", "gpt-6-luna", "gateway-chat-alias")) {
            withReadyOpenAiAgent(model = model, reasoningEffort = "   ") { server, _, service ->
                server.enqueue(chatCompletion())
                assertEquals("reply", service.sendMessage("question"))
                assertFalse("reasoning_effort" in takeChatRequest(server))
            }
        }
    }

    @Test
    fun `custom reasoning effort is sent as configured without an enum whitelist`() =
        withReadyOpenAiAgent(reasoningEffort = " provider-specific ") { server, _, service ->
            server.enqueue(chatCompletion())
            assertEquals("reply", service.sendMessage("question"))
            assertEquals(JsonPrimitive("provider-specific"), takeChatRequest(server)["reasoning_effort"])
        }

    @Test
    fun `official GPT-5 point 4 keeps priority and effort through a Responses tool round and retains chat history`() =
        withReadyOpenAiAgent(model = "gpt-5.4-mini", mockOfficialEndpoint = true) { server, settings, service ->
            server.enqueue(chatCompletion("""{"role":"assistant","content":"marker confirmed"}"""))
            assertEquals("marker confirmed", service.sendMessage("remember the marker"))
            assertEquals(JsonPrimitive("none"), takeChatRequest(server)["reasoning_effort"])

            settings.updateSettings {
                it.copy(ai = it.ai!!.copy(openAiFastMode = true, openAiReasoningEffort = "low"))
            }
            server.enqueue(responsesOutput(
                """{"type":"reasoning","id":"rs_1","summary":[],"encrypted_content":"encrypted"},""" +
                    """{"type":"function_call","id":"fc_1","call_id":"call_1","name":"read_skill","arguments":"{\"id\":\"sample\"}","status":"completed"}""",
            ))
            server.enqueue(responsesOutput(
                """{"type":"message","role":"assistant","id":"msg_1","status":"completed","phase":"commentary","content":[{"type":"output_text","text":"checking","annotations":[]}]},""" +
                    """{"type":"message","role":"assistant","id":"msg_2","status":"completed","phase":"final_answer","content":[{"type":"output_text","text":"marker reply","annotations":[]}]}""",
            ))
            assertEquals("marker reply", service.sendMessage("check the marker", listOf(MediaData(byteArrayOf(1), "image/png"))))

            val first = takeResponsesRequest(server)
            assertEquals(JsonPrimitive("priority"), first["service_tier"])
            assertEquals(JsonPrimitive("low"), first.getValue("reasoning").jsonObject["effort"])
            assertEquals(JsonPrimitive(false), first["store"])
            assertContains(first.getValue("include").jsonArray, JsonPrimitive("reasoning.encrypted_content"))
            val initialInput = first.getValue("input").jsonArray
            assertTrue(initialInput.any { it.jsonObject["content"] == JsonPrimitive("marker confirmed") })
            val image = initialInput.last().jsonObject.getValue("content").jsonArray.last().jsonObject
            assertEquals(JsonPrimitive("input_image"), image["type"])
            assertEquals(JsonPrimitive("data:image/png;base64,AQ=="), image["image_url"])
            assertTrue(first.getValue("tools").jsonArray.any {
                val tool = it.jsonObject
                tool["name"] == JsonPrimitive("read_skill") && tool["strict"] == JsonPrimitive(false)
            })

            val continuation = takeResponsesRequest(server)
            assertEquals(first["reasoning"], continuation["reasoning"])
            assertEquals(first["service_tier"], continuation["service_tier"])
            val continuationInput = continuation.getValue("input").jsonArray
            assertEquals(initialInput, continuationInput.take(initialInput.size))
            val (reasoning, call, result) = continuationInput.drop(initialInput.size).map(JsonElement::jsonObject)
            assertEquals(JsonPrimitive("encrypted"), reasoning["encrypted_content"])
            assertEquals(JsonPrimitive("fc_1"), call["id"])
            assertEquals(JsonPrimitive("function_call_output"), result["type"])
            assertEquals(call["call_id"], result["call_id"])
            val toolOutput = Json.parseToJsonElement(result.getValue("output").jsonPrimitive.content).jsonObject
            assertContains(toolOutput.getValue("error").jsonPrimitive.content, "sample")

            settings.updateSettings {
                it.copy(ai = it.ai!!.copy(openAiFastMode = false, openAiReasoningEffort = ""))
            }
            server.enqueue(chatCompletion())
            assertEquals("reply", service.sendMessage("check history after the update"))
            val resumed = takeChatRequest(server)
            assertFalse("service_tier" in resumed)
            assertFalse("reasoning_effort" in resumed)
            val history = resumed.getValue("messages").jsonArray
            assertTrue(history.any { it.jsonObject["content"] == JsonPrimitive("marker reply") })
            assertTrue(history.any { it.jsonObject["tool_call_id"] == JsonPrimitive("call_1") })
            assertEquals(5, server.requestCount)
        }

    @Test
    fun `official GPT-5 point 6 leaves reasoning unset and never retries a rejected Responses request`() =
        withReadyOpenAiAgent(model = "gpt-5.6-luna", reasoningEffort = "", mockOfficialEndpoint = true) { server, settings, service ->
            server.enqueue(MockResponse.Builder().code(503).setHeader("Retry-After", "0").build())
            server.enqueue(responsesOutput(
                """{"type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"new reply"}]}""",
            ))
            assertFailsWith<AgentTurnFailedException> { service.sendMessage("rejected question") }
            val rejected = takeResponsesRequest(server)
            assertFalse("reasoning" in rejected)
            assertFalse("service_tier" in rejected)
            assertEquals(2, server.requestCount)

            assertEquals("new reply", service.sendMessage("new question"))
            assertFalse("rejected question" in takeResponsesRequest(server).getValue("input").toString())

            settings.updateSettings { it.copy(ai = it.ai!!.copy(openAiReasoningEffort = "none")) }
            server.enqueue(chatCompletion())
            assertEquals("reply", service.sendMessage("switch to explicit none"))
            assertEquals(JsonPrimitive("none"), takeChatRequest(server)["reasoning_effort"])
        }

    @Test
    fun `upstream rejection logs status without exposing details or replaying the turn`() =
        withReadyOpenAiAgent(fastMode = true, model = "gpt-5.4-mini", reasoningEffort = "low") { server, settings, service ->
            val logger = LoggerFactory.getLogger(OpenAIAgentService::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                val privateResponse = "private upstream detail"
                server.enqueue(MockResponse.Builder().code(400).body(privateResponse).build())
                val failure = assertFailsWith<AgentTurnFailedException> { service.sendMessage("rejected question") }
                val upstream = generateSequence<Throwable>(failure) { it.cause }
                    .filterIsInstance<AgentUpstreamHttpException>().single()
                assertEquals(400, upstream.statusCode)
                val rejected = takeChatRequest(server)
                assertEquals(JsonPrimitive("priority"), rejected["service_tier"])
                assertEquals(JsonPrimitive("low"), rejected["reasoning_effort"])
                assertEquals(2, server.requestCount)
                assertTrue(appender.list.any { "httpStatus=400" in it.formattedMessage })
                assertTrue(appender.list.none { privateResponse in it.formattedMessage || it.throwableProxy != null })

                settings.updateSettings { it.copy(ai = it.ai!!.copy(openAiReasoningEffort = "none")) }
                server.enqueue(chatCompletion())
                assertEquals("reply", service.sendMessage("next question"))
                val next = takeChatRequest(server)
                assertEquals(JsonPrimitive("none"), next["reasoning_effort"])
                assertFalse("rejected question" in next.getValue("messages").toString())
            } finally {
                logger.detachAppender(appender)
                appender.stop()
            }
        }

    @Test
    fun `tool continuation keeps its admitted effort and the next turn uses an empty setting`() =
        withReadyOpenAiAgent(reasoningEffort = "high") { server, settings, service ->
            coroutineScope {
                val turn = async { service.sendMessage("read a skill") }
                val first = withContext(Dispatchers.IO) { takeChatRequest(server) }
                assertEquals(JsonPrimitive("high"), first["reasoning_effort"])
                settings.updateSettings { it.copy(ai = it.ai!!.copy(openAiReasoningEffort = "")) }
                val toolCall =
                    """{"id":"read-1","type":"function","function":{"name":"read_skill","arguments":"{\"id\":\"example\"}"}}"""
                server.enqueue(chatCompletion("""{"role":"assistant","tool_calls":[$toolCall]}""", "tool_calls"))
                server.enqueue(chatCompletion())
                assertEquals("reply", turn.await())
            }
            assertEquals(JsonPrimitive("high"), takeChatRequest(server)["reasoning_effort"])
            server.enqueue(chatCompletion())
            assertEquals("reply", service.sendMessage("next question"))
            val next = takeChatRequest(server)
            assertFalse("reasoning_effort" in next)
            assertTrue("read a skill" in next.getValue("messages").toString())
            assertEquals(4, server.requestCount)
        }

    private fun responsesOutput(output: String): MockResponse = MockResponse.Builder().body(
        """{"status":"completed","service_tier":"priority","output":[$output]}""",
    ).build()

    private fun takeResponsesRequest(server: MockWebServer): JsonObject {
        val request = assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("/v1/responses", request.target)
        return Json.parseToJsonElement(assertNotNull(request.body).utf8()).jsonObject
    }
}

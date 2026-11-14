package com.unscientificjszhai.tgp.service.ai.agent

import com.unscientificjszhai.tgp.models.MediaData
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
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
}

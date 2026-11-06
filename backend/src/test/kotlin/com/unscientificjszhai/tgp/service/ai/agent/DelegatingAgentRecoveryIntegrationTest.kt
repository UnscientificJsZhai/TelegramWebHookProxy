package com.unscientificjszhai.tgp.service.ai.agent

import com.unscientificjszhai.tgp.di.AgentComponent
import com.unscientificjszhai.tgp.models.AIProvider
import com.unscientificjszhai.tgp.models.AISettings
import com.unscientificjszhai.tgp.models.AppSettings
import com.unscientificjszhai.tgp.models.MediaData
import com.unscientificjszhai.tgp.repository.SkillRepository
import com.unscientificjszhai.tgp.service.SettingsChangeCoordinator
import com.unscientificjszhai.tgp.service.replaceSettingsForTest
import com.unscientificjszhai.tgp.service.ai.MCPClientService
import io.mockk.mockk
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class DelegatingAgentRecoveryIntegrationTest {
    @Test
    fun `saving unrelated settings retains the published OpenAI service and conversation history`() =
        withReadyOpenAiAgent { server, settings, service ->
            repeat(2) { server.enqueue(chatCompletion()) }
            assertEquals("reply", service.sendMessage("first history canary"))
            settings.updateSettings { current ->
                current.copy(
                    chatId = "new webhook default", ai = current.ai!!.copy(
                        geminiApiKey = "unused-key",
                        autoCleanContextIntervalMinutes = 5,
                        silentContextCleanup = true,
                    )
                )
            }
            val version = settings.currentSettingsSnapshot().generation
            withTimeout(5.seconds) {
                service.availability.first { it.state == AgentAvailabilityState.READY && it.settingsVersion == version }
            }
            assertEquals("reply", service.sendMessage("second history canary"))
            assertEquals(3, server.requestCount)
            assertTrue(takeChatRequest(server).toString().contains("first history canary"))
            val secondBody = takeChatRequest(server).toString()
            assertTrue(secondBody.contains("first history canary"))
            assertTrue(secondBody.contains("second history canary"))
        }

    @Test
    fun `a third party that rejects service tier works by default and recovers when Fast mode is disabled`() =
        withReadyOpenAiAgent { server, settings, service ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = Json.parseToJsonElement(assertNotNull(request.body).utf8()).jsonObject
                    return if ("service_tier" in body) {
                        MockResponse.Builder().code(400).body("""{"error":{"message":"unsupported service_tier"}}""").build()
                    } else chatCompletion()
                }
            }

            assertEquals("reply", service.sendMessage("before-toggle"))
            assertFalse("service_tier" in takeChatRequest(server))
            settings.setFastMode(true)
            assertFailsWith<AgentTurnFailedException> { service.sendMessage("rejected-turn") }
            assertEquals(JsonPrimitive("priority"), takeChatRequest(server)["service_tier"])
            assertEquals(3, server.requestCount) // 模型发现、普通回合、上游明确拒绝的回合各一次。

            settings.setFastMode(false)
            assertEquals("reply", service.sendMessage("after-toggle"))
            val resumed = takeChatRequest(server)
            assertFalse("service_tier" in resumed)
            val history = resumed.getValue("messages").toString()
            assertTrue(history.contains("before-toggle"))
            assertFalse(history.contains("rejected-turn"))
        }

    @Test
    fun `tool continuation keeps its admitted Fast mode and the next turn uses the new setting`() =
        withReadyOpenAiAgent { server, settings, service ->
            settings.setFastMode(true)
            coroutineScope {
                val turn = async { service.sendMessage("read a skill") }
                val first = withContext(Dispatchers.IO) { takeChatRequest(server) }
                assertEquals(JsonPrimitive("priority"), first["service_tier"])
                settings.setFastMode(false)
                val toolCall = """{"id":"read-1","type":"function","function":{"name":"read_skill","arguments":"{\"id\":\"example\"}"}}"""
                server.enqueue(chatCompletion("""{"role":"assistant","tool_calls":[$toolCall]}""", "tool_calls"))
                server.enqueue(chatCompletion())
                assertEquals("reply", turn.await())
            }
            val continuation = takeChatRequest(server)
            assertEquals(JsonPrimitive("priority"), continuation["service_tier"])
            assertEquals(JsonPrimitive("read-1"), continuation.getValue("messages").jsonArray.last().jsonObject["tool_call_id"])
            server.enqueue(chatCompletion())
            assertEquals("reply", service.sendMessage("next turn"))
            assertFalse("service_tier" in takeChatRequest(server))
        }

    @Test
    fun `voice turns request priority for chat but omit it from transcription`() =
        withReadyOpenAiAgent(fastMode = true) { server, _, service ->
            server.enqueue(MockResponse.Builder().body("""{"text":"voice message"}""").build())
            server.enqueue(chatCompletion())
            val voice = MediaData("OggS".encodeToByteArray(), "audio/ogg")
            assertEquals("reply", service.sendMessage(null, listOf(voice)))

            val transcription = assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertEquals("/v1/audio/transcriptions", transcription.target)
            assertFalse(assertNotNull(transcription.body).utf8().contains("service_tier"))
            assertEquals(JsonPrimitive("priority"), takeChatRequest(server)["service_tier"])
        }

    private fun SettingsChangeCoordinator.setFastMode(enabled: Boolean) {
        updateSettings { it.copy(ai = it.ai!!.copy(openAiFastMode = enabled)) }
    }

    private fun chatCompletion(
        message: String = """{"role":"assistant","content":"reply"}""",
        finishReason: String = "stop",
    ) = MockResponse.Builder().setHeader("Content-Type", "application/json").body(
        """{"id":"completion","object":"chat.completion","created":0,"model":"gpt-5.6-luna","choices":[{"index":0,"finish_reason":"$finishReason","message":$message}]}""",
    ).build()

    private fun takeChatRequest(server: MockWebServer): JsonObject {
        val request = assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("/v1/chat/completions", request.url.encodedPath)
        return Json.parseToJsonElement(assertNotNull(request.body).utf8()).jsonObject
    }

    private fun withReadyOpenAiAgent(
        fastMode: Boolean = false,
        test: suspend (MockWebServer, SettingsChangeCoordinator, DelegatingAgentService) -> Unit,
    ) = runBlocking {
        val directory = Files.createTempDirectory("delegating-agent-retain-history").toFile()
        val server = MockWebServer()
        val parentJob = SupervisorJob(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + parentJob)
        var delegating: DelegatingAgentService? = null
        try {
            server.start()
            server.enqueue(
                MockResponse.Builder().code(200).body(
                    """{"data":[{"id":"gpt-5.6-luna","object":"model","created":0,"owned_by":"test"}]}""",
                ).build()
            )
            val barrier = ModelSwitchBarrier()
            val settings = SettingsChangeCoordinator.forTesting(File(directory, "settings.json"), barrier)
            val skills = SkillRepository.forTesting(File(directory, "skills.json"))
            settings.replaceSettingsForTest(
                AppSettings(
                    ai = AISettings(
                        provider = AIProvider.OPENAI,
                        openAiApiKey = "test-key",
                        openAiBaseUrl = server.url("/v1").toString().trimEnd('/'),
                        selectedModel = "gpt-5.6-luna",
                        agentEnabled = true,
                        openAiFastMode = fastMode,
                    )
                )
            )
            val components = CopyOnWriteArrayList<TestAgentComponent>()
            val factory = object : AgentComponent.Factory {
                override fun create(): AgentComponent =
                    TestAgentComponent(scope, settings, skills).also(components::add)
            }
            val service = DelegatingAgentService(factory, settings, skills, barrier, scope)
            delegating = service
            withTimeout(5.seconds) { service.availability.first { it.state == AgentAvailabilityState.READY } }
            assertEquals("/v1/models", assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)).target)
            withTimeout(10.seconds) { test(server, settings, service) }
            assertFalse(barrier.isSwitching)
            assertEquals(1, components.size)
        } finally {
            delegating?.close()?.join()
            parentJob.cancelAndJoin()
            server.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun `transient OpenAI startup failure recovers with a new component without settings resave`() = runBlocking {
        val directory = Files.createTempDirectory("delegating-agent-recovery").toFile()
        val server = MockWebServer()
        val parentJob = SupervisorJob(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + parentJob)
        var delegating: DelegatingAgentService? = null
        try {
            server.start()
            server.enqueue(
                MockResponse.Builder()
                    .code(503)
                    .body("first-candidate-response-secret")
                    .build(),
            )
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .setHeader("Content-Type", "application/json")
                    .body(
                        """{"data":[{"id":"gpt-5.6-luna","object":"model","created":0,"owned_by":"test"}]}""",
                    )
                    .build(),
            )
            val barrier = ModelSwitchBarrier()
            val settingsChangeCoordinator =
                SettingsChangeCoordinator.forTesting(File(directory, "settings.json"), barrier)
            val skillRepository = SkillRepository.forTesting(File(directory, "skills.json"))
            settingsChangeCoordinator.replaceSettingsForTest(
                AppSettings(
                    ai = AISettings(
                        provider = AIProvider.OPENAI,
                        openAiApiKey = "test-key",
                        openAiBaseUrl = server.url("/v1").toString().trimEnd('/'),
                        agentEnabled = true,
                    ),
                ),
            )
            val components = CopyOnWriteArrayList<TestAgentComponent>()
            val factory = object : AgentComponent.Factory {
                override fun create(): AgentComponent = TestAgentComponent(
                    scope,
                    settingsChangeCoordinator,
                    skillRepository,
                ).also(components::add)
            }
            delegating = DelegatingAgentService(
                factory,
                settingsChangeCoordinator,
                skillRepository,
                barrier,
                scope,
            )

            val retry = withTimeout(5.seconds) {
                delegating.availability.first { it.state == AgentAvailabilityState.RETRY_SCHEDULED }
            }
            assertEquals(AgentFailureKind.UPSTREAM_HTTP, retry.failure?.kind)
            val emptyReset = checkNotNull(delegating.resetSession())
            emptyReset.join()
            assertFalse(emptyReset.isCancelled)
            val ready = withTimeout(8.seconds) {
                delegating.availability.first { it.state == AgentAvailabilityState.READY }
            }

            assertEquals(2, ready.attempt)
            assertEquals(2, components.size)
            assertEquals(2, server.requestCount)
            assertTrue(delegating.isAiFeatureEnabled(settingsChangeCoordinator.settingsFlow.value.ai!!))
        } finally {
            delegating?.close()?.join()
            parentJob.cancelAndJoin()
            server.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun `disabling Agent waits for an admitted request before closing the published service`() = runBlocking {
        val directory = Files.createTempDirectory("delegating-agent-disable-drain").toFile()
        val server = MockWebServer()
        val parentJob = SupervisorJob(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + parentJob)
        var delegating: DelegatingAgentService? = null
        val release = CompletableDeferred<Unit>()
        try {
            server.start()
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .setHeader("Content-Type", "application/json")
                    .body(
                        """{"data":[{"id":"gpt-5.6-luna","object":"model","created":0,"owned_by":"test"}]}""",
                    )
                    .build(),
            )
            val barrier = ModelSwitchBarrier()
            val settingsChangeCoordinator =
                SettingsChangeCoordinator.forTesting(File(directory, "settings.json"), barrier)
            val skillRepository = SkillRepository.forTesting(File(directory, "skills.json"))
            settingsChangeCoordinator.replaceSettingsForTest(
                AppSettings(
                    ai = AISettings(
                        provider = AIProvider.OPENAI,
                        openAiApiKey = "test-key",
                        openAiBaseUrl = server.url("/v1").toString().trimEnd('/'),
                        agentEnabled = true,
                    ),
                ),
            )
            val factory = object : AgentComponent.Factory {
                override fun create(): AgentComponent = TestAgentComponent(
                    scope,
                    settingsChangeCoordinator,
                    skillRepository,
                )
            }
            delegating = DelegatingAgentService(
                factory,
                settingsChangeCoordinator,
                skillRepository,
                barrier,
                scope,
            )
            withTimeout(5.seconds) {
                delegating.availability.first { it.state == AgentAvailabilityState.READY }
            }

            val entered = CompletableDeferred<Unit>()
            val inFlight = async {
                delegating.withReadyService { readyService ->
                    entered.complete(Unit)
                    release.await()
                    val reset = checkNotNull(readyService.resetSession())
                    reset.join()
                    !reset.isCancelled
                }
            }
            withTimeout(5.seconds) { entered.await() }

            settingsChangeCoordinator.replaceSettingsForTest(
                settingsChangeCoordinator.settingsFlow.value.copy(
                    ai = settingsChangeCoordinator.settingsFlow.value.ai!!.copy(agentEnabled = false),
                ),
            )
            withTimeout(5.seconds) {
                delegating.availability.first { it.state == AgentAvailabilityState.DISABLED }
            }
            assertTrue(barrier.isSwitching)

            release.complete(Unit)
            assertTrue(withTimeout(5.seconds) { inFlight.await() })
            withTimeout(5.seconds) { barrier.awaitReady() }
            assertFalse(delegating.isAiFeatureEnabled(settingsChangeCoordinator.settingsFlow.value.ai!!))
        } finally {
            release.complete(Unit)
            delegating?.close()?.join()
            parentJob.cancelAndJoin()
            server.close()
            directory.deleteRecursively()
        }
    }

    private class TestAgentComponent(
        scope: CoroutineScope,
        settingsChangeCoordinator: SettingsChangeCoordinator,
        skillRepository: SkillRepository,
    ) : AgentComponent {
        override val mcpClientService = MCPClientService(scope)
        override val geminiAgentService = GeminiAgentService(
            scope,
            settingsChangeCoordinator,
            skillRepository,
            mcpClientService,
            scheduledTaskService = mockk(),
        )
        override val openAIAgentService = OpenAIAgentService(
            scope,
            settingsChangeCoordinator,
            skillRepository,
            mcpClientService,
            scheduledTaskService = mockk(),
        )
    }
}

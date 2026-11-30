package com.unscientificjszhai.tgp.service.ai.agent

import com.unscientificjszhai.tgp.di.AgentComponent
import com.unscientificjszhai.tgp.models.AIProvider
import com.unscientificjszhai.tgp.models.AISettings
import com.unscientificjszhai.tgp.models.AppSettings
import com.unscientificjszhai.tgp.repository.SkillRepository
import com.unscientificjszhai.tgp.service.SettingsChangeCoordinator
import com.unscientificjszhai.tgp.service.ai.MCPClientService
import com.unscientificjszhai.tgp.service.replaceSettingsForTest
import io.mockk.mockk
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

internal fun chatCompletion(
    message: String = """{"role":"assistant","content":"reply"}""",
    finishReason: String = "stop",
) = MockResponse.Builder().setHeader("Content-Type", "application/json").body(
    """{"id":"completion","object":"chat.completion","created":0,"model":"gpt-5.6-luna","choices":[{"index":0,"finish_reason":"$finishReason","message":$message}]}""",
).build()

internal fun takeChatRequest(server: MockWebServer): JsonObject {
    val request = assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
    assertEquals("/v1/chat/completions", request.url.encodedPath)
    return Json.parseToJsonElement(assertNotNull(request.body).utf8()).jsonObject
}

internal fun withReadyOpenAiAgent(
    fastMode: Boolean = false,
    model: String = "gateway-chat-alias",
    reasoningEffort: String = "none",
    mockOfficialEndpoint: Boolean = false,
    test: suspend SkillRepository.(MockWebServer, SettingsChangeCoordinator, DelegatingAgentService) -> Unit,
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
                """{"data":[{"id":"$model","object":"model","created":0,"owned_by":"test"}]}""",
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
                    selectedModel = model,
                    agentEnabled = true,
                    openAiFastMode = fastMode,
                    openAiReasoningEffort = reasoningEffort,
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
        if (mockOfficialEndpoint) {
            val candidate = components.single().openAIAgentService
            val baseUrlField = OpenAIAgentService::class.java.getDeclaredField("rawBaseUrl").apply { isAccessible = true }
            val transportField = OpenAIAgentService::class.java.getDeclaredField("rawTransport").apply { isAccessible = true }
            val redirectedClient = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "api.openai.com")
                chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
            }.build()
            val oldTransport = transportField.get(candidate) as CancellableOkHttpTransport
            baseUrlField.set(candidate, "https://api.openai.com/v1")
            transportField.set(candidate, CancellableOkHttpTransport(redirectedClient))
            oldTransport.close()
        }
        withTimeout(10.seconds) { skills.test(server, settings, service) }
        assertFalse(barrier.isSwitching)
        assertEquals(1, components.size)
    } finally {
        delegating?.close()?.join()
        parentJob.cancelAndJoin()
        server.close()
        directory.deleteRecursively()
    }
}

internal class TestAgentComponent(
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

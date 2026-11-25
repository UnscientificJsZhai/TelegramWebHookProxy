package com.unscientificjszhai.tgp.service.ai.agent

import com.google.genai.Chat
import com.google.genai.Chats
import com.google.genai.Client
import com.google.genai.types.Candidate
import com.google.genai.types.Content
import com.google.genai.types.FinishReason
import com.google.genai.types.GenerateContentConfig
import com.google.genai.types.GenerateContentResponse
import com.google.genai.types.Part
import com.unscientificjszhai.tgp.models.AIProvider
import com.unscientificjszhai.tgp.models.AISettings
import com.unscientificjszhai.tgp.models.AppSettings
import com.unscientificjszhai.tgp.models.Skill
import com.unscientificjszhai.tgp.repository.SkillRepository
import com.unscientificjszhai.tgp.service.SettingsChangeCoordinator
import com.unscientificjszhai.tgp.service.ai.AgentExecutionDeadlines
import com.unscientificjszhai.tgp.service.ai.MCPClientService
import com.unscientificjszhai.tgp.service.ai.function.LocalFunctionRouter
import com.unscientificjszhai.tgp.service.replaceSettingsForTest
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** 验证无状态 Agent 回合（定时任务）与用户私聊会话之间的历史隔离、并发无锁等待及故障隔离。 */
class StatelessAgentTurnTest {

    @Test
    fun `OpenAI executeStatelessTurn isolates private chat history while keeping global context skills and tools`() {
        verifyHistoryAndToolIsolation(AIProvider.OPENAI)
    }

    @Test
    fun `Gemini executeStatelessTurn isolates private chat history while keeping global context skills and tools`() {
        verifyHistoryAndToolIsolation(AIProvider.GEMINI)
    }

    @Test
    fun `OpenAI executeStatelessTurn does not block concurrent private sendMessage on sessionMutex`() {
        verifyConcurrentPrivateMessageNotBlocked(AIProvider.OPENAI)
    }

    @Test
    fun `Gemini executeStatelessTurn does not block concurrent private sendMessage on sessionMutex`() {
        verifyConcurrentPrivateMessageNotBlocked(AIProvider.GEMINI)
    }

    @Test
    fun `Gemini executeStatelessTurn tool call limit failure does not wipe private chat history`() =
        withInitializedService(AIProvider.GEMINI) { server, service, _ ->
            val capturedBodies = CopyOnWriteArrayList<String>()
            val turnStep = AtomicInteger(0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = request.body?.utf8().orEmpty()
                    capturedBodies += body
                    return when {
                        body.contains("private-after-limit") -> geminiTextResponse("private-reply-after")
                        body.contains("private-before-limit") -> geminiTextResponse("private-reply-before")
                        else -> {
                            turnStep.incrementAndGet()
                            geminiReadSkillCallResponse("call-${turnStep.get()}")
                        }
                    }
                }
            }

            assertEquals("private-reply-before", service.sendMessage("private-before-limit"))
            assertFailsWith<AgentTurnFailedException> {
                service.executeStatelessTurn("runaway-scheduled-task")
            }

            assertEquals("private-reply-after", service.sendMessage("private-after-limit"))
            val lastPrivateRequest = capturedBodies.last()
            assertTrue(lastPrivateRequest.contains("private-before-limit"))
            assertTrue(lastPrivateRequest.contains("private-reply-before"))
            assertFalse(lastPrivateRequest.contains("runaway-scheduled-task"))
        }

    @Test
    fun `Gemini SDK executeStatelessTurn leaves existing chat and savedHistory untouched`() = runBlocking {
        val directory = createTempDirectory("gemini-sdk-stateless-test").toFile()
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        var service: GeminiAgentService? = null
        try {
            val settings = SettingsChangeCoordinator.forTesting(directory.resolve("settings.json"), ModelSwitchBarrier())
            settings.replaceSettingsForTest(
                AppSettings(
                    ai = AISettings(
                        provider = AIProvider.GEMINI,
                        geminiApiKey = "test-key",
                        globalContext = "SDK_GLOBAL_CONTEXT",
                        agentEnabled = true,
                    ),
                ),
            )
            val skills = SkillRepository.forTesting(directory.resolve("skills.json"))
            val gemini = GeminiAgentService(scope, settings, skills, MCPClientService(scope), scheduledTaskService = mockk())
            service = gemini

            val existingChat = mockk<Chat>()
            val existingHistory = listOf(
                Content.builder().role("user").parts(listOf(Part.fromText("saved-private-question"))).build(),
                Content.builder().role("model").parts(listOf(Part.fromText("saved-private-answer"))).build(),
            )
            val sentHistories = CopyOnWriteArrayList<List<Content>>()
            val statelessChat = mockk<Chat>()
            every { statelessChat.sendMessage(any<List<Content>>()) } answers {
                @Suppress("UNCHECKED_CAST")
                sentHistories += firstArg<List<Content>>().toList()
                GenerateContentResponse.builder().candidates(
                    Candidate.builder()
                        .finishReason(FinishReason(FinishReason.Known.STOP))
                        .content(Content.builder().role("model").parts(listOf(Part.fromText("sdk-stateless-reply"))).build())
                        .build(),
                ).build()
            }
            val chats = mockk<Chats>()
            every { chats.create(any<String>(), any<GenerateContentConfig>()) } returns statelessChat

            val client = Client.builder().apiKey("test-key").build()
            Client::class.java.getDeclaredField("chats").apply { isAccessible = true }.set(client, chats)
            GeminiAgentService::class.java.getDeclaredField("client").apply { isAccessible = true }.set(gemini, client)
            GeminiAgentService::class.java.getDeclaredField("chat").apply { isAccessible = true }.set(gemini, existingChat)
            GeminiAgentService::class.java.getDeclaredField("savedHistory").apply { isAccessible = true }
                .set(gemini, existingHistory)
            GeminiAgentService::class.java.getDeclaredField("chatFunctionRouteSnapshot").apply { isAccessible = true }
                .set(gemini, LocalFunctionRouter(emptyList()).refresh())

            assertEquals("sdk-stateless-reply", gemini.executeStatelessTurn("sdk-scheduled-prompt"))

            assertEquals(1, sentHistories.size)
            assertFalse(sentHistories.single().toString().contains("saved-private-question"))
            assertTrue(sentHistories.single().toString().contains("sdk-scheduled-prompt"))
            assertSame(
                existingChat,
                GeminiAgentService::class.java.getDeclaredField("chat").apply { isAccessible = true }.get(gemini),
            )
            assertEquals(
                existingHistory,
                GeminiAgentService::class.java.getDeclaredField("savedHistory").apply { isAccessible = true }.get(gemini),
            )
        } finally {
            service?.close()?.join()
            scope.coroutineContext[Job]?.cancelAndJoin()
            directory.deleteRecursively()
        }
    }

    private fun verifyHistoryAndToolIsolation(provider: AIProvider) =
        withInitializedService(provider) { server, service, _ ->
            val requestsByPhase = CopyOnWriteArrayList<String>()
            val statelessCallCount = AtomicInteger(0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = request.body?.utf8().orEmpty()
                    requestsByPhase += body
                    return when {
                        body.contains("private-question-1") && !body.contains("private-question-2") ->
                            providerTextResponse(provider, "private-answer-1")

                        body.contains("scheduled-check-task") -> {
                            if (statelessCallCount.incrementAndGet() == 1) {
                                providerReadSkillCallResponse(provider)
                            } else {
                                providerTextResponse(provider, "scheduled-task-done")
                            }
                        }

                        body.contains("private-question-2") ->
                            providerTextResponse(provider, "private-answer-2")

                        else -> error("Unexpected request body: $body")
                    }
                }
            }

            assertEquals("private-answer-1", service.sendMessage("private-question-1"))
            assertEquals("scheduled-task-done", service.executeStatelessTurn("scheduled-check-task"))
            assertEquals("private-answer-2", service.sendMessage("private-question-2"))

            assertEquals(4, requestsByPhase.size)
            val statelessFirstRequest = requestsByPhase[1]
            val statelessSecondRequest = requestsByPhase[2]
            val secondPrivateRequest = requestsByPhase[3]

            // 无状态回合包含全局上下文与已批准技能提示，成功回传了 read_skill 内容，且不含私聊历史
            assertTrue(statelessFirstRequest.contains("GLOBAL_CANARY_CONTEXT"))
            assertTrue(statelessFirstRequest.contains("OPS_SKILL_DESCRIPTION"))
            assertFalse(statelessFirstRequest.contains("private-question-1"))
            assertFalse(statelessFirstRequest.contains("private-answer-1"))
            assertTrue(statelessSecondRequest.contains("OPS_SKILL_BODY_CONTENT"))

            // 后续私聊完整保留首轮对话，且不含任何无状态定时任务内容
            assertTrue(secondPrivateRequest.contains("private-question-1"))
            assertTrue(secondPrivateRequest.contains("private-answer-1"))
            assertFalse(secondPrivateRequest.contains("scheduled-check-task"))
            assertFalse(secondPrivateRequest.contains("scheduled-task-done"))
            assertFalse(secondPrivateRequest.contains("OPS_SKILL_BODY_CONTENT"))
        }

    private fun verifyConcurrentPrivateMessageNotBlocked(provider: AIProvider) =
        withInitializedService(provider) { server, service, scope ->
            val statelessEntered = CompletableDeferred<Unit>()
            val releaseStateless = CompletableDeferred<Unit>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = request.body?.utf8().orEmpty()
                    return if (body.contains("slow-scheduled-task")) {
                        statelessEntered.complete(Unit)
                        runBlocking { releaseStateless.await() }
                        providerTextResponse(provider, "slow-scheduled-reply")
                    } else {
                        providerTextResponse(provider, "fast-private-reply")
                    }
                }
            }

            val statelessDeferred = scope.async { service.executeStatelessTurn("slow-scheduled-task") }
            try {
                withTimeout(5.seconds) { statelessEntered.await() }
                val privateReply = withTimeout(3.seconds) {
                    service.sendMessage("urgent-private-message")
                }
                assertEquals("fast-private-reply", privateReply)
                assertFalse(statelessDeferred.isCompleted)

                releaseStateless.complete(Unit)
                assertEquals("slow-scheduled-reply", withTimeout(5.seconds) { statelessDeferred.await() })
            } finally {
                releaseStateless.complete(Unit)
                statelessDeferred.cancel()
            }
        }

    private fun withInitializedService(
        provider: AIProvider,
        block: suspend (MockWebServer, AgentService, CoroutineScope) -> Unit,
    ) = runBlocking {
        val directory = createTempDirectory("stateless-agent-turn-test").toFile()
        val server = MockWebServer()
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        var service: AgentService? = null
        try {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (provider) {
                    AIProvider.OPENAI -> jsonResponse("""{"data":[{"id":"test-model","object":"model","created":1,"owned_by":"test"}]}""")
                    AIProvider.GEMINI -> jsonResponse("""{"models":[{"name":"models/test-model","supportedGenerationMethods":["generateContent"]}]}""")
                }
            }
            server.start()
            val settings = SettingsChangeCoordinator.forTesting(directory.resolve("settings.json"), ModelSwitchBarrier())
            settings.replaceSettingsForTest(
                AppSettings(
                    ai = AISettings(
                        provider = provider,
                        openAiApiKey = "test-key",
                        openAiBaseUrl = server.url("/v1").toString().trimEnd('/'),
                        geminiApiKey = "test-key",
                        selectedModel = "test-model",
                        globalContext = "GLOBAL_CANARY_CONTEXT",
                        agentEnabled = true,
                    ),
                ),
            )
            val skills = SkillRepository.forTesting(directory.resolve("skills.json"))
            val savedSkill = skills.saveSkill(
                Skill(
                    id = "ops-skill",
                    description = "OPS_SKILL_DESCRIPTION",
                    content = "OPS_SKILL_BODY_CONTENT",
                ),
            )
            skills.approveSkill(savedSkill.id, savedSkill.revision)

            val mcp = MCPClientService(scope)
            val candidate: AgentService = when (provider) {
                AIProvider.OPENAI -> OpenAIAgentService(scope, settings, skills, mcp, scheduledTaskService = mockk())
                AIProvider.GEMINI -> GeminiAgentService(
                    scope,
                    settings,
                    skills,
                    mcp,
                    AgentExecutionDeadlines(),
                    mockk(),
                    baseUrlOverrideForTesting = server.url("/v1beta").toString().trimEnd('/'),
                )
            }
            service = candidate
            assertIs<AgentInitializationResult.Ready>(candidate.initializeForPublication())
            block(server, candidate, scope)
        } finally {
            service?.close()?.join()
            scope.coroutineContext[Job]?.cancelAndJoin()
            server.close()
            directory.deleteRecursively()
        }
    }

    private fun providerTextResponse(provider: AIProvider, text: String): MockResponse = when (provider) {
        AIProvider.OPENAI -> jsonResponse(
            """{"id":"c-1","object":"chat.completion","created":1,"model":"test-model","choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"$text"}}]}""",
        )

        AIProvider.GEMINI -> geminiTextResponse(text)
    }

    private fun providerReadSkillCallResponse(provider: AIProvider): MockResponse {
        val argumentsJson = """{"id":"ops-skill"}"""
        return when (provider) {
            AIProvider.OPENAI -> {
                val escapedArgs = argumentsJson.replace("\"", "\\\"")
                jsonResponse(
                    """{"id":"c-tool","object":"chat.completion","created":1,"model":"test-model","choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"call-skill-1","type":"function","function":{"name":"read_skill","arguments":"$escapedArgs"}}]}}]}""",
                )
            }

            AIProvider.GEMINI -> geminiReadSkillCallResponse("call-skill-1")
        }
    }

    private fun geminiTextResponse(text: String): MockResponse = jsonResponse(
        """{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"text":"$text"}]}}]}""",
    )

    private fun geminiReadSkillCallResponse(callId: String): MockResponse =
        jsonResponse(
            """{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"functionCall":{"id":"$callId","name":"read_skill","args":{"id":"ops-skill"}}}]}}]}""",
        )

    private fun jsonResponse(body: String): MockResponse = MockResponse.Builder()
        .code(200)
        .setHeader("Content-Type", "application/json")
        .body(body)
        .build()
}

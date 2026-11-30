package com.unscientificjszhai.tgp.service.ai.agent

import com.openai.client.OpenAIClient
import com.openai.core.jsonMapper
import com.openai.models.ChatModel
import com.openai.models.ReasoningEffort
import com.openai.models.chat.completions.*
import com.openai.models.models.Model
import com.unscientificjszhai.tgp.di.AgentScope
import com.unscientificjszhai.tgp.models.*
import com.unscientificjszhai.tgp.repository.SkillRepository
import com.unscientificjszhai.tgp.service.SettingsChangeCoordinator
import com.unscientificjszhai.tgp.service.SocksProxyAuthentication
import com.unscientificjszhai.tgp.service.ai.AgentExecutionDeadlines
import com.unscientificjszhai.tgp.service.ai.MAX_MCP_TOOL_ARGUMENT_BYTES
import com.unscientificjszhai.tgp.service.ai.MCPClientService
import com.unscientificjszhai.tgp.service.ai.ScheduledTaskService
import com.unscientificjszhai.tgp.service.ai.function.*
import com.unscientificjszhai.tgp.service.ai.function.LocalFunctionProvider.Companion.toMap
import com.unscientificjszhai.tgp.service.configureHttpProxyBasicAuthentication
import com.unscientificjszhai.tgp.utils.JsonStructureLimits
import com.unscientificjszhai.tgp.utils.SafeLogging
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.*
import javax.inject.Inject
import kotlin.jvm.optionals.getOrNull

/**
 * 基于 OpenAI API 维护对话会话并执行模型工具调用的 AI 代理服务。
 *
 * 构造器只恢复本地模型选择；[initializeForPublication] 才根据当前设置创建 OpenAI 兼容协议的原生可取消
 * HTTP 传输、同步 MCP 工具和技能提示词并发现模型。调用 [close] 返回的任务完成后，服务持有的 HTTP
 * 传输、HTTP 工具客户端与 MCP 连接均已释放。
 *
 * @param parentScope 服务任务所属的父协程作用域。
 * @param settingsChangeCoordinator 提供 OpenAI、MCP 和代理设置快照及条件写入。
 * @param skillRepository 提供会话系统提示词所需技能摘要的仓库。
 * @param mcpClientService 管理会话可调用的 MCP 工具连接。
 * @param scheduledTaskService 提供定时任务 CRUD 和持久化；不包含 worker 或 Agent 依赖。
 * @param deadlines 限制候选初始化与其 MCP 批次的总体执行时间。
 */
@AgentScope
class OpenAIAgentService @Inject internal constructor(
    parentScope: CoroutineScope,
    private val settingsChangeCoordinator: SettingsChangeCoordinator,
    private val skillRepository: SkillRepository,
    private val mcpClientService: MCPClientService,
    private val deadlines: AgentExecutionDeadlines = AgentExecutionDeadlines(),
    scheduledTaskService: ScheduledTaskService,
    private val socksProxyAuthentication: SocksProxyAuthentication = SocksProxyAuthentication.noOp,
) : ProviderAgentService() {
    private companion object {
        const val DEFAULT_MODEL = "gpt-5.6-luna"
        val FALLBACK_MODELS = listOf(DEFAULT_MODEL, ChatModel.GPT_4O.toString())
    }

    private val logger = LoggerFactory.getLogger(OpenAIAgentService::class.java)
    private val serviceJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + Dispatchers.IO + serviceJob)
    private val closingScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val lifecycleLock = Any()

    @Volatile
    private var closed = false
    private var closeJob: Job? = null
    private var closeCompletion: CompletableDeferred<Unit>? = null

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val httpCallingFunctionProvider = HttpCallingFunctionProvider(settingsChangeCoordinator)
    private var localFunctionProviders = listOf(
        httpCallingFunctionProvider,
        McpFunctionProvider(mcpClientService),
        ScheduleTaskFunctionProvider(scheduledTaskService, settingsChangeCoordinator),
        SkillFunctionProvider(skillRepository),
    )
    private var localFunctionRouter = LocalFunctionRouter(localFunctionProviders)

    @Volatile
    private var client: OpenAIClient? = null

    /** 生产 API 请求使用的原生可取消传输；SDK 客户端仅保留给未配置传输的旧会话兼容路径。 */
    @Volatile
    private var rawTransport: CancellableOkHttpTransport? = null
    private var proxyAuthenticationLease: SocksProxyAuthentication.Lease? = null
    private var rawBaseUrl: String? = null
    private var rawApiKey: String? = null
    private val history = mutableListOf<ChatCompletionMessageParam>()

    /** 串行化完整对话与会话重置，避免历史记录交错。 */
    private val sessionMutex = Mutex()

    /** 串行化 MCP 连接，确保新连接不会与旧连接并行执行。 */
    private val mcpConnectionMutex = Mutex()
    private val mcpConnectionStateLock = Any()
    private var mcpConnectionGeneration = 0L
    private var currentMcpConnectionJob: Job? = null
    private val modelUpdateMutex = Mutex()
    private val modelStateLock = Any()

    /** 等待会话锁的最新模型选择；只有对应版本的任务可以提交它。 */
    private var desiredModel = DEFAULT_MODEL
    private var modelSelectionVersion = 0L
    private var configuredApiKey: String? = null
    private var configuredBaseUrl: String? = null
    private var configuredProxy: ProxySettings? = null

    /**
     * 获取当前会话实际使用的 OpenAI 模型名称。
     */
    @Volatile
    override var currentModel: String = DEFAULT_MODEL
        private set

    /**
     * 获取当前可供选择的 OpenAI 模型名称列表。
     *
     * 列表由 [updateModel] 刷新，初始值包含内置回退模型。
     */
    @Volatile
    override var availableModels: List<String> = listOf(
        DEFAULT_MODEL,
        ChatModel.GPT_4O.toString(),
        ChatModel.GPT_4O_MINI.toString()
    )
        private set

    /**
     * 判断给定设置是否启用了 OpenAI 代理。
     *
     * @param aiSettings 要检查的 AI 设置。
     * @return 已启用代理且 OpenAI API 密钥非空时返回 `true`，否则返回 `false`。
     */
    override fun isAiFeatureEnabled(aiSettings: AISettings): Boolean =
        aiSettings.agentEnabled && aiSettings.openAiApiKey.isNotBlank()

    init {
        val aiSettings = settingsChangeCoordinator.settingsFlow.value.ai
        if (aiSettings?.provider == AIProvider.OPENAI) {
            restoreSelectedModel(aiSettings.selectedModel)
        }
    }

    /** 创建 OpenAI 兼容服务的原生客户端，并支持 HTTP Basic 代理认证与 SOCKS 代理路由。 */
    private fun createOpenAIHttpClient(
        proxySettings: ProxySettings?, authenticationLease: SocksProxyAuthentication.Lease,
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .callTimeout(Duration.ofMinutes(9))
            .readTimeout(Duration.ofMinutes(9))
        if (proxySettings != null) {
            val type = when (proxySettings.type) {
                ProxyType.HTTP -> Proxy.Type.HTTP
                ProxyType.SOCKS -> Proxy.Type.SOCKS
            }
            builder.proxy(Proxy(type, InetSocketAddress(proxySettings.host, proxySettings.port)))
            builder.configureHttpProxyBasicAuthentication(proxySettings)
            socksProxyAuthentication.configureClient(builder, authenticationLease)
        } else {
            builder.proxy(Proxy.NO_PROXY)
        }
        return builder.build()
    }

    /** 显式建立首轮 OpenAI 会话、MCP 工具快照和模型列表。 */
    override suspend fun performPublicationInitialization() {
        withTimeout(deadlines.candidateInitialization) {
            val settings = settingsChangeCoordinator.settingsFlow.value
            val aiSettings = settings.ai
                ?.takeIf { it.provider == AIProvider.OPENAI && isAiFeatureEnabled(it) }
                ?: throw IllegalArgumentException("OpenAI agent configuration is incomplete.")
            check(!closed) { "OpenAI agent is closed." }

            configuredApiKey = aiSettings.openAiApiKey
            configuredBaseUrl = aiSettings.openAiBaseUrl
            configuredProxy = settings.proxy
            rawApiKey = aiSettings.openAiApiKey
            rawBaseUrl = openAiBaseUrlForRequests(aiSettings.openAiBaseUrl)
            val authenticationLease = socksProxyAuthentication.retain(settings.proxy)
            val transport = try {
                CancellableOkHttpTransport(createOpenAIHttpClient(settings.proxy, authenticationLease))
            } catch (failure: Throwable) {
                authenticationLease.close()
                throw failure
            }
            val installed = synchronized(lifecycleLock) {
                if (closed) false else {
                    proxyAuthenticationLease = authenticationLease
                    rawTransport = transport
                    true
                }
            }
            if (!installed) {
                authenticationLease.use { transport.close() }
                error("OpenAI agent is closed.")
            }

            awaitPublicationJob(resetSession())
            val snapshot = updateModelOrThrow()
                ?: throw AgentInvalidResponseException()
            if (snapshot.availableModels.isEmpty()) throw AgentEmptyModelListException()
            if (snapshot.currentModel !in snapshot.availableModels) throw AgentInvalidResponseException()
            logger.debug("OpenAI candidate completed publication initialization.")
        }
    }

    /**
     * 切换当前会话使用的 OpenAI 模型。
     *
     * 模型切换会异步重置会话；只有仍代表最新模型选择的任务可以提交切换结果。
     *
     * @param modelName 要切换到的模型名称，必须存在于 [availableModels]。
     * @return 已开始切换时返回重置会话的任务；模型未改变或服务已关闭时返回 `null`。
     * @throws IllegalArgumentException 当 [modelName] 不在 [availableModels] 中时抛出。
     */
    override fun switchModel(modelName: String): Job? {
        val selectionVersion = synchronized(modelStateLock) {
            if (closed) {
                return null
            }
            if (modelName !in availableModels) {
                throw IllegalArgumentException("Unsupported model: $modelName")
            }
            if (desiredModel == modelName) {
                return null
            }
            desiredModel = modelName
            ++modelSelectionVersion
        }
        return launchSessionJob {
            val canReset = synchronized(modelStateLock) {
                if (!closed && modelSelectionVersion == selectionVersion && currentModel != desiredModel) {
                    currentModel = desiredModel
                    true
                } else {
                    false
                }
            }
            if (canReset) resetSessionLocked() else null
        }
    }

    /**
     * 从 OpenAI API 刷新可用模型列表。
     *
     * 若当前选择的模型不再可用，会选择内置回退模型并重置会话；刷新失败不会修改当前模型列表。
     *
     * @return 刷新成功后的模型快照；HTTP 传输不可用、服务已关闭或刷新结果过期时返回 `null`。
     */
    override suspend fun updateModel(): ModelSnapshot? = try {
        updateModelOrThrow()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.debug("OpenAI model update failed; category={}", SafeLogging.failureCategory(e).wireName)
        null
    }

    /** 与公开刷新共享实现，但保留初始化恢复分类所需的真实异常。 */
    private suspend fun updateModelOrThrow(): ModelSnapshot? = modelUpdateMutex.withLock update@{
        if (closed) {
            return@update null
        }
        val selectionVersion = synchronized(modelStateLock) { modelSelectionVersion }
        val models = try {
            when (val currentTransport = rawTransport) {
                null -> {
                    val currentClient = client ?: return@update null
                    withContext(Dispatchers.IO) {
                        currentClient.models().list().data()
                    }
                }

                else -> listRawOpenAIModels(currentTransport)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: AgentUpstreamHttpException) {
            throw e
        } catch (e: UpstreamResponseTooLargeException) {
            throw e
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw AgentInvalidResponseException(e)
        }
        val refreshedModels = models.map { it.id() }
        if (refreshedModels.any(String::isBlank)) throw AgentInvalidResponseException()
        if (refreshedModels.isEmpty()) throw AgentEmptyModelListException()
        val refreshResult = sessionMutex.withLock {
            val (snapshot, fallbackModelChanged, invalidModel) = synchronized(modelStateLock) {
                if (closed || modelSelectionVersion != selectionVersion) {
                    return@update null
                }
                availableModels = refreshedModels
                val invalidDesiredModel = desiredModel.takeUnless { it in availableModels }
                var modelChanged = false
                val fallbackModel = invalidDesiredModel?.let { preferredModel(availableModels) }
                fallbackModel?.let { preferredModel ->
                    desiredModel = preferredModel
                    modelSelectionVersion++
                    if (currentModel !in availableModels) {
                        currentModel = preferredModel
                        modelChanged = true
                    }
                }
                Triple(ModelSnapshot(currentModel, availableModels), modelChanged, invalidDesiredModel)
            }
            Triple(snapshot, if (fallbackModelChanged) resetSessionLocked() else null, invalidModel)
        }
        refreshResult.second?.let { awaitPublicationJob(it) }
        refreshResult.third?.let(::clearPersistedSelectedModel)
        refreshResult.first
    }

    /**
     * 异步重置当前会话并重新应用系统提示词、技能与 MCP 工具。
     *
     * @return 已开始重置时返回对应任务；服务已关闭时返回 `null`。
     */
    override fun resetSession(): Job? = if (closed) null else launchSessionJob(::resetSessionLocked)

    /**
     * 在会话锁内完成状态更新，并在任务取消时清理同级的 MCP 连接任务。
     */
    private fun launchSessionJob(action: () -> Job?): Job? {
        if (closed) {
            return null
        }
        return scope.launch(
            CoroutineExceptionHandler { _, error ->
                logger.debug("OpenAI session reset failed; category={}", SafeLogging.failureCategory(error).wireName)
            },
            start = CoroutineStart.UNDISPATCHED,
        ) {
            var mcpConnectionJob: Job? = null
            try {
                mcpConnectionJob = sessionMutex.withLock {
                    if (closed) null else action()
                }
                awaitMcpConnectionJob(mcpConnectionJob)
                if (mcpConnectionJob?.isCancelled == true) {
                    throw CancellationException("MCP connection did not complete")
                }
                if (!closed && mcpConnectionJob?.isCancelled == false) {
                    functionRouter().refresh()
                }
            } finally {
                withContext(NonCancellable) {
                    mcpConnectionJob?.takeIf { !it.isCompleted }?.cancelAndJoin()
                }
            }
        }
    }

    /**
     * 等待 MCP 连接结束；调用方被取消时同时取消并等待该连接任务。
     */
    private suspend fun awaitMcpConnectionJob(mcpConnectionJob: Job?) {
        try {
            mcpConnectionJob?.join()
        } finally {
            withContext(NonCancellable) {
                mcpConnectionJob?.takeIf { !it.isCompleted }?.cancelAndJoin()
            }
        }
    }

    /**
     * 重置当前会话的历史记录。调用方必须已持有 [sessionMutex]。
     */
    private fun resetSessionLocked(): Job? {
        if (closed) {
            return null
        }
        history.clear()
        val aiSettings = settingsChangeCoordinator.settingsFlow.value.ai
        val mcpConnectionJob = aiSettings?.let { startMcpConnection(it.mcpServers) }
            ?: run {
                cancelCurrentMcpConnection()
                return null
            }

        val systemMessage = buildOpenAiSystemMessage(aiSettings.globalContext)
        if (systemMessage != null) {
            history.add(systemMessage)
        }
        logger.info("OpenAI session reset with model: $currentModel")
        return mcpConnectionJob
    }

    private fun buildOpenAiSystemMessage(globalContext: String): ChatCompletionMessageParam? {
        val skills = skillRepository.getApprovedSkillSummaries()
        val skillPrompt = getSkillPrompt(skills)
        val systemPrompt = withTelegramRichReplyGuidance(globalContext + "\n\n" + skillPrompt).trim()
        if (systemPrompt.isBlank()) {
            return null
        }
        return ChatCompletionMessageParam.ofSystem(
            ChatCompletionSystemMessageParam.builder()
                .content(systemPrompt)
                .build()
        )
    }

    /**
     * 创建最新的 MCP 连接任务。调用方无需等待该任务，任务会自行取消并等待前一连接。
     */
    private fun startMcpConnection(configs: List<MCPServerConfig>): Job {
        var generation = 0L
        var previousConnectionJob: Job? = null
        lateinit var connectionJob: Job
        connectionJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                previousConnectionJob?.cancelAndJoin()
                mcpConnectionMutex.withLock {
                    if (closed || !isCurrentMcpConnection(generation)) {
                        return@withLock
                    }
                    currentCoroutineContext().ensureActive()
                    mcpClientService.connect(configs)
                }
            } finally {
                synchronized(mcpConnectionStateLock) {
                    if (mcpConnectionGeneration == generation && currentMcpConnectionJob === connectionJob) {
                        currentMcpConnectionJob = null
                    }
                }
            }
        }
        synchronized(mcpConnectionStateLock) {
            generation = ++mcpConnectionGeneration
            previousConnectionJob = currentMcpConnectionJob
            currentMcpConnectionJob = connectionJob
            previousConnectionJob?.cancel()
        }
        connectionJob.start()
        return connectionJob
    }

    private fun isCurrentMcpConnection(generation: Long): Boolean = synchronized(mcpConnectionStateLock) {
        mcpConnectionGeneration == generation
    }

    private fun cancelCurrentMcpConnection() {
        synchronized(mcpConnectionStateLock) {
            mcpConnectionGeneration++
            currentMcpConnectionJob?.cancel()
            currentMcpConnectionJob = null
        }
    }

    /**
     * 向当前会话发送文本和媒体数据，并返回模型最终回复。
     *
     * 语音先上传转写，再将转写文本、配文和图像交给聊天模型。聊天请求不包含音频。
     * 只有最终成功时才提交整个回合的历史；转写或聊天失败均不会重试本轮工具。
     */
    override suspend fun sendMessage(text: String?, mediaData: List<MediaData>): String = sessionMutex.withLock {
        check(!closed) { "OpenAI client is closed." }
        val currentClient = client
        val currentTransport = rawTransport
        check(currentClient != null || currentTransport != null) { "OpenAI client is not initialized." }
        val turn = currentCoroutineContext()[AgentToolExecutionContext]
        val aiSettings = settingsChangeCoordinator.settingsFlow.value.ai
        val fastMode = turn?.openAiFastMode ?: (aiSettings?.openAiFastMode == true)
        val reasoningEffort = turn?.openAiReasoningEffort ?: aiSettings?.openAiReasoningEffort
            ?: DEFAULT_OPENAI_REASONING_EFFORT
        val transcriptionModel = turn?.openAiTranscriptionModel ?: aiSettings?.openAiTranscriptionModel
            ?: DEFAULT_OPENAI_TRANSCRIPTION_MODEL
        val contentParts = mutableListOf<ChatCompletionContentPart>()
        val audioInputs = mutableListOf<Pair<OpenAIAudioFormat, ByteArray>>()
        checkMessageTextSize(text)
        var mediaBytes = 0
        for ((data, mimeType) in mediaData) {
            val normalized = mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)
            val audioFormat = OpenAIAudioFormat.fromMime(normalized)
            if (audioFormat != null) {
                if (data.size > MAX_AUDIO_TRANSCRIPTION_BYTES) throw AudioTranscriptionTooLargeException()
                mediaBytes = reserveInlineMedia(mediaBytes, data.size)
                audioInputs.add(audioFormat to data)
            } else if (normalized.startsWith("image/")) {
                mediaBytes = reserveInlineMedia(mediaBytes, data.size)
                val url = "data:$normalized;base64,${Base64.getEncoder().encodeToString(data)}"
                contentParts.add(ChatCompletionContentPart.ofImageUrl(
                    ChatCompletionContentPartImage.builder()
                        .imageUrl(ChatCompletionContentPartImage.ImageUrl.builder().url(url).build()).build(),
                ))
            } else if (normalized.startsWith("audio/")) {
                logger.warn("Skipping unsupported audio MIME type.")
            }
        }
        if (contentParts.isEmpty() && audioInputs.isEmpty() && text.isNullOrBlank()) return@withLock ""

        try {
            val transcripts = audioInputs.map { (format, bytes) -> transcribeAudioLocked(bytes, format, transcriptionModel) }
            val userText = (listOfNotNull(text?.takeIf(String::isNotBlank)) + transcripts).joinToString("\n\n")
            checkMessageTextSize(userText)
            if (userText.isNotBlank()) contentParts.add(0, openAITextPart(userText))
            val routes = functionRouter().refresh()
            val candidate = prepareOpenAiCandidate(contentParts)
            val reply = performChatTurn(
                modelName = currentModel,
                client = currentClient,
                transport = currentTransport,
                tentativeHistory = candidate,
                fastMode = fastMode,
                reasoningEffort = reasoningEffort,
                functionRouteSnapshot = routes,
            )
            currentCoroutineContext().ensureActive()
            history.clear()
            history.addAll(candidate)
            reply
        } catch (e: CancellationException) {
            throw e
        } catch (e: AudioTranscriptionFailedException) {
            throw e
        } catch (e: AgentTurnFailedException) {
            throw e
        } catch (e: Exception) {
            logger.error("OpenAI message processing failed; category={}", SafeLogging.failureCategory(e).wireName)
            throw AgentTurnFailedException("OpenAI 代理回合未完成。", e)
        }
    }

    private data class StatelessOpenAiTurnSnapshot(
        val modelName: String,
        val client: OpenAIClient?,
        val transport: CancellableOkHttpTransport?,
        val tentativeHistory: MutableList<ChatCompletionMessageParam>,
        val fastMode: Boolean,
        val reasoningEffort: String,
        val routes: LocalFunctionRouteSnapshot,
    )

    override suspend fun executeStatelessTurn(prompt: String): String {
        checkMessageTextSize(prompt)
        val snapshot = sessionMutex.withLock {
            check(!closed) { "OpenAI client is closed." }
            val currentClient = client
            val currentTransport = rawTransport
            check(currentClient != null || currentTransport != null) { "OpenAI client is not initialized." }
            if (prompt.isBlank()) return@withLock null
            val turn = currentCoroutineContext()[AgentToolExecutionContext]
            val aiSettings = settingsChangeCoordinator.settingsFlow.value.ai
            val fastMode = turn?.openAiFastMode ?: (aiSettings?.openAiFastMode == true)
            val reasoningEffort = turn?.openAiReasoningEffort ?: aiSettings?.openAiReasoningEffort
                ?: DEFAULT_OPENAI_REASONING_EFFORT
            val routes = functionRouter().refresh()
            val candidate = mutableListOf<ChatCompletionMessageParam>()
            buildOpenAiSystemMessage(aiSettings?.globalContext.orEmpty())?.let(candidate::add)
            candidate.add(
                ChatCompletionMessageParam.ofUser(
                    ChatCompletionUserMessageParam.builder()
                        .contentOfArrayOfContentParts(listOf(openAITextPart(prompt)))
                        .build(),
                ),
            )
            normalizeOpenAiCandidate(candidate, currentOpenAiTurnStart(candidate))
            StatelessOpenAiTurnSnapshot(
                modelName = currentModel,
                client = currentClient,
                transport = currentTransport,
                tentativeHistory = candidate,
                fastMode = fastMode,
                reasoningEffort = reasoningEffort,
                routes = routes,
            )
        } ?: return ""

        return try {
            val reply = performChatTurn(
                modelName = snapshot.modelName,
                client = snapshot.client,
                transport = snapshot.transport,
                tentativeHistory = snapshot.tentativeHistory,
                fastMode = snapshot.fastMode,
                reasoningEffort = snapshot.reasoningEffort,
                functionRouteSnapshot = snapshot.routes,
            )
            currentCoroutineContext().ensureActive()
            reply
        } catch (e: CancellationException) {
            throw e
        } catch (e: AgentTurnFailedException) {
            throw e
        } catch (e: Exception) {
            logger.error("OpenAI stateless turn failed; category={}", SafeLogging.failureCategory(e).wireName)
            throw AgentTurnFailedException("OpenAI 代理回合未完成。", e)
        }
    }

    /** 上传本条原始音频进行转写，复用同一网关、认证和可取消的传输。 */
    private suspend fun transcribeAudioLocked(data: ByteArray, format: OpenAIAudioFormat, model: String): String {
        val transport = rawTransport ?: throw AudioTranscriptionFailedException()
        return try {
            val requestBody = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", model)
                .addFormDataPart(
                    "file",
                    "telegram-voice.${format.extension}",
                    data.toRequestBody(format.mimeType.toMediaType()),
                )
                .build()
            val response = transport.execute(
                rawOpenAIRequestBuilder("audio/transcriptions")
                    .post(requestBody)
                    .build(),
            )
            if (response.statusCode !in 200..299) {
                logger.warn("OpenAI transcription request failed with HTTP {}.", response.statusCode)
                throw AudioTranscriptionFailedException()
            }
            val text = (JsonStructureLimits.parseToJsonElement(json, response.body) as? JsonObject)
                ?.get("text")
                ?.let { it as? JsonPrimitive }
                ?.takeIf(JsonPrimitive::isString)
                ?.content
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?: throw AudioTranscriptionFailedException()
            text
        } catch (e: CancellationException) {
            throw e
        } catch (e: AudioTranscriptionFailedException) {
            throw e
        } catch (e: Exception) {
            throw AudioTranscriptionFailedException()
        }
    }

    private fun checkMessageTextSize(text: String?) {
        require((text ?: "").toByteArray(StandardCharsets.UTF_8).size <= MAX_AGENT_TEXT_BYTES) {
            "消息文本超过本地上下文限制。"
        }
    }

    private fun reserveInlineMedia(current: Int, size: Int): Int {
        if (size !in 0..MAX_AGENT_INLINE_MEDIA_BYTES || current > MAX_AGENT_INLINE_MEDIA_BYTES - size) {
            throw AgentTurnFailedException("内联媒体超过本地上下文限制。")
        }
        return current + size
    }

    /** 在候选副本上保留连续系统前缀，并为新的完整回合预留空间。 */
    private fun prepareOpenAiCandidate(
        parts: List<ChatCompletionContentPart>,
    ): MutableList<ChatCompletionMessageParam> {
        val candidate = history.toMutableList()
        normalizeOpenAiCandidate(
            candidate,
            currentTurnStart = null,
            maxEntries = MAX_AGENT_HISTORY_ENTRIES - 1,
            maxBytes = MAX_AGENT_HISTORY_BYTES - MAX_AGENT_TURN_RESERVATION_BYTES,
        )
        candidate.add(ChatCompletionMessageParam.ofUser(
            ChatCompletionUserMessageParam.builder().contentOfArrayOfContentParts(parts).build(),
        ))
        normalizeOpenAiCandidate(candidate, currentOpenAiTurnStart(candidate))
        return candidate
    }

    /** 将超出预算的最早完整回合整体删除，绝不留下工具调用或工具结果的孤立片段。 */
    private fun normalizeOpenAiCandidate(
        candidate: MutableList<ChatCompletionMessageParam>,
        currentTurnStart: Int?,
        maxEntries: Int = MAX_AGENT_HISTORY_ENTRIES,
        maxBytes: Int = MAX_AGENT_HISTORY_BYTES,
        historyBytes: (List<ChatCompletionMessageParam>) -> Int = ::openAiHistoryBytes,
    ) {
        while (candidate.size > maxEntries || historyBytes(candidate) > maxBytes) {
            val protectedTurnStart = currentTurnStart?.let { currentOpenAiTurnStart(candidate) }
            val firstHistoricalTurn = candidate.indexOfFirst(ChatCompletionMessageParam::isUser)
            if (firstHistoricalTurn < 0 ||
                (protectedTurnStart != null && firstHistoricalTurn >= protectedTurnStart)
            ) {
                throw AgentTurnFailedException("AI 会话历史超过资源上限。")
            }
            val turnEnd = candidate.subList(firstHistoricalTurn + 1, candidate.size)
                .indexOfFirst(ChatCompletionMessageParam::isUser)
                .takeIf { it >= 0 }
                ?.plus(firstHistoricalTurn + 1)
                ?: protectedTurnStart
                ?: candidate.size
            if (turnEnd <= firstHistoricalTurn) {
                throw AgentTurnFailedException("AI 会话历史无法按完整回合裁剪。")
            }
            candidate.subList(firstHistoricalTurn, turnEnd).clear()
        }
    }

    /** 当前回合唯一以普通 user 消息开始；工具结果不是 user 消息。 */
    private fun currentOpenAiTurnStart(candidate: List<ChatCompletionMessageParam>): Int =
        candidate.indexOfLast(ChatCompletionMessageParam::isUser).takeIf { it >= 0 }
            ?: throw AgentTurnFailedException("AI 会话历史缺少当前用户消息。")

    private fun openAiHistoryBytes(candidate: List<ChatCompletionMessageParam>): Int =
        try {
            jsonMapper().writeValueAsBytes(candidate).size
        } catch (error: Exception) {
            throw AgentTurnFailedException("AI 会话历史无法安全编码。", error)
        }

    private fun functionRouter(): LocalFunctionRouter {
        val currentProviders = localFunctionProviders
        if (!localFunctionRouter.uses(currentProviders)) {
            localFunctionRouter = LocalFunctionRouter(currentProviders)
        }
        return localFunctionRouter
    }

    /**
     * 基于给定的模型、传输与消息列表快照执行完整的模型与工具调用流程。
     */
    private suspend fun performChatTurn(
        modelName: String,
        client: OpenAIClient?,
        transport: CancellableOkHttpTransport?,
        tentativeHistory: MutableList<ChatCompletionMessageParam>,
        fastMode: Boolean,
        reasoningEffort: String,
        functionRouteSnapshot: LocalFunctionRouteSnapshot,
        toolCallRounds: Int = 0,
        toolCallsExecuted: Int = 0,
        responsesTurn: OpenAIResponsesTurn? = null,
    ): String {
        val tools = functionRouteSnapshot.providedOpenAIFunctions().map { func ->
            ChatCompletionTool.ofFunction(
                ChatCompletionFunctionTool.builder()
                    .function(func)
                    .build()
            )
        }

        val activeResponsesTurn = responsesTurn ?: if (
            transport != null && tools.isNotEmpty() && requiresOpenAIResponses(rawBaseUrl, modelName, reasoningEffort)
        ) OpenAIResponsesTurn() else null
        if (activeResponsesTurn != null) {
            normalizeOpenAiCandidate(
                tentativeHistory, currentOpenAiTurnStart(tentativeHistory), historyBytes = activeResponsesTurn::inputBytes,
            )
        }

        val params = createChatCompletionParams(
            tools = tools,
            historySnapshot = tentativeHistory,
            fastMode = fastMode,
            reasoningEffort = reasoningEffort,
            modelName = modelName,
        )

        val responsesReply = activeResponsesTurn?.let { executeRawOpenAIResponses(checkNotNull(transport), params, it) }
        val (message, finishReason) = if (responsesReply != null) {
            responsesReply.message to responsesReply.finishReason
        } else {
            val response = when (transport) {
                null -> {
                    val currentClient = client ?: throw IllegalStateException("OpenAI client is not initialized.")
                    withContext(Dispatchers.IO) {
                        currentClient.chat().completions().create(params)
                    }
                }

                else -> executeRawOpenAIChat(transport, params)
            }
            val choice = response.choices().firstOrNull()
                ?: throw AgentTurnFailedException("OpenAI 响应未包含 assistant 消息。")
            choice.message() to choice.finishReason()
        }
        val toolCalls = message.toolCalls()

        return when (finishReason) {
            ChatCompletion.Choice.FinishReason.STOP -> {
                if (toolCalls.getOrNull()?.isNotEmpty() == true) {
                    throw AgentTurnFailedException("OpenAI 最终响应不应包含工具调用。")
                }
                tentativeHistory.add(ChatCompletionMessageParam.ofAssistant(message.toParam()))
                normalizeOpenAiCandidate(tentativeHistory, currentOpenAiTurnStart(tentativeHistory))
                message.content().getOrNull() ?: ""
            }

            ChatCompletion.Choice.FinishReason.TOOL_CALLS -> {
                ensureToolCallRoundIsAllowed(toolCallRounds)
                val validatedToolCalls = validateToolCalls(toolCalls)
                ensureToolCallCountIsAllowed(validatedToolCalls.size, toolCallsExecuted)
                val assistant = ChatCompletionMessageParam.ofAssistant(message.toParam())
                tentativeHistory.add(assistant)
                if (responsesReply != null) activeResponsesTurn.rememberOutput(assistant, responsesReply)
                normalizeOpenAiCandidate(tentativeHistory, currentOpenAiTurnStart(tentativeHistory))
                for ((toolCall, toolCallId) in validatedToolCalls) {
                    val result = executeToolCall(toolCall, functionRouteSnapshot)
                    currentCoroutineContext().ensureActive()
                    tentativeHistory.add(createToolMessage(toolCallId, result))
                    normalizeOpenAiCandidate(tentativeHistory, currentOpenAiTurnStart(tentativeHistory))
                }
                performChatTurn(
                    modelName = modelName,
                    client = client,
                    transport = transport,
                    tentativeHistory = tentativeHistory,
                    fastMode = fastMode,
                    reasoningEffort = reasoningEffort,
                    functionRouteSnapshot = functionRouteSnapshot,
                    toolCallRounds = toolCallRounds + 1,
                    toolCallsExecuted = toolCallsExecuted + validatedToolCalls.size,
                    responsesTurn = activeResponsesTurn,
                )
            }

            else -> throw AgentTurnFailedException("OpenAI 响应未完成本次代理回合。")
        }
    }

    /**
     * 验证一批工具调用可被完整、无歧义地回传给模型。
     *
     * 此校验必须先于 assistant 消息暂存和任一工具执行。每个调用都需要唯一的非空标识，并必须能够
     * 构造对应的工具结果；任一调用不满足条件时整批回合失败。
     *
     * @param toolCalls assistant 消息中可选的工具调用列表。
     * @return 与原顺序一致的工具调用及其已验证标识。
     * @throws AgentTurnFailedException 当工具调用缺失、为空、标识无效或无法构造工具结果时抛出。
     */
    private fun validateToolCalls(
        toolCalls: Optional<List<ChatCompletionMessageToolCall>>,
    ): List<Pair<ChatCompletionMessageToolCall, String>> {
        val calls = toolCalls.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: throw AgentTurnFailedException("OpenAI 工具调用缺失或为空。")
        if (calls.size > MAX_TOOL_CALLS_PER_MODEL_RESPONSE) {
            throw ToolCallLimitExceededException()
        }
        val validatedCalls = calls.map { toolCall ->
            val toolCallId = toolCall.validToolCallId()
                ?: throw AgentTurnFailedException("OpenAI 工具调用缺少有效标识。")
            try {
                createToolMessage(toolCallId, toolError("tool_call_validation"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw AgentTurnFailedException("OpenAI 工具调用无法构造结果。", e)
            }
            toolCall to toolCallId
        }
        if (validatedCalls.map { it.second }.toSet().size != validatedCalls.size) {
            throw AgentTurnFailedException("OpenAI 工具调用标识重复。")
        }
        return validatedCalls
    }

    /**
     * 将一个已验证标识和工具结果转换为 OpenAI 工具消息。
     *
     * @param toolCallId 已验证的非空工具调用标识。
     * @param result 要回传给模型的 JSON 对象。
     * @return 与 [toolCallId] 对应的工具消息参数。
     */
    private fun createToolMessage(toolCallId: String, result: JsonObject): ChatCompletionMessageParam {
        JsonStructureLimits.validateElement(result)
        val encodedResult = json.encodeToString(result)
        JsonStructureLimits.validateJsonString(encodedResult)
        return ChatCompletionMessageParam.ofTool(
            ChatCompletionToolMessageParam.builder()
                .toolCallId(toolCallId)
                .content(encodedResult)
                .build()
        )
    }

    /**
     * 为一个 OpenAI 工具调用生成可回传给模型的 JSON 结果。
     *
     * 非函数调用、未知函数、非法参数和提供者失败均转换为稳定的错误对象；取消始终向上传播。
     *
     * @param toolCall 模型返回的工具调用。
     * @return 可作为工具消息内容编码的 JSON 对象。
     * @throws CancellationException 当当前协程或工具提供者被取消时抛出。
     */
    private suspend fun executeToolCall(
        toolCall: ChatCompletionMessageToolCall,
        functionRouteSnapshot: LocalFunctionRouteSnapshot,
    ): JsonObject {
        if (!toolCall.isFunction()) {
            return toolError("unsupported_tool")
        }

        return try {
            val function = toolCall.asFunction().function()
            val name = function.name()
            val args = parseToolArguments(function.arguments()) ?: return toolError("invalid_arguments")
            if (!functionRouteSnapshot.canHandle(name)) return toolError("unknown_tool")
            try {
                functionRouteSnapshot.execute(name, args)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(
                    "OpenAI tool provider failed for {}; category={}",
                    name,
                    SafeLogging.failureCategory(e).wireName,
                )
                toolError("tool_execution_failed")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "OpenAI returned an invalid function tool call; category={}",
                SafeLogging.failureCategory(e).wireName,
            )
            toolError("invalid_tool_call")
        }
    }

    /**
     * 解析函数参数，且只接受 JSON 对象，避免向提供者传入不符合函数契约的数据。
     *
     * @param arguments 模型返回的原始 JSON 参数文本。
     * @return 参数对象转换后的映射；文本非法或根元素不是对象时返回 `null`。
     */
    private fun parseToolArguments(arguments: String): Map<String, Any?>? {
        if (arguments.toByteArray(StandardCharsets.UTF_8).size > MAX_MCP_TOOL_ARGUMENT_BYTES) return null
        return try {
            (JsonStructureLimits.parseToJsonElement(json, arguments) as? JsonObject)?.toMap()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 创建不包含提供者异常详情的有限错误结果。
     *
     * @param code 供模型判断失败类别的固定错误码。
     * @return 仅包含固定错误码字段的 JSON 对象。
     */
    private fun toolError(code: String): JsonObject = buildJsonObject { put("error", code) }

    /**
     * 读取工具调用中可用于工具响应的标识。
     *
     * @return 非空白标识；调用类型未知、标识缺失或无效时返回 `null`。
     */
    private fun ChatCompletionMessageToolCall.validToolCallId(): String? =
        try {
            when {
                isFunction() -> asFunction().id().takeIf { it.isNotBlank() }
                isCustom() -> asCustom().id().takeIf { it.isNotBlank() }
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    /**
     * 根据给定的历史快照构建 Chat Completions 请求参数。
     */
    private fun createChatCompletionParams(
        tools: List<ChatCompletionTool>,
        historySnapshot: List<ChatCompletionMessageParam>,
        fastMode: Boolean,
        reasoningEffort: String,
        modelName: String = currentModel,
    ): ChatCompletionCreateParams {
        val paramsBuilder = ChatCompletionCreateParams.builder()
            .model(ChatModel.of(modelName))
            .messages(historySnapshot)

        if (fastMode) {
            paramsBuilder.serviceTier(ChatCompletionCreateParams.ServiceTier.PRIORITY)
        }

        if (tools.isNotEmpty()) {
            paramsBuilder.tools(tools)
        }

        reasoningEffort.trim().takeIf { it.isNotEmpty() }?.let {
            paramsBuilder.reasoningEffort(ReasoningEffort.of(it))
        }

        return paramsBuilder.build()
    }

    /**
     * 使用 SDK 的参数 DTO 生成请求体和附加头/查询参数，但由原生 OkHttp Call 执行实际请求。
     *
     * 这避免 SDK 高层 Future 的取消断链，同时继续遵守 SDK 对联合消息、工具和新增字段的序列化规则。
     */
    private suspend fun executeRawOpenAIChat(
        transport: CancellableOkHttpTransport,
        params: ChatCompletionCreateParams,
    ): ChatCompletion {
        val mapper = jsonMapper()
        val request = rawOpenAIRequestBuilder(
            "chat/completions", params._headers().names().associateWith(params._headers()::values),
            params._queryParams().keys().associateWith(params._queryParams()::values)
        )
            .post(
                mapper.writeValueAsString(params._body()).toRequestBody("application/json; charset=utf-8".toMediaType())
            )
            .build()
        val response = transport.execute(request)
        requireOpenAISuccess(response)
        JsonStructureLimits.validateJsonString(response.body)
        return mapper.readValue(response.body, ChatCompletion::class.java)
    }

    private suspend fun executeRawOpenAIResponses(
        transport: CancellableOkHttpTransport,
        params: ChatCompletionCreateParams,
        turn: OpenAIResponsesTurn,
    ): OpenAIResponsesReply {
        val encoded = turn.requestBody(params).toRequestBody("application/json; charset=utf-8".toMediaType())
        val requestBody = object : RequestBody() {
            override fun contentType() = encoded.contentType()
            override fun contentLength() = encoded.contentLength()
            override fun writeTo(sink: BufferedSink) = encoded.writeTo(sink)
            override fun isOneShot() = true
        }
        val request = rawOpenAIRequestBuilder("responses").post(requestBody).build()
        val response = transport.execute(request)
        requireOpenAISuccess(response, "responses")
        return parseOpenAIResponsesReply(response.body).also { reply ->
            logger.debug("OpenAI Responses completed; httpStatus={} servedTier={}", response.statusCode, reply.serviceTier)
        }
    }

    private suspend fun listRawOpenAIModels(transport: CancellableOkHttpTransport): List<Model> =
        fetchOpenAIModels(transport, rawOpenAIRequestBuilder("models").get().build())

    /** 构建保留自定义基础路径、Bearer 认证和 SDK 附加参数的原生 OpenAI 请求。 */
    private fun rawOpenAIRequestBuilder(
        path: String,
        additionalHeaders: Map<String, List<String>> = emptyMap(),
        additionalQuery: Map<String, List<String>> = emptyMap(),
    ): Request.Builder {
        val baseUrl = rawBaseUrl ?: throw IllegalStateException("OpenAI base URL is not initialized.")
        val apiKey = rawApiKey ?: throw IllegalStateException("OpenAI API key is not initialized.")
        val urlBuilder = baseUrl.toHttpUrl().newBuilder().addPathSegments(path)
        additionalQuery.forEach { (name, values) -> values.forEach { urlBuilder.addQueryParameter(name, it) } }
        return Request.Builder()
            .url(urlBuilder.build())
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
            .apply {
                additionalHeaders.forEach { (name, values) -> values.forEach { addHeader(name, it) } }
            }
    }

    /** 将非 2xx OpenAI 结果转换为不保存正文或请求信息的公共上游异常。 */
    private fun requireOpenAISuccess(response: HttpResult, operation: String = "chat/completions") {
        if (response.statusCode !in 200..299) {
            logger.warn("OpenAI {} rejected by upstream; httpStatus={}", operation, response.statusCode)
            throw AgentUpstreamHttpException.fromResponse(response.statusCode, response.headers)
        }
    }

    /**
     * 返回模型列表刷新后应优先使用的模型。
     */
    internal fun preferredModel(models: List<String>): String? =
        FALLBACK_MODELS.firstOrNull { it in models } ?: models.firstOrNull()

    private fun restoreSelectedModel(selectedModel: String) {
        if (selectedModel.isNotBlank()) {
            desiredModel = selectedModel
            currentModel = selectedModel
        }
    }

    /**
     * 仅成功且仍为当前实例的客户端可清除已持久化的模型选择，避免旧刷新结果覆盖新设置。
     */
    private fun clearPersistedSelectedModel(invalidModel: String) {
        settingsChangeCoordinator.updateSettings { settings ->
            val aiSettings = settings.ai
            if (
                aiSettings?.provider == AIProvider.OPENAI &&
                aiSettings.openAiApiKey == configuredApiKey &&
                aiSettings.openAiBaseUrl == configuredBaseUrl &&
                settings.proxy == configuredProxy &&
                aiSettings.selectedModel == invalidModel
            ) {
                settings.copy(ai = aiSettings.copy(selectedModel = ""))
            } else {
                settings
            }
        }
    }

    /**
     * 关闭 OpenAI 原生 HTTP 传输、会话任务及其工具连接。
     *
     * 首次调用在返回前会拒绝新的消息、会话重置和模型刷新。重复调用会返回同一个等待任务；若调用方
     * 取消此前返回的等待任务，后续调用会提供新的等待任务，
     * 而不会取消已启动的资源清理。等待任务完成后，正在进行的模型刷新已退出，OpenAI HTTP 传输、
     * HTTP 工具客户端和 MCP 连接均已释放。
     *
     * @return 异步关闭任务；等待该任务完成后服务不再保留会话状态或网络资源。
     */
    override fun close(): Job = synchronized(lifecycleLock) {
        val completion = closeCompletion ?: CompletableDeferred<Unit>().also { newCompletion ->
            closed = true
            // 关闭先中断原生 HTTP Call，绝不等待 sessionMutex 中的网络回合返回。
            rawTransport?.close()
            serviceJob.cancel()
            closeCompletion = newCompletion
            closingScope.launch(start = CoroutineStart.UNDISPATCHED) {
                closeResources(newCompletion)
            }
        }
        if (closeJob == null || closeJob?.isCancelled == true) {
            closeJob = closingScope.launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) {
                    completion.await()
                }
            }
        }
        closeJob!!
    }

    /**
     * 在独立且不可取消的作用域中释放本服务拥有的资源。
     *
     * 原生 HTTP 调用已在取得会话锁前取消；本方法再摘取兼容路径的 SDK 客户端、等待已取消服务任务和
     * 模型刷新退出。各资源的关闭通过嵌套的 `finally` 串联，以便前一资源关闭失败时仍继续清理。
     */
    private suspend fun closeResources(completion: CompletableDeferred<Unit>) = withContext(NonCancellable) {
        try {
            val detachedClient = sessionMutex.withLock {
                val currentClient = client
                client = null
                rawTransport = null
                history.clear()
                cancelCurrentMcpConnection()
                currentClient
            }
            serviceJob.join()
            modelUpdateMutex.withLock { }
            try {
                detachedClient?.close()
            } finally {
                try {
                    httpCallingFunctionProvider.close()
                } finally {
                    mcpClientService.close().join()
                }
            }
        } catch (e: Exception) {
            logger.error(
                "Failed to close OpenAI agent resources; category={}",
                SafeLogging.failureCategory(e).wireName,
            )
        } finally {
            proxyAuthenticationLease?.close()
            proxyAuthenticationLease = null
            completion.complete(Unit)
        }
    }
}

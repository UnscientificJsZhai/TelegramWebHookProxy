package com.unscientificjszhai.tgp.service

import com.unscientificjszhai.tgp.models.*
import com.unscientificjszhai.tgp.repository.SettingsStore
import com.unscientificjszhai.tgp.repository.botIdFromTelegramToken
import com.unscientificjszhai.tgp.service.ai.agent.ModelSwitchBarrier
import com.unscientificjszhai.tgp.utils.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.withLock

/**
 * 协调应用设置的条件写入、生命周期屏障与运行时事件发布。
 *
 * 持久化细节由 [SettingsStore] 独占。本类在同一同步临界区内执行 CAS、业务校验和耐久提交，并且只在
 * 提交成功后发布设置、Telegram token 生命周期和 Agent 生命周期事件。
 *
 * @param settingsStore 负责 schema 读取、迁移与耐久写入的设置存储。
 * @param modelSwitchBarrier 协调设置变更与 Agent 请求准入的共享模型屏障。
 */
@Singleton
class SettingsChangeCoordinator @Inject constructor(
    private val settingsStore: SettingsStore,
    private val modelSwitchBarrier: ModelSwitchBarrier,
) {
    /** 仅在本协调器实例内比较设置代次；重启后生成新标识。 */
    val settingsEpoch: String = UUID.randomUUID().toString()

    companion object {
        /**
         * 为临时配置文件、故障注入和显式模型屏障创建设置协调器。
         *
         * @param configFile 测试使用的设置 JSON 文件。
         * @param modelSwitchBarrier 测试控制的共享模型切换屏障。
         * @param fileOperations 原子 JSON 存储使用的文件操作实现。
         * @return 使用指定依赖的设置变更协调器。
         */
        internal fun forTesting(
            configFile: File,
            modelSwitchBarrier: ModelSwitchBarrier,
            fileOperations: AtomicJsonFileOperations = DefaultAtomicJsonFileOperations,
        ): SettingsChangeCoordinator = SettingsChangeCoordinator(
            SettingsStore.forTesting(configFile, fileOperations),
            modelSwitchBarrier,
        )
    }

    internal val accessControlOverride get() = settingsStore.accessControlOverride

    private val loadedSettings = settingsStore.load()

    /** 原始设置文件是否包含尚未被显式替换的非法代理设置。 */
    @Volatile
    internal var hasHistoricalInvalidProxy = loadedSettings.hasInvalidProxy
        private set

    /** 原始设置文件是否包含尚未被显式替换的非法 MCP 服务器列表。 */
    @Volatile
    internal var hasHistoricalInvalidMcp = loadedSettings.hasInvalidMcp
        private set

    /** 原始设置文件是否包含尚未被显式替换的非法 OpenAI 基础地址。 */
    @Volatile
    internal var hasHistoricalInvalidOpenAiBaseUrl = loadedSettings.hasInvalidOpenAiBaseUrl
        private set

    /** 原始设置文件是否包含尚未被显式替换的非法 HTTP 工具设置。 */
    @Volatile
    internal var hasHistoricalInvalidHttpToolSettings = loadedSettings.hasInvalidHttpToolSettings
        private set

    internal var hasHistoricalInvalidAccessControl = loadedSettings.hasInvalidAccessControl
        private set

    private val _settingsFlow = MutableStateFlow(loadedSettings.settings)
    private var settingsRevision = loadedSettings.settings.revision()

    /**
     * 当前应用设置的只读状态流。
     *
     * 新订阅者会立即收到当前快照；后续成功保存且值发生变化时会收到新快照。
     */
    val settingsFlow: StateFlow<AppSettings> = _settingsFlow.asStateFlow()

    /**
     * 带有单调递增版本号及其覆盖的最高设置屏障代次的设置。代理生命周期代码使用
     * 此流而非 [settingsFlow]，使最终快照能够释放因 StateFlow 合并而丢失的
     * 代次。
     */
    private val _settingsUpdateFlow = MutableStateFlow(
        SettingsUpdate(settings = _settingsFlow.value, version = 0, switchGeneration = null),
    )

    /** 带单调版本及覆盖屏障代次的只读设置事件流。 */
    internal val settingsUpdateFlow: StateFlow<SettingsUpdate> = _settingsUpdateFlow.asStateFlow()
    private var settingsVersion = 0L

    /**
     * Telegram token 的单调代次及其对应设置快照。
     *
     * 每次成功保存且 token 实际变化时都会递增，即使中间快照被 [StateFlow] 合并，观察者
     * 仍可通过代次识别 `A → 空 → A` 这样的完整生命周期变化。
     */
    private val _telegramTokenUpdateFlow = MutableStateFlow(
        TelegramTokenUpdate(token = _settingsFlow.value.telegramToken, generation = 0),
    )

    /** 带不可合并生命周期代次的 Telegram token 事件流。 */
    internal val telegramTokenUpdateFlow: StateFlow<TelegramTokenUpdate> =
        _telegramTokenUpdateFlow.asStateFlow()
    private var telegramTokenGeneration = 0L
    private val telegramTokenLifecycleLock = ReentrantLock()

    /**
     * 原子读取当前设置及其内容修订值。
     *
     * 返回的设置与修订值来自同一同步临界区，可将修订值用于后续 [updateSettings] 的条件写入。
     *
     * @return 当前不可变设置快照，以及由其规范 JSON 计算的 SHA-256 小写十六进制修订值。
     */
    @Synchronized
    fun currentSettingsSnapshot(): SettingsSnapshot =
        SettingsSnapshot(
            settings = _settingsFlow.value,
            revision = settingsRevision,
            generation = settingsVersion,
        )

    /** 原子读取设置及必须显式修复的历史配置字段，包含同值修复后已清除的保护状态。 */
    @Synchronized
    internal fun currentSettingsWithRecovery(): Pair<SettingsSnapshot, List<String>> =
        currentSettingsSnapshot() to buildList {
            if (hasHistoricalInvalidAccessControl) add("accessControl")
            if (hasHistoricalInvalidProxy) add("proxy")
            if (hasHistoricalInvalidMcp) add("mcpServers")
            if (hasHistoricalInvalidOpenAiBaseUrl) add("openAiBaseUrl")
            if (hasHistoricalInvalidHttpToolSettings) add("httpToolSettings")
        }

    /**
     * 在同一同步临界区内基于最新设置执行变换并持久化结果。
     *
     * 先可选比较修订值和代次，再调用 [transform]、校验结果并同步原子提交配置文件。
     * 只有文件替换与父目录同步均成功后，才发布设置、Token 代次、生命周期屏障和历史代理状态。
     * 变换结果与当前设置相同时视为无操作，不写文件、不递增代次，也不发布设置事件。
     *
     * @param expectedRevision 期望的当前修订值；`null` 表示局部变换不执行 CAS，非空值必须是此前
     * [currentSettingsSnapshot] 返回的 64 位小写十六进制 SHA-256。
     * @param expectedGeneration 期望的当前设置代次；`null` 表示局部变换不执行代次 CAS，非空值必须是此前
     * [currentSettingsSnapshot] 返回的非负单调代次。与 [expectedRevision] 同时指定时两者都必须匹配。
     * @param replacesHistoricalInvalidMcpServers 此次变换是否明确替换历史非法 MCP 服务器列表；仅当
     * 该列表由请求或调用方显式提供时可传入 `true`，避免无关保存覆盖原始非法配置。
     * @param replacesHistoricalInvalidOpenAiBaseUrl 此次变换是否明确替换历史非法 OpenAI 基础地址；仅当
     * 地址字段或完整 AI 设置由请求或调用方显式提供时可传入 `true`，避免无关保存把受保护的原始值
     * 清空为默认地址。
     * @param replacesHistoricalInvalidHttpToolSettings 此次变换是否明确替换历史非法 HTTP 工具设置；仅当
     * `ai.httpToolSettings` 字段或完整 AI 设置由请求或调用方显式提供时可传入 `true`，避免无关保存把受保护的
     * 原始目标清空为默认值。
     * @param transform 接收锁内最新不可变设置并返回候选完整设置的同步变换；不得递归调用本协调器的
     * 同步方法，也不得执行长时间阻塞操作。
     * @return 提交前和提交后的原子快照；无操作时两个快照相等。
     * @throws SettingsRevisionMismatchException [expectedRevision] 与锁内当前修订值不一致时抛出；
     * 不调用 [transform]，也不改变文件、屏障或任何设置流。
     * @throws SettingsGenerationMismatchException [expectedGeneration] 与锁内当前设置代次不一致时抛出；
     * 不调用 [transform]，也不改变文件、屏障或任何设置流。
     * @throws HistoricalInvalidMcpConfigurationException 历史非法 MCP 列表尚未由本次变换显式替换时抛出；
     * 不会改变屏障、文件或任何设置流。
     * @throws HistoricalInvalidOpenAiBaseUrlConfigurationException 历史非法 OpenAI 基础地址尚未由本次变换
     * 显式替换时抛出；不会改变屏障、文件或任何设置流。
     * @throws HistoricalInvalidHttpToolConfigurationException 历史非法 HTTP 工具设置尚未由本次变换显式替换时
     * 抛出；不会改变屏障、文件或任何设置流。
     * @throws IllegalArgumentException 代理、HTTP 工具或 MCP 设置不合法，或历史非法代理尚未被显式替换时
     * 抛出；不会改变屏障、文件或任何设置流。
     * @throws Exception 配置无法编码、原子替换失败，或替换后的父目录耐久性无法确认时抛出。
     */
    @Synchronized
    fun updateSettings(
        expectedRevision: String? = null,
        replacesHistoricalInvalidMcpServers: Boolean = false,
        replacesHistoricalInvalidOpenAiBaseUrl: Boolean = false,
        replacesHistoricalInvalidHttpToolSettings: Boolean = false,
        expectedGeneration: Long? = null,
        replacesHistoricalInvalidAccessControl: Boolean = false,
        replacesHistoricalInvalidProxy: Boolean = false,
        transform: (AppSettings) -> AppSettings,
    ): SettingsUpdateResult {
        val previousSettings = _settingsFlow.value
        val previousSnapshot = SettingsSnapshot(previousSettings, settingsRevision, settingsVersion)
        if (expectedRevision != null && expectedRevision != settingsRevision) {
            throw SettingsRevisionMismatchException()
        }
        if (expectedGeneration != null && expectedGeneration != settingsVersion) {
            throw SettingsGenerationMismatchException()
        }

        val proposed = transform(previousSettings)
        val settings = proposed.ai?.let { ai ->
            proposed.copy(ai = ai.copy(
                openAiTranscriptionModel = ai.openAiTranscriptionModel.trim(),
                openAiReasoningEffort = ai.openAiReasoningEffort.trim(),
            ))
        } ?: proposed
        if (hasHistoricalInvalidAccessControl && !replacesHistoricalInvalidAccessControl) {
            throw HistoricalInvalidAccessControlException()
        }
        validateAccessControl(settings.accessControl)
        if (hasHistoricalInvalidProxy && !replacesHistoricalInvalidProxy && settings.proxy == null) {
            throw IllegalArgumentException("历史代理设置不合法，必须显式提供合法代理后才能保存设置。")
        }
        if (hasHistoricalInvalidMcp && !replacesHistoricalInvalidMcpServers) {
            throw HistoricalInvalidMcpConfigurationException()
        }
        if (hasHistoricalInvalidOpenAiBaseUrl && !replacesHistoricalInvalidOpenAiBaseUrl) {
            throw HistoricalInvalidOpenAiBaseUrlConfigurationException()
        }
        if (hasHistoricalInvalidHttpToolSettings && !replacesHistoricalInvalidHttpToolSettings) {
            throw HistoricalInvalidHttpToolConfigurationException()
        }
        validateAppSettingsResourceLimits(settings)
        validateProxySettings(settings.proxy)
        settings.ai?.httpToolSettings?.let(::validateHttpToolSettings)
        settings.ai?.mcpServers?.let(::validateMcpServerConfigs)
        settings.ai?.let { validateOpenAiBaseUrl(it.openAiBaseUrl) }
        val resolvesHistoricalInvalidProxy = hasHistoricalInvalidProxy && replacesHistoricalInvalidProxy
        val resolvesHistoricalInvalidMcp = hasHistoricalInvalidMcp && replacesHistoricalInvalidMcpServers
        val resolvesHistoricalInvalidOpenAiBaseUrl =
            hasHistoricalInvalidOpenAiBaseUrl && replacesHistoricalInvalidOpenAiBaseUrl
        val resolvesHistoricalInvalidHttpToolSettings =
            hasHistoricalInvalidHttpToolSettings && replacesHistoricalInvalidHttpToolSettings
        if (
            settings == previousSettings &&
            !(hasHistoricalInvalidAccessControl && replacesHistoricalInvalidAccessControl) &&
            !resolvesHistoricalInvalidProxy &&
            !resolvesHistoricalInvalidMcp &&
            !resolvesHistoricalInvalidOpenAiBaseUrl &&
            !resolvesHistoricalInvalidHttpToolSettings
        ) {
            return SettingsUpdateResult(previousSnapshot, previousSnapshot)
        }

        val tokenChanged = settings.telegramToken != previousSettings.telegramToken
        val switchGeneration = if (settings.requiresAgentLifecycleBarrier(previousSettings)) {
            modelSwitchBarrier.beginSwitch()
        } else {
            null
        }

        try {
            settingsStore.commit(settings)
        } catch (e: Exception) {
            modelSwitchBarrier.cancel(switchGeneration)
            throw e
        }

        if (settings == previousSettings) {
            if (replacesHistoricalInvalidAccessControl) hasHistoricalInvalidAccessControl = false
            // 显式以 fail-closed 后的同值配置修复历史磁盘配置时，只更新已成功落盘的保护状态；不发布虚假的
            // 设置版本或 Agent 生命周期切换。
            if (resolvesHistoricalInvalidProxy) {
                hasHistoricalInvalidProxy = false
            }
            if (resolvesHistoricalInvalidMcp) {
                hasHistoricalInvalidMcp = false
            }
            if (resolvesHistoricalInvalidOpenAiBaseUrl) {
                hasHistoricalInvalidOpenAiBaseUrl = false
            }
            if (resolvesHistoricalInvalidHttpToolSettings) {
                hasHistoricalInvalidHttpToolSettings = false
            }
            return SettingsUpdateResult(previousSnapshot, previousSnapshot)
        }

        val publish = {
            if (replacesHistoricalInvalidAccessControl) hasHistoricalInvalidAccessControl = false
            hasHistoricalInvalidProxy = false
            if (resolvesHistoricalInvalidMcp) {
                hasHistoricalInvalidMcp = false
            }
            if (resolvesHistoricalInvalidOpenAiBaseUrl) {
                hasHistoricalInvalidOpenAiBaseUrl = false
            }
            if (resolvesHistoricalInvalidHttpToolSettings) {
                hasHistoricalInvalidHttpToolSettings = false
            }
            if (tokenChanged) {
                _telegramTokenUpdateFlow.value = TelegramTokenUpdate(
                    token = settings.telegramToken,
                    generation = ++telegramTokenGeneration,
                )
            }
            _settingsFlow.value = settings
            settingsRevision = settings.revision()
            _settingsUpdateFlow.value = SettingsUpdate(
                settings = settings,
                version = ++settingsVersion,
                // 无关的保存操作可能会在 StateFlow 中抢在模型切换之前反映。
                // 将最高待处理设置代次向后传递，使最新快照覆盖此前所有待处理的设置切换。
                switchGeneration = switchGeneration ?: modelSwitchBarrier.latestPendingSettingsGeneration(),
            )
        }
        if (tokenChanged) {
            telegramTokenLifecycleLock.withLock(publish)
        } else {
            publish()
        }
        return SettingsUpdateResult(
            previous = previousSnapshot,
            current = SettingsSnapshot(settings, settingsRevision, settingsVersion),
        )
    }

    /**
     * 与 Telegram token 变更线性化地执行同步状态提交。
     *
     * token 实际变更的保存会持有同一锁直至发布新的 [telegramTokenUpdateFlow] 值；调用方
     * 因此可在该锁内检查代次并提交与该代次关联的偏移量，避免已生效切换后的旧会话写入。
     * [action] 不得调用 [updateSettings] 或执行会等待 token 变更完成的操作。
     *
     * @param action 需要与 token 生命周期串行化的短同步操作。
     * @return [action] 的返回值。
     */
    internal fun <T> withTelegramTokenLifecycleLock(action: () -> T): T =
        telegramTokenLifecycleLock.withLock(action)

    /**
     * 在 Telegram token 生命周期锁内捕获当前有效机器人的身份快照。
     *
     * [action] 只能执行短暂的同步内存操作；不得进行协程挂起、网络、文件 I/O 或等待 token
     * 生命周期变更的操作。token 无效时明确失败，避免调用方把未归属的操作与任意机器人关联。
     *
     * @param action 接收当前 token、其 bot 标识和单调代次的短同步操作。
     * @return [action] 的返回值。
     * @throws ActiveTelegramBotUnavailableException 当前 token 为空、格式无效或无法提取 bot 标识时抛出。
     */
    internal fun <T> withActiveTelegramBotLease(action: (TelegramBotLease) -> T): T =
        telegramTokenLifecycleLock.withLock {
            val token = _settingsFlow.value.telegramToken
            val botId = token.botIdFromTelegramToken()
                ?: throw ActiveTelegramBotUnavailableException()
            action(TelegramBotLease(botId, token, telegramTokenGeneration))
        }

    /**
     * 在 Telegram token 生命周期锁内捕获当前有效机器人的身份及其完整设置快照。
     *
     * 当一次设置保存同时改变 token 和代理会话标识时，[action] 收到的 Bot 身份与设置来自同一已发布
     * 快照，调用方可在锁外安全使用其返回值。回调只能执行短暂的同步内存操作，不得进行 I/O 或挂起。
     *
     * @param action 接收当前 Bot 租约和同一生命周期点的完整应用设置的短同步操作。
     * @return [action] 的返回值。
     * @throws ActiveTelegramBotUnavailableException 当前 token 为空、格式无效或无法提取 bot 标识时抛出。
     */
    @Suppress("unused")
    internal fun <T> withActiveTelegramBotSettingsLease(
        action: (TelegramBotLease, AppSettings) -> T,
    ): T = withActiveTelegramBotLease { lease -> action(lease, _settingsFlow.value) }

}

/**
 * 设置及其内容寻址修订值组成的原子快照。
 *
 * @property settings 完整不可变应用设置。
 * @property revision 由 [settings] 的规范 JSON 计算的 64 位小写十六进制 SHA-256。
 * @property generation 从 `0` 开始、仅在设置实际变更时递增的单调代次；与 [settings] 和 [revision]
 * 在同一协调器锁内读取，可用于条件写入和授权租约失效判定。
 */
data class SettingsSnapshot(
    val settings: AppSettings,
    val revision: String,
    val generation: Long,
)

/**
 * 一次设置变换的提交结果。
 *
 * @property previous 变换执行前的锁内设置快照。
 * @property current 实际提交并发布后的设置快照；无操作时与 [previous] 相等。
 */
data class SettingsUpdateResult(
    val previous: SettingsSnapshot,
    val current: SettingsSnapshot,
)

/**
 * 条件设置写入使用了过期修订值。
 *
 * 异常表示写入未执行，调用方应重新读取设置并由用户决定如何合并。
 */
class SettingsRevisionMismatchException : IllegalStateException("设置修订值已变更。")

/**
 * 条件设置写入使用了过期设置代次。
 *
 * 异常表示写入未执行，调用方应重新读取 [SettingsSnapshot]，不得把旧授权或选择结果写入新配置。
 */
class SettingsGenerationMismatchException : IllegalStateException("设置代次已变更。")

/**
 * 尝试保存设置时未显式替换历史非法 MCP 服务器列表。
 *
 * 异常表示原始配置文件仍被保护，调用方必须在同一次完整写入或 PATCH 中明确提供 `ai.mcpServers`，或设置
 * `ai` 为 `null` 后才能提交；异常不会泄露原始服务器 URL 或请求头。
 */
class HistoricalInvalidMcpConfigurationException : IllegalArgumentException(
    "历史 MCP 配置不合法，必须显式替换 MCP 服务器后才能保存设置。",
)

/**
 * 尝试保存设置时未显式替换历史非法 OpenAI 基础地址。
 *
 * 异常表示原始配置文件仍被保护，调用方必须在同一次完整写入或 PATCH 中明确提供 `ai.openAiBaseUrl`，
 * 或设置 `ai` 为 `null` 后才能提交；异常不会泄露原始地址。
 */
class HistoricalInvalidOpenAiBaseUrlConfigurationException : IllegalArgumentException(
    "历史 OpenAI 基础地址不合法，必须显式替换该地址后才能保存设置。",
)

/**
 * 尝试保存设置时未显式替换历史非法 HTTP 工具设置。
 *
 * 异常表示原始配置文件仍被保护，调用方必须在同一次完整写入或 PATCH 中明确提供
 * `ai.httpToolSettings`，或设置 `ai` 为 `null` 后才能提交；异常不会泄露原始目标地址。
 */
class HistoricalInvalidHttpToolConfigurationException : IllegalArgumentException(
    "历史 HTTP 工具配置不合法，必须显式替换 HTTP 工具设置后才能保存设置。",
)

class HistoricalInvalidAccessControlException : IllegalArgumentException("历史访问限制需要显式修复。")

private fun AppSettings.revision(): String =
    MessageDigest.getInstance("SHA-256")
        .digest(ConfigJson.encodeToJsonElement(this).canonicalized().toString().toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

private fun JsonElement.canonicalized(): JsonElement = when (this) {
    is JsonObject -> entries.sortedBy { (key, _) -> key }.let { sortedEntries ->
        buildJsonObject {
            sortedEntries.forEach { (key, value) -> put(key, value.canonicalized()) }
        }
    }

    is JsonArray -> JsonArray(map(JsonElement::canonicalized))
    else -> this
}

/**
 * Telegram token 生命周期的不可合并标识。
 *
 * [generation] 只在 token 实际变化时递增；与 token 无关的设置保存不会改变该值。
 *
 * @property token 对应此次代次的 Telegram Bot token；空字符串表示已禁用轮询。
 * @property generation 从 `0` 开始单调递增的 token 生命周期代次。
 */
internal data class TelegramTokenUpdate(
    val token: String,
    val generation: Long,
)

/**
 * 在 Telegram token 生命周期锁内获得的机器人身份快照。
 *
 * @property botId 从 [token] 提取的非空 Bot 标识。
 * @property token 当前活动的有效 Telegram Bot token。
 * @property generation 与 [token] 对应的单调 token 生命周期代次。
 */
internal data class TelegramBotLease(
    val botId: String,
    val token: String,
    val generation: Long,
)

/** 当前设置未提供可用于活动 Bot 操作的有效 Telegram Bot token。 */
internal class ActiveTelegramBotUnavailableException : IllegalStateException(
    "当前 Telegram Bot token 无效，无法获取活动 Bot 租约。",
)

/**
 * 代理生命周期流观察到的设置快照。
 *
 * [switchGeneration] 是该快照覆盖的最高待处理设置生命周期屏障代次。因此，完成该
 * 快照时只能释放截至并包含此值的设置代次；认证清理等外部代次必须由其所有者单独完成。
 *
 * @property settings 当前完整设置快照。
 * @property version 从 `0` 开始单调递增的设置版本号。
 * @property switchGeneration 此快照覆盖的最高待处理设置屏障代次；没有待处理设置代次时为 `null`。
 */
internal data class SettingsUpdate(
    val settings: AppSettings,
    val version: Long,
    val switchGeneration: Long?,
)

private fun AppSettings.requiresAgentLifecycleBarrier(previous: AppSettings): Boolean {
    val telegramTokenChanged = telegramToken != previous.telegramToken
    val previousAi = previous.ai
    val aiSettings = ai

    val providerChanged = previousAi?.provider != aiSettings?.provider
    val selectedModelChanged = (previousAi?.selectedModel ?: "") != (aiSettings?.selectedModel ?: "")
    val effectiveApiKeyChanged = previous.effectiveApiKey() != effectiveApiKey()
    val openAiBaseUrlChanged = previousAi?.openAiBaseUrl != aiSettings?.openAiBaseUrl
    // 让下一回合等待新设置发布，已就绪的 OpenAI 会话可以直接复用。
    val openAiTurnSettingsChanged = aiSettings?.provider == AIProvider.OPENAI &&
            (previousAi?.openAiFastMode != aiSettings.openAiFastMode ||
                    previousAi.openAiReasoningEffort != aiSettings.openAiReasoningEffort ||
                    previousAi.openAiTranscriptionModel != aiSettings.openAiTranscriptionModel)
    val agentEnabledChanged = (previousAi?.agentEnabled ?: false) != (aiSettings?.agentEnabled ?: false)
    val agentChatIdChanged = previousAi?.agentChatId != aiSettings?.agentChatId
    val globalContextChanged = previousAi?.globalContext != aiSettings?.globalContext
    val httpToolSettingsChanged = previousAi?.httpToolSettings != aiSettings?.httpToolSettings
    val mcpServersChanged = previousAi?.mcpServers != aiSettings?.mcpServers

    return telegramTokenChanged ||
            providerChanged ||
            selectedModelChanged ||
            effectiveApiKeyChanged ||
            openAiBaseUrlChanged ||
            openAiTurnSettingsChanged ||
            previous.proxy != proxy ||
            agentEnabledChanged ||
            agentChatIdChanged ||
            globalContextChanged ||
            httpToolSettingsChanged ||
            mcpServersChanged
}

private fun AppSettings.effectiveApiKey(): String? = ai?.let { aiSettings ->
    when (aiSettings.provider) {
        AIProvider.GEMINI -> aiSettings.geminiApiKey
        AIProvider.OPENAI -> aiSettings.openAiApiKey
    }
}

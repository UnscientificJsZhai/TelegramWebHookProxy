package com.unscientificjszhai.tgp.service.ai.agent

import com.unscientificjszhai.tgp.models.DEFAULT_OPENAI_TRANSCRIPTION_MODEL
import com.unscientificjszhai.tgp.models.DEFAULT_OPENAI_REASONING_EFFORT
import com.unscientificjszhai.tgp.models.HttpToolSettings
import com.unscientificjszhai.tgp.models.validateHttpToolSettings
import com.unscientificjszhai.tgp.service.SettingsUpdate
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 固定单个 Agent 回合的请求参数与本地工具配置。
 *
 * 此上下文按回合准入时的设置构建，避免工具续轮读到下一次设置变更。快照不含凭据。
 *
 * @property settingsVersion 创建快照的单调设置版本。
 * @property httpToolSettings 深复制后的 HTTP 工具设置；没有可用 HTTP 工具时为 `null`。
 * @property taskAgentChatId 固定的定时任务代理会话；未配置时为 `null`。
 * @property openAiFastMode 本回合的 OpenAI 聊天请求是否使用优先处理。
 * @property openAiTranscriptionModel 本回合音频被拒绝时使用的转写模型。
 * @property openAiReasoningEffort 本回合的推理强度；空字符串表示省略参数。
 */
internal class AgentToolExecutionContext private constructor(
    val settingsVersion: Long,
    val httpToolSettings: HttpToolSettings?,
    val taskAgentChatId: String?,
    val openAiFastMode: Boolean,
    val openAiTranscriptionModel: String,
    val openAiReasoningEffort: String,
) : AbstractCoroutineContextElement(Key) {
    internal companion object Key : CoroutineContext.Key<AgentToolExecutionContext> {
        /**
         * 从同一个已发布设置快照捕获模型参数与工具配置。
         *
         * @param settingsUpdate 要捕获的设置更新。
         * @return 即使所有工具能力都不可用也返回固定上下文；不可用能力以对应属性的 `null` 表示。
         */
        fun from(settingsUpdate: SettingsUpdate): AgentToolExecutionContext {
            val settings = settingsUpdate.settings
            val httpToolSettings = runCatching {
                settings.ai?.httpToolSettings
                    ?.takeIf { httpSettings ->
                        httpSettings.enabled &&
                                httpSettings.targets.isNotEmpty() &&
                                runCatching { validateHttpToolSettings(httpSettings) }.isSuccess
                    }
                    ?.let { httpSettings ->
                        httpSettings.copy(
                            targets = httpSettings.targets.map { target ->
                                target.copy(allowedCidrs = target.allowedCidrs.toList())
                            },
                        )
                    }
            }.getOrNull()
            return AgentToolExecutionContext(
                settingsVersion = settingsUpdate.version,
                httpToolSettings = httpToolSettings,
                taskAgentChatId = settings.ai?.agentChatId,
                openAiFastMode = settings.ai?.openAiFastMode == true,
                openAiTranscriptionModel = settings.ai?.openAiTranscriptionModel ?: DEFAULT_OPENAI_TRANSCRIPTION_MODEL,
                openAiReasoningEffort = settings.ai?.openAiReasoningEffort ?: DEFAULT_OPENAI_REASONING_EFFORT,
            )
        }
    }
}

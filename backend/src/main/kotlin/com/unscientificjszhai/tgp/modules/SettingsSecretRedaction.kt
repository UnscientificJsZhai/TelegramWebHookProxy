package com.unscientificjszhai.tgp.modules

import com.unscientificjszhai.tgp.models.AISettings
import com.unscientificjszhai.tgp.models.AppSettings
import com.unscientificjszhai.tgp.models.MCPServerConfig
import com.unscientificjszhai.tgp.models.ProxySettings

/** 设置 HTTP API 用于替代非空已保存密钥的纯可见 ASCII 脱敏占位符。 */
internal const val REDACTED_SECRET_VALUE = "__TGP_REDACTED__"

/** 返回隐藏所有非空敏感凭据的设置副本，供 HTTP 响应序列化使用。 */
internal fun AppSettings.redactSecretsForApiResponse(): AppSettings = copy(
    telegramToken = telegramToken.redactNonEmptySecret(),
    proxy = proxy?.redactSecrets(),
    ai = ai?.redactSecrets(),
)

/** 在条件写入锁内将客户端回传的脱敏占位符还原为 [current] 中已保存的真实密钥。 */
internal fun AppSettings.resolveRedactedSecrets(current: AppSettings): AppSettings = copy(
    telegramToken = resolveSecret(telegramToken, current.telegramToken, "Telegram 令牌"),
    proxy = proxy?.resolveSecrets(current.proxy),
    ai = ai?.resolveSecrets(current.ai),
)

private fun String.redactNonEmptySecret(): String =
    if (isNotEmpty()) REDACTED_SECRET_VALUE else ""

private fun ProxySettings.redactSecrets(): ProxySettings = copy(
    password = if (!password.isNullOrEmpty()) REDACTED_SECRET_VALUE else password,
)

private fun AISettings.redactSecrets(): AISettings = copy(
    geminiApiKey = geminiApiKey.redactNonEmptySecret(),
    openAiApiKey = openAiApiKey.redactNonEmptySecret(),
    mcpServers = mcpServers.map { server ->
        server.copy(headers = server.headers.mapValues { (_, value) -> value.redactNonEmptySecret() })
    },
)

private fun ProxySettings.resolveSecrets(current: ProxySettings?): ProxySettings =
    if (password == REDACTED_SECRET_VALUE) {
        val savedPassword = current?.password?.takeIf(String::isNotEmpty)
            ?: throw IllegalArgumentException("未保存代理密码时不能提交脱敏占位符。")
        copy(password = savedPassword)
    } else {
        this
    }

private fun AISettings.resolveSecrets(current: AISettings?): AISettings = copy(
    geminiApiKey = resolveSecret(geminiApiKey, current?.geminiApiKey.orEmpty(), "Gemini API 密钥"),
    openAiApiKey = resolveSecret(openAiApiKey, current?.openAiApiKey.orEmpty(), "OpenAI API 密钥"),
    mcpServers = mcpServers.map { server -> server.resolveSecrets(current?.mcpServers.orEmpty()) },
)

private fun MCPServerConfig.resolveSecrets(currentServers: List<MCPServerConfig>): MCPServerConfig {
    if (headers.values.none { it == REDACTED_SECRET_VALUE }) {
        return this
    }
    val savedServer = currentServers.firstOrNull { it.name == name }
        ?: throw IllegalArgumentException("新建或重命名 MCP 服务器时不能提交脱敏请求头占位符。")
    val resolvedHeaders = headers.mapValues { (headerName, headerValue) ->
        if (headerValue == REDACTED_SECRET_VALUE) {
            savedServer.headers.entries
                .firstOrNull { it.key.equals(headerName, ignoreCase = true) }
                ?.value
                ?.takeIf(String::isNotEmpty)
                ?: throw IllegalArgumentException("未保存对应 MCP 请求头值时不能提交脱敏占位符。")
        } else {
            headerValue
        }
    }
    return copy(headers = resolvedHeaders)
}

private fun resolveSecret(incoming: String, saved: String, label: String): String =
    if (incoming == REDACTED_SECRET_VALUE) {
        saved.takeIf(String::isNotEmpty)
            ?: throw IllegalArgumentException("未保存${label}时不能提交脱敏占位符。")
    } else {
        incoming
    }

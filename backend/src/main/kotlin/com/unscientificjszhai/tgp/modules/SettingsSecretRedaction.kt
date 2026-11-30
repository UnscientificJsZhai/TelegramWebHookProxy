package com.unscientificjszhai.tgp.modules

import com.unscientificjszhai.tgp.models.AISettings
import com.unscientificjszhai.tgp.models.AppSettings
import com.unscientificjszhai.tgp.models.MCPServerConfig
import com.unscientificjszhai.tgp.models.ProxySettings
import java.net.URI

/** 设置 HTTP API 用于替代非空已保存密钥的纯可见 ASCII 脱敏占位符。 */
internal const val REDACTED_SECRET_VALUE = "__TGP_REDACTED__"

private data class ConnectionOrigin(
    val scheme: String,
    val host: String,
    val port: Int,
)

private val DEFAULT_OPENAI_ORIGIN = ConnectionOrigin(
    scheme = "https",
    host = "api.openai.com",
    port = 443,
)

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

/** PATCH 省略凭据时沿用保存值，此时同样检查连接目标。 */
internal fun AppSettings.requireSafeInheritedConnectionCredentials(
    current: AppSettings,
    inheritsProxyPassword: Boolean,
    inheritsOpenAiApiKey: Boolean,
) {
    if (inheritsProxyPassword && proxy != null && !proxy.password.isNullOrEmpty()) {
        proxy.requireSameProxyCredentialTarget(current.proxy)
    }
    // 历史非法地址原样保留时，由设置协调器的恢复流程处理。
    if (inheritsOpenAiApiKey && ai != null && current.ai != null &&
        ai.openAiApiKey.isNotEmpty() && ai.openAiBaseUrl != current.ai.openAiBaseUrl
    ) {
        requireSameOpenAiCredentialTarget(ai.openAiBaseUrl, current.ai.openAiBaseUrl)
    }
}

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
        requireSameProxyCredentialTarget(current)
        val savedPassword = current?.password?.takeIf(String::isNotEmpty)
            ?: throw IllegalArgumentException("未保存代理密码时不能提交脱敏占位符。")
        copy(password = savedPassword)
    } else {
        this
    }

private fun AISettings.resolveSecrets(current: AISettings?): AISettings = copy(
    geminiApiKey = resolveSecret(geminiApiKey, current?.geminiApiKey.orEmpty(), "Gemini API 密钥"),
    openAiApiKey = resolveOpenAiApiKey(openAiApiKey, openAiBaseUrl, current),
    mcpServers = mcpServers.map { server -> server.resolveSecrets(current?.mcpServers.orEmpty()) },
)

private fun resolveOpenAiApiKey(incoming: String, incomingBaseUrl: String, current: AISettings?): String {
    if (incoming != REDACTED_SECRET_VALUE) {
        return incoming
    }
    val savedKey = current?.openAiApiKey?.takeIf(String::isNotEmpty)
        ?: throw IllegalArgumentException("未保存OpenAI API 密钥时不能提交脱敏占位符。")
    requireSameOpenAiCredentialTarget(incomingBaseUrl, current.openAiBaseUrl)
    return savedKey
}

private fun MCPServerConfig.resolveSecrets(currentServers: List<MCPServerConfig>): MCPServerConfig {
    if (headers.values.none { it == REDACTED_SECRET_VALUE }) {
        return this
    }
    val savedServer = currentServers.firstOrNull { it.name == name }
        ?: throw IllegalArgumentException("新建或重命名 MCP 服务器时不能提交脱敏请求头占位符。")
    val savedOrigin = parseHttpOrigin(savedServer.url)
    val incomingOrigin = parseHttpOrigin(url)
    if (savedOrigin == null || incomingOrigin != savedOrigin) {
        throw IllegalArgumentException("更换 MCP 服务器连接目标时不能复用脱敏请求头占位符，请重新输入或清除凭据。")
    }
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

private fun ProxySettings.requireSameProxyCredentialTarget(other: ProxySettings?) {
    require(
        other != null && type == other.type && host.trim().equals(other.host.trim(), ignoreCase = true) &&
            port == other.port && username == other.username,
    ) { "更换代理地址、协议、端口或用户名时不能复用已保存代理密码，请重新输入或清除凭据。" }
}

private fun requireSameOpenAiCredentialTarget(incomingBaseUrl: String, savedBaseUrl: String) {
    val savedOrigin = openAiOrigin(savedBaseUrl)
    require(savedOrigin != null && savedOrigin == openAiOrigin(incomingBaseUrl)) {
        "更换 OpenAI 连接目标时不能复用已保存密钥，请重新输入或清除凭据。"
    }
}

private fun openAiOrigin(baseUrl: String): ConnectionOrigin? =
    if (baseUrl.isEmpty()) DEFAULT_OPENAI_ORIGIN else parseHttpOrigin(baseUrl)

private fun parseHttpOrigin(rawUrl: String): ConnectionOrigin? {
    val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
    val host = uri.host?.lowercase()?.takeIf(String::isNotEmpty) ?: return null
    val port = if (uri.port != -1) uri.port else if (scheme == "https") 443 else 80
    return ConnectionOrigin(scheme = scheme, host = host, port = port)
}

private fun resolveSecret(incoming: String, saved: String, label: String): String =
    if (incoming == REDACTED_SECRET_VALUE) {
        saved.takeIf(String::isNotEmpty)
            ?: throw IllegalArgumentException("未保存${label}时不能提交脱敏占位符。")
    } else {
        incoming
    }

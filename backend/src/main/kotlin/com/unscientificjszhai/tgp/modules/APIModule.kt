package com.unscientificjszhai.tgp.modules

import com.unscientificjszhai.tgp.service.AccessLossConfirmationRequired
import com.unscientificjszhai.tgp.service.HistoricalInvalidAccessControlException
import com.unscientificjszhai.tgp.models.AIProvider
import com.unscientificjszhai.tgp.models.AppSettings
import com.unscientificjszhai.tgp.models.InputRichMessage
import com.unscientificjszhai.tgp.models.TelegramRichFormat
import com.unscientificjszhai.tgp.service.HistoricalInvalidHttpToolConfigurationException
import com.unscientificjszhai.tgp.service.HistoricalInvalidMcpConfigurationException
import com.unscientificjszhai.tgp.service.HistoricalInvalidOpenAiBaseUrlConfigurationException
import com.unscientificjszhai.tgp.service.SettingsChangeCoordinator
import com.unscientificjszhai.tgp.service.SettingsRevisionMismatchException
import com.unscientificjszhai.tgp.service.SettingsSnapshot
import com.unscientificjszhai.tgp.service.SettingsUpdateResult
import com.unscientificjszhai.tgp.service.TelegramService
import com.unscientificjszhai.tgp.utils.JsonStructureLimits
import com.unscientificjszhai.tgp.utils.MAX_TELEGRAM_MESSAGE_TEXT_LENGTH
import com.unscientificjszhai.tgp.utils.ResourceLimits
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.bodylimit.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import java.nio.charset.StandardCharsets

private const val SETTINGS_VERSION_HEADER = "X-Settings-Version"

/**
 * 注册应用设置、聊天记录和消息发送的 HTTP API 路由。
 *
 * 该方法会向接收者追加路由，并在处理请求时读写设置、聊天记录和 Telegram 服务。
 *
 * @receiver 已创建且尚未停止的 Ktor 应用实例。
 * @param settingsChangeCoordinator 提供设置读取与条件写入。
 * @param telegramService 提供聊天记录与 Telegram 消息操作。
 */
fun Application.apiModule(
    settingsChangeCoordinator: SettingsChangeCoordinator,
    telegramService: TelegramService,
) {
    routing {
        route("/api") {
            get("/settings") {
                val (snapshot, recoveryFields) = settingsChangeCoordinator.currentSettingsWithRecovery()
                call.response.headers.append(HttpHeaders.ETag, snapshot.revision.toStrongETag())
                call.appendSettingsVersion(settingsChangeCoordinator, snapshot)
                call.response.headers.append(HttpHeaders.CacheControl, "no-store")
                if (recoveryFields.isNotEmpty()) {
                    call.response.headers.append("X-Settings-Recovery", recoveryFields.joinToString(","))
                }
                call.respondCompleteSettings(snapshot.settings)
            }
            route("/settings") {
                install(RequestBodyLimit) { bodyLimit { ResourceLimits.SETTINGS_REQUEST_BYTES } }
                put {
                    call.handleFullSettingsUpdate(settingsChangeCoordinator)
                }
                // 保留既有 POST 路径，且与 PUT 使用相同的严格完整替换契约。
                post {
                    call.handleFullSettingsUpdate(settingsChangeCoordinator)
                }
                patch {
                    val expectedRevision = call.requiredSettingsRevision() ?: return@patch
                    val patch = call.readSettingsJsonObject() ?: return@patch
                    try {
                        patch.validateSettingsPatch()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        call.respondSettingsError(HttpStatusCode.BadRequest, "设置请求格式不合法。")
                        return@patch
                    }
                    val update = call.commitSettingsUpdate(
                        settingsChangeCoordinator = settingsChangeCoordinator,
                        expectedRevision = expectedRevision,
                        replacesHistoricalInvalidAccessControl = (patch["accessControl"] as? JsonObject)?.keys == setOf(
                            "enabled",
                            "rules"
                        ),
                        replacesHistoricalInvalidProxy = "proxy" in patch,
                        replacesHistoricalInvalidMcpServers = patch.explicitlyReplacesHistoricalMcpServers(),
                        replacesHistoricalInvalidOpenAiBaseUrl = patch.explicitlyReplacesHistoricalOpenAiBaseUrl(),
                        replacesHistoricalInvalidHttpToolSettings = patch.explicitlyReplacesHistoricalHttpToolSettings(),
                    ) { current ->
                        current.mergeSettingsPatch(patch)
                    } ?: return@patch
                    call.respondSettingsUpdate(update, settingsChangeCoordinator)
                }
            }
            route("/settings/chat") {
                install(RequestBodyLimit) { bodyLimit { ResourceLimits.CHAT_SETTINGS_REQUEST_BYTES } }
                post {
                    val expectedRevision = call.requiredSettingsRevision() ?: return@post
                    val request = call.readSettingsJsonObject() ?: return@post
                    val chatId = try {
                        request.requireExactKeys(CHAT_SETTINGS_FIELDS)
                        request.getValue("chatId").requireNonNullJsonValue()
                        strictSettingsJson.decodeFromJsonElement<ChatSettingsRequest>(request).chatId
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        call.respondSettingsError(HttpStatusCode.BadRequest, "聊天设置请求格式不合法。")
                        return@post
                    }
                    val update =
                        call.commitSettingsUpdate(settingsChangeCoordinator, expectedRevision) { current ->
                            current.copy(chatId = chatId)
                        } ?: return@post
                    call.respondSettingsUpdate(update, settingsChangeCoordinator)
                }
            }
            route("/send-message") {
                install(RequestBodyLimit) {
                    bodyLimit { call ->
                        val values = call.request.queryParameters.getAll("richformat")
                        if (values?.size == 1 && TelegramRichFormat.fromWireName(values.single()) != null) {
                            ResourceLimits.SEND_RICH_MESSAGE_REQUEST_BYTES
                        } else {
                            ResourceLimits.SEND_MESSAGE_REQUEST_BYTES
                        }
                    }
                }
                post {
                    val formats = call.request.queryParameters.getAll("richformat")
                    val formatValue = formats?.singleOrNull()?.takeUnless(String::isBlank)
                    val richFormat = formatValue?.let(TelegramRichFormat::fromWireName)
                    if ((formats != null && formats.size != 1) || (formatValue != null && richFormat == null)) {
                        call.respondApiInputError("richformat 必须为空或 markdown、html、blocks，且只能指定一次")
                        return@post
                    }
                    val messageField = call.singleCustomFieldName("messagefield", "text") ?: return@post
                    val chatIdField = call.singleCustomFieldName("chatidfield", "chatId") ?: return@post
                    if (messageField.utf8Size() > 64 || chatIdField.utf8Size() > 64) {
                        call.respondApiInputError("自定义字段名过长")
                        return@post
                    }

                    val contentType = call.request.contentType()
                    val (requestChatId, requestContent) = when {
                        contentType.match(ContentType.Application.Json) -> {
                            val json = call.readSendMessageJsonObject() ?: return@post
                            val (chatId, text) = try {
                                json.optionalStringValue(chatIdField) to if (richFormat == TelegramRichFormat.BLOCKS) {
                                    json[messageField].requireRichBlocks()
                                } else {
                                    JsonPrimitive(json.requiredStringValue(messageField))
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: IllegalArgumentException) {
                                call.respondApiInputError("消息请求格式不合法")
                                return@post
                            }
                            chatId to text
                        }

                        contentType.match(ContentType.Application.FormUrlEncoded) -> {
                            // receiveText 避免表单读取器另设字段体积上限；读取过程受路由请求体字节上限保护。
                            val parameters = parseQueryString(call.receiveText())
                            val chatId = parameters[chatIdField]
                            val text = parameters[messageField] ?: ""
                            val content = try {
                                if (richFormat == TelegramRichFormat.BLOCKS) {
                                    JsonStructureLimits.parseToJsonElement(strictSettingsJson, text).requireRichBlocks()
                                } else {
                                    JsonPrimitive(text)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                call.respondApiInputError("blocks 必须是非空 JSON 对象数组")
                                return@post
                            }
                            chatId to content
                        }

                        else -> {
                            call.respond(HttpStatusCode.UnsupportedMediaType)
                            return@post
                        }
                    }

                    val requestText = (requestContent as? JsonPrimitive)?.content
                    if ((requestChatId?.utf8Size() ?: 0) > 64) {
                        call.respondApiInputError("消息或聊天标识超过限制")
                        return@post
                    }
                    if (requestText != null && requestText.isBlank()) {
                        call.respondApiInputError("Message text is required")
                        return@post
                    }
                    if (richFormat == null && checkNotNull(requestText).length > MAX_TELEGRAM_MESSAGE_TEXT_LENGTH) {
                        call.respondApiInputError("Message text exceeds Telegram's 4096 character limit")
                        return@post
                    }

                    try {
                        val snapshot = settingsChangeCoordinator.currentSettingsSnapshot()
                        val chatId = (requestChatId ?: "").ifBlank { snapshot.settings.chatId }
                        if (chatId.isBlank()) {
                            call.respondApiInputError("Chat ID is required")
                            return@post
                        }
                        val response = if (richFormat == null) {
                            telegramService.sendMessageForToken(
                                snapshot.settings.telegramToken,
                                chatId,
                                checkNotNull(requestText)
                            )
                        } else {
                            val content = when (richFormat) {
                                TelegramRichFormat.MARKDOWN -> InputRichMessage(markdown = checkNotNull(requestText))
                                TelegramRichFormat.HTML -> InputRichMessage(html = checkNotNull(requestText))
                                TelegramRichFormat.BLOCKS -> InputRichMessage(blocks = requestContent as JsonArray)
                            }
                            telegramService.sendRichMessageForToken(snapshot.settings.telegramToken, chatId, content)
                        }
                        call.respond(response.status, response.body)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        call.respond(HttpStatusCode.BadGateway, "消息发送失败。")
                    }
                }
            }
            get("/chats") {
                try {
                    val chats = telegramService.getSavedChats()
                    call.respond(chats)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, "获取聊天列表失败。")
                }
            }
            delete("/chats/{id}") {
                val id = call.parameters["id"]
                if (id == null) {
                    call.respond(HttpStatusCode.BadRequest, "Missing chat ID")
                    return@delete
                }
                try {
                    telegramService.deleteChat(id)
                    call.respond(HttpStatusCode.OK)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, "删除聊天记录失败。")
                }
            }
        }
    }
}

/**
 * 注册 API 请求体的固定错误响应。
 *
 * 请求体超过各路由限制时优先响应 `413`；JSON 转换、序列化或其 Ktor 包装失败时响应不含异常详情的 `400`。
 * 此方法应在注册使用请求体的 API 路由前调用一次。
 *
 * @receiver 已创建且尚未停止的 Ktor 应用实例。
 */
internal fun Application.installApiErrorPages() {
    install(StatusPages) {
        exception<PayloadTooLargeException> { call, _ ->
            call.respond(HttpStatusCode.PayloadTooLarge, mapOf("error" to "请求体超过限制。"))
        }
        exception<ContentTransformationException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "请求格式不合法。"))
        }
        exception<SerializationException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "请求格式不合法。"))
        }
        // Ktor 会将部分 JSON 解码失败包装为 BadRequestException；同样不能把包装后的详情返回给客户端。
        exception<BadRequestException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "请求格式不合法。"))
        }
    }
}

private val PRECONDITION_REQUIRED = HttpStatusCode(428, "Precondition Required")
private val STRONG_ETAG = Regex("\"([0-9a-f]{64})\"")

private sealed interface IfMatchResult {
    data object Missing : IfMatchResult
    data object Invalid : IfMatchResult

    /**
     * 解析成功的强实体标签。
     *
     * @property revision 实体标签携带的设置修订值。
     */
    data class Valid(val revision: String) : IfMatchResult
}

private fun Headers.parseSingleStrongETag(): IfMatchResult {
    val values = getAll(HttpHeaders.IfMatch) ?: return IfMatchResult.Missing
    if (values.size != 1) {
        return IfMatchResult.Invalid
    }
    val match = STRONG_ETAG.matchEntire(values.single().trim()) ?: return IfMatchResult.Invalid
    return IfMatchResult.Valid(match.groupValues[1])
}

private fun String.toStrongETag(): String = "\"$this\""

private fun AppSettings.clearSelectedModelWhenProviderOrApiKeyChanges(oldSettings: AppSettings): AppSettings {
    val newAiSettings = ai ?: return this
    val oldAiSettings = oldSettings.ai
    val providerChanged = oldAiSettings?.provider != newAiSettings.provider
    val apiKeyChanged = when (newAiSettings.provider) {
        AIProvider.GEMINI -> oldAiSettings?.geminiApiKey != newAiSettings.geminiApiKey
        AIProvider.OPENAI -> oldAiSettings?.openAiApiKey != newAiSettings.openAiApiKey
    }

    return if (providerChanged || apiKeyChanged) {
        copy(ai = newAiSettings.copy(selectedModel = ""))
    } else {
        this
    }
}

private val strictSettingsJson = Json {
    ignoreUnknownKeys = false
    isLenient = false
    explicitNulls = true
    encodeDefaults = true
}

private suspend fun ApplicationCall.singleCustomFieldName(parameter: String, defaultValue: String): String? {
    val values = request.queryParameters.getAll(parameter) ?: return defaultValue
    if (values.size != 1 || values.single().isBlank()) {
        respondApiInputError("自定义字段名不合法")
        return null
    }
    return values.single()
}

private fun JsonObject.requiredStringValue(field: String): String =
    this[field]?.asStringValue(field)
        ?: throw IllegalArgumentException("$field must be present as a JSON string.")

private fun JsonObject.optionalStringValue(field: String): String? = when (val value = this[field]) {
    null, JsonNull -> null
    else -> value.asStringValue(field)
}

private fun JsonElement.asStringValue(field: String): String =
    (this as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
        ?: throw IllegalArgumentException("$field must be a JSON string.")

/** 仅验证 blocks 的基本形态，不复制 Telegram 的块类型及字段校验。 */
private fun JsonElement?.requireRichBlocks(): JsonArray =
    (this as? JsonArray)?.takeIf { it.isNotEmpty() && it.all { block -> block is JsonObject } }
        ?: throw IllegalArgumentException("blocks 必须是非空 JSON 对象数组")

private suspend fun ApplicationCall.respondApiInputError(message: String) {
    respond(HttpStatusCode.BadRequest, mapOf("error" to message))
}

private val APP_SETTINGS_FIELDS = setOf("telegramToken", "chatId", "proxy", "ai", "accessControl")
private val CHAT_SETTINGS_FIELDS = setOf("chatId")
private val PROXY_SETTINGS_FIELDS = setOf("host", "port", "type", "username", "password")
// 完整替换请求以最近发行版 1.2.0 的字段集合为必填基线。
private val AI_SETTINGS_FIELDS_1_2_0 = setOf(
    "provider",
    "geminiApiKey",
    "openAiApiKey",
    "openAiBaseUrl",
    "selectedModel",
    "agentEnabled",
    "agentChatId",
    "globalContext",
    "autoCleanContextIntervalMinutes",
    "silentContextCleanup",
    "mcpServers",
    "httpToolSettings",
)
private val AI_SETTINGS_FIELDS = AI_SETTINGS_FIELDS_1_2_0 + setOf(
    "openAiFastMode", "openAiTranscriptionModel", "openAiReasoningEffort",
)
private val MCP_SERVER_FIELDS = setOf("name", "url", "headers")
private val HTTP_TOOL_SETTINGS_FIELDS = setOf("enabled", "targets", "requestTimeoutMillis", "maxConcurrentRequests")
private val HTTP_CALL_TARGET_FIELDS = setOf("id", "scheme", "host", "port", "path", "method", "allowedCidrs")

/**
 * 兼容聊天设置更新请求。
 *
 * @property chatId 要保存的 Telegram 聊天标识。
 */
@Serializable
private data class ChatSettingsRequest(val chatId: String)

/**
 * 设置 API 的稳定错误响应。
 *
 * @property error 面向调用方的错误说明。
 */
@Serializable
private data class SettingsErrorResponse(val error: String)

private fun String.utf8Size(): Long = toByteArray(StandardCharsets.UTF_8).size.toLong()

/** 读取并受限解析发送消息请求的原始 JSON 对象；未知字段保留以兼容自定义字段名。 */
private suspend fun ApplicationCall.readSendMessageJsonObject(): JsonObject? = try {
    JsonStructureLimits.parseToJsonElement(strictSettingsJson, receiveText()) as? JsonObject
        ?: throw IllegalArgumentException("Send message request root must be a JSON object.")
} catch (e: CancellationException) {
    throw e
} catch (e: PayloadTooLargeException) {
    throw e
} catch (_: Exception) {
    respondApiInputError("消息请求格式不合法")
    null
}

/** 读取并严格解析设置请求的原始 JSON 对象；不会使用应用全局的宽松 JSON 配置。 */
private suspend fun ApplicationCall.readSettingsJsonObject(): JsonObject? = try {
    JsonStructureLimits.parseToJsonElement(strictSettingsJson, receiveText()) as? JsonObject
        ?: throw IllegalArgumentException("Settings request root must be a JSON object.")
} catch (e: CancellationException) {
    throw e
} catch (e: PayloadTooLargeException) {
    throw e
} catch (_: Exception) {
    respondSettingsError(HttpStatusCode.BadRequest, "设置请求格式不合法。")
    null
}

/** 读取单个强 ETag；缺失或格式不合法时写入安全的结构化错误响应。 */
internal suspend fun ApplicationCall.requiredSettingsRevision(): String? = when (
    val parsed = request.headers.parseSingleStrongETag()
) {
    IfMatchResult.Missing -> {
        respondSettingsError(PRECONDITION_REQUIRED, "必须提供 If-Match 设置修订值。")
        null
    }

    IfMatchResult.Invalid -> {
        respondSettingsError(HttpStatusCode.BadRequest, "If-Match 必须是单个合法强 ETag。")
        null
    }

    is IfMatchResult.Valid -> parsed.revision
}

/** 处理严格完整替换的 PUT 与兼容 POST 设置请求。 */
private suspend fun ApplicationCall.handleFullSettingsUpdate(
    settingsChangeCoordinator: SettingsChangeCoordinator,
) {
    val expectedRevision = requiredSettingsRevision() ?: return
    val request = readSettingsJsonObject() ?: return
    val settings = try {
        request.validateCompleteAppSettings()
        strictSettingsJson.decodeFromJsonElement<AppSettings>(request)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        respondSettingsError(HttpStatusCode.BadRequest, "设置请求格式不合法。")
        return
    }
    val update = commitSettingsUpdate(
        settingsChangeCoordinator = settingsChangeCoordinator,
        expectedRevision = expectedRevision,
        replacesHistoricalInvalidAccessControl = request.containsKey("accessControl"),
        replacesHistoricalInvalidProxy = true,
        replacesHistoricalInvalidMcpServers = true,
        replacesHistoricalInvalidOpenAiBaseUrl = true,
        replacesHistoricalInvalidHttpToolSettings = true,
    ) { current ->
        val ai = settings.ai
        val keepTranscriptionModel = ai != null && current.ai != null &&
                (request["ai"] as? JsonObject)?.containsKey("openAiTranscriptionModel") == false
        settings.copy(
            ai = if (keepTranscriptionModel) ai.copy(openAiTranscriptionModel = current.ai.openAiTranscriptionModel) else ai,
            accessControl = if ("accessControl" in request) settings.accessControl else current.accessControl,
        )
    } ?: return
    respondSettingsUpdate(update, settingsChangeCoordinator)
}

/**
 * 在协调器的锁内提交设置变换，并为 PUT、PATCH 与兼容聊天更新统一应用模型选择。
 */
private suspend fun ApplicationCall.commitSettingsUpdate(
    settingsChangeCoordinator: SettingsChangeCoordinator,
    expectedRevision: String,
    replacesHistoricalInvalidMcpServers: Boolean = false,
    replacesHistoricalInvalidOpenAiBaseUrl: Boolean = false,
    replacesHistoricalInvalidHttpToolSettings: Boolean = false,
    replacesHistoricalInvalidAccessControl: Boolean = false,
    replacesHistoricalInvalidProxy: Boolean = false,
    transform: (AppSettings) -> AppSettings,
): SettingsUpdateResult? {
    val update = try {
        settingsChangeCoordinator.updateSettings(
            expectedRevision = expectedRevision,
            replacesHistoricalInvalidAccessControl = replacesHistoricalInvalidAccessControl,
            replacesHistoricalInvalidProxy = replacesHistoricalInvalidProxy,
            replacesHistoricalInvalidMcpServers = replacesHistoricalInvalidMcpServers,
            replacesHistoricalInvalidOpenAiBaseUrl = replacesHistoricalInvalidOpenAiBaseUrl,
            replacesHistoricalInvalidHttpToolSettings = replacesHistoricalInvalidHttpToolSettings,
        ) { current ->
            transform(current)
                .resolveRedactedSecrets(current)
                .clearSelectedModelWhenProviderOrApiKeyChanges(current)
                .also { proposed ->
                    application.attributes.getOrNull(accessControlServiceKey)?.requireConfirmation(
                        proposed.accessControl, peerIp(), accessLossConfirmed(),
                    )
                }
        }
    } catch (_: AccessLossConfirmationRequired) {
        respondAccessLossConfirmation()
        return null
    } catch (_: HistoricalInvalidAccessControlException) {
        respondSettingsError(HttpStatusCode.Conflict, "历史访问限制需要在本次请求中完整替换。")
        return null
    } catch (_: java.io.IOException) {
        respondSettingsError(HttpStatusCode.ServiceUnavailable, "文件操作失败。")
        return null
    } catch (_: SettingsRevisionMismatchException) {
        respondSettingsError(HttpStatusCode.PreconditionFailed, "设置已被其他操作修改。")
        return null
    } catch (_: HistoricalInvalidMcpConfigurationException) {
        respondSettingsError(HttpStatusCode.Conflict, "历史 MCP 配置需要在本次请求中显式替换。")
        return null
    } catch (_: HistoricalInvalidOpenAiBaseUrlConfigurationException) {
        respondSettingsError(HttpStatusCode.Conflict, "历史 OpenAI 基础地址需要在本次请求中显式替换。")
        return null
    } catch (_: HistoricalInvalidHttpToolConfigurationException) {
        respondSettingsError(HttpStatusCode.Conflict, "历史 HTTP 工具配置需要在本次请求中显式替换。")
        return null
    } catch (_: IllegalArgumentException) {
        respondSettingsError(HttpStatusCode.BadRequest, "设置内容不合法。")
        return null
    } catch (_: IllegalStateException) {
        respondSettingsError(HttpStatusCode.Conflict, "设置存储需要恢复后重试。")
        return null
    }

    return update
}

/** 返回提交后的完整设置及其用于下一次条件写入的强 ETag。 */
private suspend fun ApplicationCall.respondSettingsUpdate(
    update: SettingsUpdateResult,
    settingsChangeCoordinator: SettingsChangeCoordinator,
) {
    response.headers.append(HttpHeaders.ETag, update.current.revision.toStrongETag())
    appendSettingsVersion(settingsChangeCoordinator, update.current)
    respondCompleteSettings(update.current.settings, HttpStatusCode.OK)
}

private fun ApplicationCall.appendSettingsVersion(
    settingsChangeCoordinator: SettingsChangeCoordinator,
    snapshot: SettingsSnapshot,
) {
    response.headers.append(
        SETTINGS_VERSION_HEADER,
        "${settingsChangeCoordinator.settingsEpoch}:${snapshot.generation}",
    )
}

/** 使用完整严格 JSON 表示返回脱敏后的设置，使响应可作为下一次 PUT 的完整请求体。 */
private suspend fun ApplicationCall.respondCompleteSettings(
    settings: AppSettings,
    status: HttpStatusCode = HttpStatusCode.OK
) {
    respondText(
        strictSettingsJson.encodeToString(settings.redactSecretsForApiResponse()),
        ContentType.Application.Json,
        status,
    )
}

/** 返回不包含请求体、密钥或异常文本的结构化设置错误。 */
private suspend fun ApplicationCall.respondSettingsError(status: HttpStatusCode, message: String) {
    respond(status, SettingsErrorResponse(message))
}

private fun JsonObject.validateCompleteAppSettings() {
    require(keys == APP_SETTINGS_FIELDS || keys == APP_SETTINGS_FIELDS - "accessControl")
    this["accessControl"]?.requireJsonObject()?.validateCompleteAccessControl()
    getValue("telegramToken").requireNonNullJsonValue()
    getValue("chatId").requireNonNullJsonValue()
    validateNullableObject("proxy", JsonObject::validateCompleteProxySettings)
    validateNullableObject("ai", JsonObject::validateCompleteAiSettings)
}

private fun JsonObject.validateCompleteAccessControl() {
    requireExactKeys(setOf("enabled", "rules"))
    getValue("enabled").requireNonNullJsonValue()
    getValue("rules").requireJsonArray().forEach(JsonElement::requireNonNullJsonValue)
}

private fun JsonObject.validateCompleteProxySettings() {
    requireExactKeys(PROXY_SETTINGS_FIELDS)
    getValue("host").requireNonNullJsonValue()
    getValue("port").requireNonNullJsonValue()
    getValue("type").requireNonNullJsonValue()
    // 用户名和密码可以显式为 null，表示不提供代理认证。
}

private fun JsonObject.validateCompleteAiSettings() {
    require(keys.containsAll(AI_SETTINGS_FIELDS_1_2_0))
    getValue("httpToolSettings").requireJsonObject().requireExactKeys(HTTP_TOOL_SETTINGS_FIELDS)
    validateAiSettingsFields()
}

private fun JsonObject.validateCompleteMcpServer() {
    requireExactKeys(MCP_SERVER_FIELDS)
    getValue("name").requireNonNullJsonValue()
    getValue("url").requireNonNullJsonValue()
    getValue("headers").requireJsonObject().validateHeaders()
}

private fun JsonObject.validateCompleteHttpCallTarget() {
    requireExactKeys(HTTP_CALL_TARGET_FIELDS)
    values.forEach(JsonElement::requireNonNullJsonValue)
}

private fun JsonObject.validateSettingsPatch() {
    requireKnownKeys(APP_SETTINGS_FIELDS)
    forEach { (field, value) ->
        when (field) {
            "accessControl" -> value.requireJsonObject().validateCompleteAccessControl()
            "telegramToken", "chatId" -> value.requireNonNullJsonValue()
            "proxy" -> value.validateNullablePatchObject(JsonObject::validateProxySettingsPatch)
            "ai" -> value.validateNullablePatchObject(JsonObject::validateAiSettingsFields)
        }
    }
}

private fun JsonObject.validateProxySettingsPatch() {
    requireKnownKeys(PROXY_SETTINGS_FIELDS)
    forEach { (field, value) ->
        if (field !in setOf("username", "password")) {
            value.requireNonNullJsonValue()
        }
    }
}

private fun JsonObject.validateAiSettingsFields() {
    requireKnownKeys(AI_SETTINGS_FIELDS)
    forEach { (field, value) ->
        when (field) {
            "openAiFastMode" -> require(
                value is JsonPrimitive && !value.isString && value.content.toBooleanStrictOrNull() != null
            )
            "openAiTranscriptionModel", "openAiReasoningEffort" -> require(value is JsonPrimitive && value.isString)
            "mcpServers" -> value.requireJsonArray().forEach { it.requireJsonObject().validateCompleteMcpServer() }
            "httpToolSettings" -> value.requireJsonObject().validateHttpToolSettingsPatch()
            else -> value.requireNonNullJsonValue()
        }
    }
}

private fun JsonObject.validateHttpToolSettingsPatch() {
    requireKnownKeys(HTTP_TOOL_SETTINGS_FIELDS)
    forEach { (field, value) ->
        if (field == "targets") {
            value.requireJsonArray().forEach { it.requireJsonObject().validateCompleteHttpCallTarget() }
        } else {
            value.requireNonNullJsonValue()
        }
    }
}

private fun JsonObject.validateHeaders() {
    values.forEach(JsonElement::requireNonNullJsonValue)
}

private fun AppSettings.mergeSettingsPatch(patch: JsonObject): AppSettings {
    val current = strictSettingsJson.encodeToJsonElement(this).jsonObject
    val merged = current.mergePatch(patch, APP_SETTINGS_NESTED_FIELDS)
    merged.validateCompleteAppSettings()
    return strictSettingsJson.decodeFromJsonElement<AppSettings>(merged).also { proposed ->
        proposed.requireSafeInheritedConnectionCredentials(
            current = this,
            inheritsProxyPassword = (patch["proxy"] as? JsonObject)?.containsKey("password") != true,
            inheritsOpenAiApiKey = (patch["ai"] as? JsonObject)?.containsKey("openAiApiKey") != true,
        )
    }
}

private val APP_SETTINGS_NESTED_FIELDS = setOf("proxy", "ai")
private val AI_SETTINGS_NESTED_FIELDS = setOf("httpToolSettings")

private fun JsonObject.mergePatch(patch: JsonObject, nestedFields: Set<String>): JsonObject = buildJsonObject {
    this@mergePatch.forEach { (key, value) -> put(key, value) }
    patch.forEach { (key, patchValue) ->
        val currentValue = this@mergePatch[key]
        if (key in nestedFields && currentValue is JsonObject && patchValue is JsonObject) {
            val nested = when (key) {
                "ai" -> currentValue.mergePatch(patchValue, AI_SETTINGS_NESTED_FIELDS)
                else -> currentValue.mergePatch(patchValue, emptySet())
            }
            put(key, nested)
        } else {
            put(key, patchValue)
        }
    }
}

private fun JsonObject.validateNullableObject(field: String, validator: JsonObject.() -> Unit) {
    val value = getValue(field)
    if (value !is JsonNull) {
        value.requireJsonObject().validator()
    }
}

private fun JsonElement.validateNullablePatchObject(validator: JsonObject.() -> Unit) {
    if (this !is JsonNull) {
        requireJsonObject().validator()
    }
}

private fun JsonObject.requireExactKeys(expected: Set<String>) {
    require(keys == expected) { "Settings object fields are incomplete or unknown." }
}

private fun JsonObject.requireKnownKeys(expected: Set<String>) {
    require(keys.all(expected::contains)) { "Settings object contains unknown fields." }
}

private fun JsonElement.requireJsonObject(): JsonObject = this as? JsonObject
    ?: throw IllegalArgumentException("Settings field must be an object.")

private fun JsonElement.requireJsonArray(): JsonArray = this as? JsonArray
    ?: throw IllegalArgumentException("Settings field must be an array.")

private fun JsonElement.requireNonNullJsonValue() {
    require(this !is JsonNull) { "Settings field must not be null." }
}

private fun JsonObject.explicitlyReplacesHistoricalMcpServers(): Boolean =
    when (val ai = this["ai"]) {
        is JsonNull -> true
        is JsonObject -> ai.containsKey("mcpServers")
        else -> false
    }

private fun JsonObject.explicitlyReplacesHistoricalOpenAiBaseUrl(): Boolean =
    when (val ai = this["ai"]) {
        is JsonNull -> true
        is JsonObject -> ai.containsKey("openAiBaseUrl")
        else -> false
    }

private fun JsonObject.explicitlyReplacesHistoricalHttpToolSettings(): Boolean =
    when (val ai = this["ai"]) {
        is JsonNull -> true
        is JsonObject -> ai.containsKey("httpToolSettings")
        else -> false
    }

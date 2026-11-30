package com.unscientificjszhai.tgp.modules

import com.unscientificjszhai.tgp.RELEASE_1_2_0_SETTINGS_JSON
import com.unscientificjszhai.tgp.models.*
import com.unscientificjszhai.tgp.service.SettingsChangeCoordinator
import com.unscientificjszhai.tgp.service.replaceSettingsForTest
import com.unscientificjszhai.tgp.service.TelegramApiResponse
import com.unscientificjszhai.tgp.service.TelegramService
import com.unscientificjszhai.tgp.service.ai.agent.ModelSwitchBarrier
import com.unscientificjszhai.tgp.utils.JsonStructureLimits
import com.unscientificjszhai.tgp.utils.MAX_TELEGRAM_MESSAGE_TEXT_LENGTH
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.testing.*
import io.ktor.utils.io.*
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.serialization.json.*
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

private val completeSettingsJson = Json {
    encodeDefaults = true
    explicitNulls = true
}

/**
 * 设置 HTTP API 的测试设计。
 */
class APIModuleTest {
    @Test
    fun `rich formats preserve mapped content and upstream responses without fallback`() =
        withTestApi { settings, telegram, _ ->
            settings.updateSettings { it.copy(telegramToken = "100:test", chatId = "default") }
            val bodies = mutableListOf<InputRichMessage>()
            coEvery { telegram.sendRichMessageForToken(any(), any(), capture(bodies), any()) } returns
                    TelegramApiResponse(HttpStatusCode.BadRequest, """{"ok":false,"description":"format rejected"}""")
            val cases = listOf(
                "markdown" to "\"# 标题\"",
                "html" to "\"<h1>标题</h1>\"",
                "blocks" to """[{"type":"paragraph","text":"标题","future_field":true}]""",
            )
            for ((format, body) in cases) {
                client.post("/api/send-message?richformat=$format&messagefield=body&chatidfield=target") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"body":$body,"target":"42"}""")
                }.apply {
                    assertEquals(HttpStatusCode.BadRequest, status)
                    assertTrue(bodyAsText().contains("format rejected"))
                }
            }
            assertEquals("# 标题", bodies[0].markdown)
            assertEquals("<h1>标题</h1>", bodies[1].html)
            assertTrue(bodies[2].blocks.toString().contains("future_field"))
            client.post("/api/send-message?richformat=blocks&messagefield=body") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(listOf("body" to """[{"type":"paragraph","text":"hello + 世界"}]""").formUrlEncode())
            }
            assertTrue(bodies.last().blocks.toString().contains("hello + 世界"))
            coVerify(exactly = 1) { telegram.sendRichMessageForToken("100:test", "default", any(), null) }
            coVerify(exactly = 0) { telegram.sendMessageForToken(any(), any(), any(), any()) }
        }

    @Test
    fun `rich requests preserve multibyte content above plain limits for json and forms`() =
        withTestApi { settings, telegram, _ ->
            settings.updateSettings { it.copy(telegramToken = "100:test", chatId = "42") }
            coEvery { telegram.sendRichMessageForToken(any(), any(), any(), any()) } returns TelegramApiResponse(
                HttpStatusCode.OK,
                """{"ok":true}"""
            )
            val text = "字".repeat(24000)
            val json = Json.encodeToString(mapOf("text" to text))
            for ((type, body) in listOf(
                ContentType.Application.Json to json,
                ContentType.Application.FormUrlEncoded to listOf("text" to text).formUrlEncode()
            )) {
                assertEquals(HttpStatusCode.OK, client.post("/api/send-message?richformat=markdown") {
                    contentType(type)
                    setBody(body)
                }.status)
            }
            coVerify(exactly = 2) {
                telegram.sendRichMessageForToken(
                    "100:test",
                    "42",
                    match { it.markdown == text },
                    null
                )
            }
        }

    /** 验证三种富格式的请求体字节上限，边界可投递，超限在解析前拒绝，且不依赖 Content-Length。 */
    @Test
    fun `rich requests enforce byte boundary with and without content length`() =
        withTestApi { settings, telegram, _ ->
            settings.updateSettings { it.copy(telegramToken = "100:test", chatId = "42") }
            coEvery { telegram.sendRichMessageForToken(any(), any(), any(), any()) } returns
                    TelegramApiResponse(HttpStatusCode.OK, """{"ok":true}""")
            val limit = 1024 * 1024
            for (format in listOf("markdown", "html", "blocks")) {
                val text = if (format == "blocks") """[{"type":"paragraph","text":"字"}]""" else "字"
                val content = if (format == "blocks") Json.parseToJsonElement(text) else JsonPrimitive(text)
                val jsonBody = buildJsonObject { put("text", content) }.toString()
                val formBody = listOf("text" to text).formUrlEncode() + "&padding="
                for ((type, prefix) in listOf(
                    ContentType.Application.Json to jsonBody,
                    ContentType.Application.FormUrlEncoded to formBody,
                )) {
                    val bodyAtLimit = prefix + " ".repeat(limit - prefix.encodeToByteArray().size)
                    for (includeContentLength in listOf(true, false)) {
                        for (extraBytes in listOf(0, 1)) {
                            // JSON 末尾多出的 x 同时验证超限响应优先于语法错误。
                            val bytes = (bodyAtLimit + "x".repeat(extraBytes)).encodeToByteArray()
                            val context = "$format, $type, Content-Length=$includeContentLength, extra=$extraBytes"
                            assertEquals(limit + extraBytes, bytes.size, context)
                            client.post("/api/send-message?richformat=$format") {
                                contentType(type)
                                setBody(object : OutgoingContent.ReadChannelContent() {
                                    override val contentLength: Long? =
                                        bytes.size.toLong().takeIf { includeContentLength }

                                    override fun readFrom(): ByteReadChannel = ByteReadChannel(bytes)
                                })
                            }.apply {
                                if (extraBytes == 0) {
                                    assertEquals(HttpStatusCode.OK, status, context)
                                } else {
                                    assertEquals(HttpStatusCode.PayloadTooLarge, status, context)
                                    assertEquals(
                                        "请求体超过限制。",
                                        Json.parseToJsonElement(bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content,
                                        context,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            coVerify(exactly = 4) {
                telegram.sendRichMessageForToken("100:test", "42", InputRichMessage(markdown = "字"), null)
            }
            coVerify(exactly = 4) {
                telegram.sendRichMessageForToken("100:test", "42", InputRichMessage(html = "字"), null)
            }
            coVerify(exactly = 4) {
                telegram.sendRichMessageForToken(
                    "100:test", "42",
                    InputRichMessage(blocks = Json.parseToJsonElement("""[{"type":"paragraph","text":"字"}]""").jsonArray),
                    null,
                )
            }
            coVerify(exactly = 12) { telegram.sendRichMessageForToken(any(), any(), any(), any()) }
            coVerify(exactly = 0) { telegram.sendMessageForToken(any(), any(), any(), any()) }
        }

    @Test
    fun `rich format rejects unknown duplicate and invalid block shapes before delivery`() =
        withTestApi { _, telegram, _ ->
            for (query in listOf("richformat=Markdown", "richformat=null", "richformat=markdown&richformat=html")) {
                assertEquals(HttpStatusCode.BadRequest, client.post("/api/send-message?$query") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"text":"hello"}""")
                }.status)
            }
            for (value in listOf("[]", "[null]", "[1]", "[[]]", "{}", "null", "\"[]\"")) {
                assertEquals(HttpStatusCode.BadRequest, client.post("/api/send-message?richformat=blocks") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"text":$value}""")
                }.status)
            }
            assertEquals(HttpStatusCode.BadRequest, client.post("/api/send-message?richformat=blocks") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody("text=not-json")
            }.status)
            coVerify(exactly = 0) { telegram.sendRichMessageForToken(any(), any(), any(), any()) }
        }

    @Test
    fun `empty and blank rich format preserve ordinary requests`() = withTestApi { settings, telegram, _ ->
        settings.updateSettings { it.copy(telegramToken = "100:test", chatId = "42") }
        coEvery {
            telegram.sendMessageForToken(
                any(),
                any(),
                any(),
                any()
            )
        } returns TelegramApiResponse(HttpStatusCode.OK, """{"ok":true}""")
        for (query in listOf("", "?richformat=", "?richformat=%20")) {
            assertEquals(HttpStatusCode.OK, client.post("/api/send-message$query") {
                contentType(ContentType.Application.Json)
                setBody("""{"text":"**raw**"}""")
            }.status)
        }
        coVerify(exactly = 3) { telegram.sendMessageForToken("100:test", "42", "**raw**", null) }
        coVerify(exactly = 0) { telegram.sendRichMessageForToken(any(), any(), any(), any()) }
    }


    /**
     * 验证发送消息接口拒绝非字符串 JSON 文本及损坏 JSON，且不会调用 Telegram。
     */
    @Test
    fun `send message rejects invalid JSON text without calling Telegram`() = withTestApi { _, telegramService, _ ->
        val invalidBodies = listOf(
            "{}",
            "[]",
            "null",
            """{"text":null}""",
            """{"text":{}}""",
            """{"text":[]}""",
            """{"text":1}""",
            """{"text":true}""",
            """{"text":""",
        )

        invalidBodies.forEach { body ->
            client.post("/api/send-message") {
                contentType(ContentType.Application.Json)
                setBody(body)
            }.apply {
                assertEquals(HttpStatusCode.BadRequest, status)
                assertSafeErrorBody(bodyAsText())
            }
        }
        coVerify(exactly = 0) { telegramService.sendMessage(any(), any(), any()) }
        coVerify(exactly = 0) { telegramService.sendMessageForToken(any(), any(), any(), any()) }
    }

    /** 验证深层未知 JSON 在 DTO 字段读取前受结构限制保护，且不会投递消息。 */
    @Test
    fun `send message rejects deep unknown JSON before delivery`() = withTestApi { _, telegramService, _ ->
        val deepJson = buildString {
            append("""{"text":"ignored","unknown":""")
            repeat(JsonStructureLimits.MAX_DEPTH + 1) { append('[') }
            append('0')
            repeat(JsonStructureLimits.MAX_DEPTH + 1) { append(']') }
            append('}')
        }
        assertTrue(deepJson.encodeToByteArray().size < 64 * 1024)

        client.post("/api/send-message") {
            contentType(ContentType.Application.Json)
            setBody(deepJson)
        }.apply {
            assertEquals(HttpStatusCode.BadRequest, status)
            assertSafeErrorBody(bodyAsText())
        }

        coVerify(exactly = 0) { telegramService.sendMessageForToken(any(), any(), any(), any()) }
        coVerify(exactly = 0) { telegramService.sendMessage(any(), any(), any()) }
    }

    /**
     * 验证发送消息接口保留表单和自定义字段名兼容性，同时拒绝重复或空的字段名参数。
     */
    @Test
    fun `send message supports custom fields but rejects invalid custom field parameters`() =
        withTestApi { repository, telegramService, _ ->
            repository.updateSettings { it.copy(telegramToken = "100:custom-token") }
            coEvery { telegramService.sendMessageForToken(any(), any(), any(), any()) } returns TelegramApiResponse(
                HttpStatusCode.OK,
                """{"ok":true}""",
            )

            client.post("/api/send-message?messagefield=body&chatidfield=target") {
                contentType(ContentType.Application.Json)
                setBody("""{"body":"json message","target":"json chat"}""")
            }.apply {
                assertEquals(HttpStatusCode.OK, status)
            }
            client.post("/api/send-message?messagefield=body&chatidfield=target") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody("body=form+message&target=form+chat")
            }.apply {
                assertEquals(HttpStatusCode.OK, status)
            }
            coVerify(exactly = 1) {
                telegramService.sendMessageForToken("100:custom-token", "json chat", "json message", null)
            }
            coVerify(exactly = 1) {
                telegramService.sendMessageForToken("100:custom-token", "form chat", "form message", null)
            }

            repository.updateSettings { it.copy(telegramToken = "100:token-a", chatId = "chat-a") }
            client.post("/api/send-message") {
                contentType(ContentType.Application.Json)
                setBody("""{"text":"default chat message","chatId":null}""")
            }.apply {
                assertEquals(HttpStatusCode.OK, status)
            }
            coVerify(exactly = 1) {
                telegramService.sendMessageForToken("100:token-a", "chat-a", "default chat message", null)
            }

            listOf(
                "/api/send-message?messagefield=",
                "/api/send-message?chatidfield=",
                "/api/send-message?messagefield=one&messagefield=two",
                "/api/send-message?chatidfield=one&chatidfield=two",
            ).forEach { url ->
                client.post(url) {
                    contentType(ContentType.Application.Json)
                    setBody("""{"text":"ignored"}""")
                }.apply {
                    assertEquals(HttpStatusCode.BadRequest, status)
                }
            }
            coVerify(exactly = 3) { telegramService.sendMessageForToken(any(), any(), any(), any()) }
            coVerify(exactly = 0) { telegramService.sendMessage(any(), any(), any()) }
        }

    /** 验证发送消息接口按 UTF-16 code unit 执行 Telegram 单条文本上限，且不会自动分片。 */
    @Test
    fun `send message enforces Telegram UTF-16 text length without splitting`() =
        withTestApi { repository, telegramService, _ ->
            repository.updateSettings { it.copy(telegramToken = "100:length-token", chatId = "length-chat") }
            coEvery { telegramService.sendMessageForToken(any(), any(), any(), any()) } returns TelegramApiResponse(
                HttpStatusCode.OK,
                """{"ok":true}""",
            )
            val bmpAtLimit = "x".repeat(MAX_TELEGRAM_MESSAGE_TEXT_LENGTH)
            val emojiAtLimit = "😀".repeat(MAX_TELEGRAM_MESSAGE_TEXT_LENGTH / 2)
            val bmpOverLimit = "x".repeat(MAX_TELEGRAM_MESSAGE_TEXT_LENGTH + 1)
            val emojiOverLimit = emojiAtLimit + "x"
            assertEquals(MAX_TELEGRAM_MESSAGE_TEXT_LENGTH, bmpAtLimit.length)
            assertEquals(MAX_TELEGRAM_MESSAGE_TEXT_LENGTH, emojiAtLimit.length)
            assertEquals(MAX_TELEGRAM_MESSAGE_TEXT_LENGTH + 1, bmpOverLimit.length)
            assertEquals(MAX_TELEGRAM_MESSAGE_TEXT_LENGTH + 1, emojiOverLimit.length)

            listOf(bmpAtLimit, emojiAtLimit).forEach { text ->
                client.post("/api/send-message") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"text":${Json.encodeToString(text)}}""")
                }.apply {
                    assertEquals(HttpStatusCode.OK, status)
                }
            }
            listOf(bmpOverLimit, emojiOverLimit).forEach { text ->
                client.post("/api/send-message") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"text":${Json.encodeToString(text)}}""")
                }.apply {
                    assertEquals(HttpStatusCode.BadRequest, status)
                    assertSafeErrorBody(bodyAsText())
                }
            }

            coVerify(exactly = 1) {
                telegramService.sendMessageForToken("100:length-token", "length-chat", bmpAtLimit, null)
            }
            coVerify(exactly = 1) {
                telegramService.sendMessageForToken("100:length-token", "length-chat", emojiAtLimit, null)
            }
            coVerify(exactly = 0) {
                telegramService.sendMessageForToken("100:length-token", "length-chat", bmpOverLimit, null)
            }
            coVerify(exactly = 0) {
                telegramService.sendMessageForToken("100:length-token", "length-chat", emojiOverLimit, null)
            }
            coVerify(exactly = 0) { telegramService.sendMessage(any(), any(), any()) }
        }

    /** 验证超出路由请求体限制时，`413` 错误优先于 JSON 解析。 */
    @Test
    fun `send message body limit returns a fixed payload too large response`() = withTestApi { _, telegramService, _ ->
        for (query in listOf("", "?richformat=", "?richformat=%20")) {
            client.post("/api/send-message$query") {
                contentType(ContentType.Application.Json)
                setBody("""{"text":"${"x".repeat(65 * 1024)}"}""")
            }.apply {
                assertEquals(HttpStatusCode.PayloadTooLarge, status)
                assertEquals(
                    "请求体超过限制。",
                    Json.parseToJsonElement(bodyAsText()).jsonObject["error"]?.toString()?.trim('"')
                )
            }
        }
        coVerify(exactly = 0) { telegramService.sendMessage(any(), any(), any()) }
        coVerify(exactly = 0) { telegramService.sendMessageForToken(any(), any(), any(), any()) }
        coVerify(exactly = 0) { telegramService.sendRichMessageForToken(any(), any(), any(), any()) }
    }

    /** 验证所有设置写入入口均拒绝超限字段或请求体，且不改变持久化状态。 */
    @Test
    fun `settings write routes enforce resource limits without side effects`() =
        withTestApi { repository, _, configFile ->
            val original = AppSettings(telegramToken = "100:original", chatId = "old-chat", ai = AISettings())
            repository.replaceSettingsForTest(original)
            val originalContent = configFile.readText()
            val oversizedContext = "密".repeat(21_846)

            client.put("/api/settings") {
                header(HttpHeaders.IfMatch, currentSettingsETag())
                contentType(ContentType.Application.Json)
                setBody(completeSettingsJson.encodeToString(original.copy(ai = original.ai!!.copy(globalContext = oversizedContext))))
            }.apply { assertEquals(HttpStatusCode.BadRequest, status) }
            client.post("/api/settings") {
                header(HttpHeaders.IfMatch, currentSettingsETag())
                contentType(ContentType.Application.Json)
                setBody(completeSettingsJson.encodeToString(original.copy(telegramToken = "密".repeat(86))))
            }.apply { assertEquals(HttpStatusCode.BadRequest, status) }
            client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, currentSettingsETag())
                contentType(ContentType.Application.Json)
                setBody("""{"ai":{"globalContext":"$oversizedContext"}}""")
            }.apply { assertEquals(HttpStatusCode.BadRequest, status) }
            client.post("/api/settings/chat") {
                header(HttpHeaders.IfMatch, currentSettingsETag())
                contentType(ContentType.Application.Json)
                setBody("""{"chatId":"${"密".repeat(22)}"}""")
            }.apply { assertEquals(HttpStatusCode.BadRequest, status) }
            client.put("/api/settings") {
                header(HttpHeaders.IfMatch, currentSettingsETag())
                contentType(ContentType.Application.Json)
                setBody("""{"telegramToken":"${"x".repeat(513 * 1024)}"}""")
            }.apply { assertEquals(HttpStatusCode.PayloadTooLarge, status) }

            assertEquals(original, repository.settingsFlow.value)
            assertEquals(originalContent, configFile.readText())
        }

    /** 深层设置 JSON 必须在 DTO 解码前返回受控 400，且不能改变已有设置。 */
    @Test
    fun `settings API rejects deep raw JSON before DTO decode`() = withTestApi { repository, _, configFile ->
        val original = AppSettings(telegramToken = "100:original")
        repository.replaceSettingsForTest(original)
        val originalContent = configFile.readText()
        val deepJson = buildString {
            repeat(65) { append("{\"next\":") }
            append("\"leaf\"")
            repeat(65) { append('}') }
        }

        client.put("/api/settings") {
            header(HttpHeaders.IfMatch, currentSettingsETag())
            contentType(ContentType.Application.Json)
            setBody(deepJson)
        }.apply {
            assertEquals(HttpStatusCode.BadRequest, status)
            assertSafeErrorBody(bodyAsText())
        }

        assertEquals(original, repository.settingsFlow.value)
        assertEquals(originalContent, configFile.readText())
    }

    /**
     * 验证设置 API 的读写设计。
     *
     * 验证写入的完整设置可通过读取接口无损获取。
     */
    @Test
    fun testSettingsApi() = withTestApi { repository, _, _ ->
        val testSettings = AppSettings(
            telegramToken = "api_token",
            chatId = "456",
            proxy = null,
            ai = AISettings(
                geminiApiKey = "test_gemini_key",
                agentEnabled = true,
                agentChatId = "456",
                globalContext = "system prompt",
            ),
        )

        val expectedRedacted = testSettings.copy(
            telegramToken = REDACTED_SECRET_VALUE,
            ai = testSettings.ai!!.copy(geminiApiKey = REDACTED_SECRET_VALUE),
        )
        val revision = currentSettingsETag()
        client.put("/api/settings") {
            header(HttpHeaders.IfMatch, revision)
            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            setBody(completeSettingsJson.encodeToString(testSettings))
        }.apply {
            assertEquals(HttpStatusCode.OK, status)
            assertEquals(expectedRedacted, Json.decodeFromString<AppSettings>(bodyAsText()))
            assertEquals(
                "\"${repository.currentSettingsSnapshot().revision}\"",
                headers[HttpHeaders.ETag],
            )
        }

        client.get("/api/settings").apply {
            assertEquals(HttpStatusCode.OK, status)
            assertEquals(
                "\"${repository.currentSettingsSnapshot().revision}\"",
                headers[HttpHeaders.ETag],
            )
            val receivedSettings = Json.decodeFromString<AppSettings>(bodyAsText())

            assertEquals(REDACTED_SECRET_VALUE, receivedSettings.telegramToken)
            assertEquals("456", receivedSettings.chatId)
            assertEquals(true, receivedSettings.ai?.agentEnabled)
            assertEquals(REDACTED_SECRET_VALUE, receivedSettings.ai?.geminiApiKey)
            assertEquals("system prompt", receivedSettings.ai?.globalContext)
        }
        assertEquals(testSettings, repository.settingsFlow.value)
    }

    @Test
    fun `settings response versions distinguish ABA and restarted coordinators`() =
        withTestApi { repository, _, configFile ->
            val initial = client.get("/api/settings")
            val original = completeSettingsJson.decodeFromString<AppSettings>(initial.bodyAsText())
            val initialTag = assertNotNull(initial.headers[HttpHeaders.ETag])
            val initialVersion = assertNotNull(initial.headers["X-Settings-Version"])
            assertEquals("${repository.settingsEpoch}:0", initialVersion)

            val changed = client.put("/api/settings") {
                header(HttpHeaders.IfMatch, initialTag)
                contentType(ContentType.Application.Json)
                setBody(completeSettingsJson.encodeToString(original.copy(chatId = "changed")))
            }
            assertEquals(HttpStatusCode.OK, changed.status)
            assertEquals("${repository.settingsEpoch}:1", changed.headers["X-Settings-Version"])

            val restored = client.put("/api/settings") {
                header(HttpHeaders.IfMatch, assertNotNull(changed.headers[HttpHeaders.ETag]))
                contentType(ContentType.Application.Json)
                setBody(completeSettingsJson.encodeToString(original))
            }
            assertEquals(HttpStatusCode.OK, restored.status)
            assertEquals(initialTag, restored.headers[HttpHeaders.ETag])
            assertEquals("${repository.settingsEpoch}:2", restored.headers["X-Settings-Version"])

            val final = client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, initialTag)
                contentType(ContentType.Application.Json)
                setBody("""{"chatId":"final"}""")
            }
            assertEquals(HttpStatusCode.OK, final.status)
            assertEquals("${repository.settingsEpoch}:3", final.headers["X-Settings-Version"])

            val restarted = SettingsChangeCoordinator.forTesting(configFile, ModelSwitchBarrier())
            assertNotEquals(repository.settingsEpoch, restarted.settingsEpoch)
            assertEquals(0L, restarted.currentSettingsSnapshot().generation)
        }

    /**
     * 验证完整设置写入强制使用单个强 ETag，且过期请求不会提交。
     */
    @Test
    fun `settings API enforces strong If-Match preconditions`() = withTestApi { repository, _, configFile ->
        val requested = AppSettings(telegramToken = "100:requested")

        client.put("/api/settings") {
            contentType(ContentType.Application.Json)
            setBody(completeSettingsJson.encodeToString(requested))
        }.apply {
            assertEquals(HttpStatusCode(428, "Precondition Required"), status)
        }

        listOf(
            "W/\"${repository.currentSettingsSnapshot().revision}\"",
            "\"${repository.currentSettingsSnapshot().revision}\", \"other\"",
            "\"not-a-sha256\"",
        ).forEach { invalid ->
            client.put("/api/settings") {
                header(HttpHeaders.IfMatch, invalid)
                contentType(ContentType.Application.Json)
                setBody(completeSettingsJson.encodeToString(requested))
            }.apply {
                assertEquals(HttpStatusCode.BadRequest, status)
            }
        }

        val staleETag = currentSettingsETag()
        repository.updateSettings { it.copy(chatId = "concurrent-chat") }
        val contentBeforeStaleWrite = configFile.readText()
        client.put("/api/settings") {
            header(HttpHeaders.IfMatch, staleETag)
            contentType(ContentType.Application.Json)
            setBody(completeSettingsJson.encodeToString(requested))
        }.apply {
            assertEquals(HttpStatusCode.PreconditionFailed, status)
        }

        assertEquals("concurrent-chat", repository.settingsFlow.value.chatId)
        assertEquals(contentBeforeStaleWrite, configFile.readText())
    }

    /**
     * 验证聊天局部更新会使旧的完整设置提交失败，避免静默回滚聊天标识。
     */
    @Test
    fun `chat update cannot be overwritten by stale full settings save`() = withTestApi { repository, _, _ ->
        val staleETag = currentSettingsETag()

        client.post("/api/settings/chat") {
            header(HttpHeaders.IfMatch, staleETag)
            contentType(ContentType.Application.Json)
            setBody("""{"chatId":"new-chat"}""")
        }.apply {
            assertEquals(HttpStatusCode.OK, status)
        }

        client.put("/api/settings") {
            header(HttpHeaders.IfMatch, staleETag)
            contentType(ContentType.Application.Json)
            setBody(completeSettingsJson.encodeToString(AppSettings(telegramToken = "100:new-token")))
        }.apply {
            assertEquals(HttpStatusCode.PreconditionFailed, status)
        }

        assertEquals("new-chat", repository.settingsFlow.value.chatId)
        assertEquals("", repository.settingsFlow.value.telegramToken)
    }

    /**
     * 验证设置 API 会在进入仓储前拒绝不安全的 HTTP 工具目标。
     */
    @Test
    fun `settings API rejects invalid HTTP tool targets`() = withTestApi { repository, _, _ ->
        val unsafe = AppSettings(
            ai = AISettings(
                httpToolSettings = HttpToolSettings(
                    enabled = true,
                    targets = listOf(
                        HttpCallTarget(
                            id = "unsafe",
                            scheme = "http",
                            host = "localhost",
                            path = "/admin",
                        ),
                    ),
                ),
            ),
        )

        val revision = currentSettingsETag()
        client.put("/api/settings") {
            header(HttpHeaders.IfMatch, revision)
            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            setBody(completeSettingsJson.encodeToString(unsafe))
        }.apply {
            assertEquals(HttpStatusCode.BadRequest, status)
        }
        assertEquals(AppSettings(), repository.settingsFlow.value)
    }

    /**
     * 验证设置 API 清空已选模型的设计。
     *
     * 验证仅提供商或当前提供商的 API 密钥变更会清空已选模型，普通更新会保留该值。
     */
    @Test
    fun testSettingsApiClearsSelectedModelOnlyForProviderOrActiveApiKeyChanges() = withTestApi { _, _, _ ->
        val baseSettings = AppSettings(
            ai = AISettings(
                provider = AIProvider.GEMINI,
                geminiApiKey = "gemini-key",
            ),
        )

        suspend fun save(settings: AppSettings): AppSettings {
            val revision = currentSettingsETag()
            client.put("/api/settings") {
                header(HttpHeaders.IfMatch, revision)
                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                setBody(completeSettingsJson.encodeToString(settings))
            }.apply {
                assertEquals(HttpStatusCode.OK, status)
            }
            return client.get("/api/settings").let { response ->
                assertEquals(HttpStatusCode.OK, response.status)
                Json.decodeFromString(response.bodyAsText())
            }
        }

        save(baseSettings)
        val selectedGemini = baseSettings.copy(
            ai = baseSettings.ai!!.copy(selectedModel = "models/gemini-selected"),
        )
        assertEquals("models/gemini-selected", save(selectedGemini).ai?.selectedModel)

        val ordinaryUpdate = selectedGemini.copy(
            ai = selectedGemini.ai!!.copy(
                globalContext = "updated prompt",
                openAiBaseUrl = "https://example.invalid/v1",
            ),
        )
        assertEquals("models/gemini-selected", save(ordinaryUpdate).ai?.selectedModel)

        val changedGeminiKey = ordinaryUpdate.copy(
            ai = ordinaryUpdate.ai!!.copy(geminiApiKey = "new-gemini-key"),
        )
        assertEquals("", save(changedGeminiKey).ai?.selectedModel)

        val selectedAgain = changedGeminiKey.copy(
            ai = changedGeminiKey.ai!!.copy(selectedModel = "models/gemini-selected"),
        )
        assertEquals("models/gemini-selected", save(selectedAgain).ai?.selectedModel)

        val switchedProvider = selectedAgain.copy(
            ai = selectedAgain.ai!!.copy(
                provider = AIProvider.OPENAI,
                openAiApiKey = "openai-key",
                selectedModel = "gpt-selected",
            ),
        )
        assertEquals("", save(switchedProvider).ai?.selectedModel)

        val selectedOpenAi = switchedProvider.copy(
            ai = switchedProvider.ai!!.copy(selectedModel = "gpt-selected"),
        )
        assertEquals("gpt-selected", save(selectedOpenAi).ai?.selectedModel)

        val changedOpenAiKey = selectedOpenAi.copy(
            ai = selectedOpenAi.ai!!.copy(openAiApiKey = "new-openai-key"),
        )
        assertEquals("", save(changedOpenAiKey).ai?.selectedModel)
    }

    /**
     * 验证设置提交只持久化并发布版本，Telegram 命令由应用级协调器异步收敛。
     */
    @Test
    fun `provider switch does not synchronously write bot commands from the API route`() =
        withTestApi { repository, telegramService, _ ->
            val geminiSettings = AppSettings(
                telegramToken = "100:token",
                ai = AISettings(provider = AIProvider.GEMINI, agentEnabled = true, geminiApiKey = "gemini-key"),
            )
            repository.replaceSettingsForTest(geminiSettings)
            val openAiSettings = geminiSettings.copy(
                ai = geminiSettings.ai!!.copy(
                    provider = AIProvider.OPENAI,
                    openAiApiKey = "openai-key",
                ),
            )

            val revision = currentSettingsETag()
            client.put("/api/settings") {
                header(HttpHeaders.IfMatch, revision)
                contentType(ContentType.Application.Json)
                setBody(completeSettingsJson.encodeToString(openAiSettings))
            }.apply {
                assertEquals(HttpStatusCode.OK, status)
            }

            coVerify(exactly = 0) { telegramService.updateBotCommands(any(), any()) }
        }

    /**
     * 验证非法代理和未知协议会返回 400，且不会保存设置或更新机器人指令。
     */
    @Test
    fun `invalid settings requests return bad request without side effects`() =
        withTestApi { repository, telegramService, configFile ->
            val original = AppSettings(telegramToken = "100:original", chatId = "old-chat")
            repository.replaceSettingsForTest(original)
            val originalContent = configFile.readText()

            val revision = currentSettingsETag()
            client.put("/api/settings") {
                header(HttpHeaders.IfMatch, revision)
                contentType(ContentType.Application.Json)
                setBody(
                    completeSettingsJson.encodeToString(
                        original.copy(
                            telegramToken = "200:new",
                            proxy = ProxySettings("proxy.example.com", 0, ProxyType.HTTP),
                        ),
                    ),
                )
            }.apply {
                assertEquals(HttpStatusCode.BadRequest, status)
            }

            client.put("/api/settings") {
                header(HttpHeaders.IfMatch, revision)
                contentType(ContentType.Application.Json)
                setBody("""{"proxy":{"host":"proxy.example.com","port":1080,"type":"UNKNOWN"}}""")
            }.apply {
                assertEquals(HttpStatusCode.BadRequest, status)
            }

            listOf(
                ProxySettings("proxy.example.com", 8080, ProxyType.HTTP, username = "user"),
                ProxySettings("proxy.example.com", 8080, ProxyType.HTTP, password = "password"),
                ProxySettings("proxy.example.com", 8080, ProxyType.HTTP, username = " ", password = " "),
                ProxySettings("proxy.example.com", 1080, ProxyType.SOCKS, username = "user"),
                ProxySettings("proxy.example.com", 1080, ProxyType.SOCKS, username = "user", password = "中文"),
                ProxySettings(
                    "proxy.example.com",
                    1080,
                    ProxyType.SOCKS,
                    username = "user",
                    password = "p".repeat(256)
                ),
            ).forEach { invalidProxy ->
                client.put("/api/settings") {
                    header(HttpHeaders.IfMatch, revision)
                    contentType(ContentType.Application.Json)
                    setBody(completeSettingsJson.encodeToString(original.copy(proxy = invalidProxy)))
                }.apply {
                    assertEquals(HttpStatusCode.BadRequest, status)
                }
            }

            assertEquals(original, repository.settingsFlow.value)
            assertEquals(originalContent, configFile.readText())
            coVerify(exactly = 0) { telegramService.updateBotCommands(any(), any()) }
        }

    /**
     * 验证历史语义非法代理不会在更新默认聊天时被静默覆盖，完整设置可显式修复它。
     */
    @Test
    fun `chat settings rejects historical invalid proxy without rewriting it`() {
        val temporaryDirectory = createTempDirectory("api-invalid-history-test").toFile()
        try {
            val configFile = temporaryDirectory.resolve("settings.json")
            val historicalContent =
                """{"telegramToken":"100:token","chatId":"old-chat","proxy":{"host":"proxy.example.com","port":70000,"type":"HTTP"}}"""
            configFile.writeText(historicalContent)
            val repository = SettingsChangeCoordinator.forTesting(configFile, ModelSwitchBarrier())
            val originalContent = configFile.readText()
            val recoveredSettings = repository.settingsFlow.value
            val telegramService = mockk<TelegramService>(relaxed = true)

            testApplication {
                application { configureTestApi(repository, telegramService) }

                client.post("/api/settings/chat") {
                    header(HttpHeaders.IfMatch, currentSettingsETag())
                    contentType(ContentType.Application.Json)
                    setBody("""{"chatId":"new-chat"}""")
                }.apply {
                    assertEquals(HttpStatusCode.BadRequest, status)
                }
                assertEquals(recoveredSettings, repository.settingsFlow.value)
                assertEquals(originalContent, configFile.readText())

                client.patch("/api/settings") {
                    header(HttpHeaders.IfMatch, currentSettingsETag())
                    contentType(ContentType.Application.Json)
                    setBody("""{"chatId":"patched-chat"}""")
                }.apply {
                    assertEquals(HttpStatusCode.BadRequest, status)
                }
                assertEquals(recoveredSettings, repository.settingsFlow.value)
                assertEquals(originalContent, configFile.readText())

                val resolvedSettings = recoveredSettings.copy(
                    chatId = "resolved-chat",
                    proxy = ProxySettings("127.0.0.1", 1080, ProxyType.SOCKS),
                )
                val revision = currentSettingsETag()
                client.put("/api/settings") {
                    header(HttpHeaders.IfMatch, revision)
                    contentType(ContentType.Application.Json)
                    setBody(completeSettingsJson.encodeToString(resolvedSettings))
                }.apply {
                    assertEquals(HttpStatusCode.OK, status)
                }

                assertEquals(resolvedSettings, repository.settingsFlow.value)
                assertFalse(repository.hasHistoricalInvalidProxy)
            }

            assertEquals(historicalContent, originalContent)
            assertFalse(configFile.readText() == originalContent)
        } finally {
            temporaryDirectory.deleteRecursively()
        }
    }

    @Test
    fun `PATCH settings with explicit null proxy repairs historical invalid proxy while unrelated PATCH still rejects`() {
        val temporaryDirectory = createTempDirectory("api-invalid-proxy-null").toFile()
        try {
            val file = temporaryDirectory.resolve("settings.json")
            file.writeText(
                """{"telegramToken":"100:test","chatId":"42","proxy":{"host":"","port":8080,"type":"HTTP"}}"""
            )
            val coordinator = SettingsChangeCoordinator.forTesting(file, ModelSwitchBarrier())
            val telegram = mockk<TelegramService>(relaxed = true)

            testApplication {
                application { configureTestApi(coordinator, telegram) }

                val initialGet = client.get("/api/settings")
                assertEquals("proxy", initialGet.headers["X-Settings-Recovery"])
                val etag = assertNotNull(initialGet.headers[HttpHeaders.ETag])

                val unrelatedPatch = client.patch("/api/settings") {
                    header(HttpHeaders.IfMatch, etag)
                    contentType(ContentType.Application.Json)
                    setBody("""{"chatId":"99"}""")
                }
                assertEquals(HttpStatusCode.BadRequest, unrelatedPatch.status)

                val directPatch = client.patch("/api/settings") {
                    header(HttpHeaders.IfMatch, etag)
                    contentType(ContentType.Application.Json)
                    setBody("""{"proxy":null}""")
                }
                assertEquals(HttpStatusCode.OK, directPatch.status)
                assertFalse(coordinator.hasHistoricalInvalidProxy)

                val afterGet = client.get("/api/settings")
                assertNull(afterGet.headers["X-Settings-Recovery"])
            }
        } finally {
            temporaryDirectory.deleteRecursively()
        }
    }

    /**
     * 验证历史非法 MCP 列表不能被无关聊天更新覆盖，只有请求中明确给出 `mcpServers` 的更新才能替换它。
     */
    @Test
    fun `settings routes require an explicit MCP replacement for historical invalid configuration`() {
        val temporaryDirectory = createTempDirectory("api-invalid-mcp-history-test").toFile()
        try {
            val configFile = temporaryDirectory.resolve("settings.json")
            val historicalContent =
                """{"telegramToken":"100:token","chatId":"old-chat","ai":{"provider":"OPENAI","openAiApiKey":"key","mcpServers":[{"name":"unsafe","url":"ftp://mcp.example.com","headers":{}}]}}"""
            configFile.writeText(historicalContent)
            val repository = SettingsChangeCoordinator.forTesting(configFile, ModelSwitchBarrier())
            val recoveredSettings = repository.settingsFlow.value
            val recoveredUpdate = repository.settingsUpdateFlow.value
            val telegramService = mockk<TelegramService>(relaxed = true)

            testApplication {
                application { configureTestApi(repository, telegramService) }

                client.post("/api/settings/chat") {
                    header(HttpHeaders.IfMatch, currentSettingsETag())
                    contentType(ContentType.Application.Json)
                    setBody("""{"chatId":"new-chat"}""")
                }.apply {
                    assertEquals(HttpStatusCode.Conflict, status)
                }
                assertEquals(recoveredSettings, repository.settingsFlow.value)
                assertEquals(historicalContent, configFile.readText())

                client.patch("/api/settings") {
                    header(HttpHeaders.IfMatch, currentSettingsETag())
                    contentType(ContentType.Application.Json)
                    setBody("""{"ai":{"mcpServers":[]}}""")
                }.apply {
                    assertEquals(HttpStatusCode.OK, status)
                }
                assertFalse(repository.hasHistoricalInvalidMcp)
                assertTrue(repository.settingsFlow.value.ai?.mcpServers.orEmpty().isEmpty())
                assertEquals(recoveredUpdate, repository.settingsUpdateFlow.value)
                assertFalse(configFile.readText() == historicalContent)
            }
        } finally {
            temporaryDirectory.deleteRecursively()
        }
    }

    /**
     * 验证历史非法 OpenAI 地址不能由无关 PATCH 覆盖，显式地址替换或清空 AI 设置可解除保护。
     */
    @Test
    fun `settings routes require an explicit OpenAI base URL replacement for historical configuration`() {
        listOf(
            """{"ai":{"openAiBaseUrl":"https://gateway.example.com/v1"}}""" to "https://gateway.example.com/v1",
            """{"ai":null}""" to null,
        ).forEachIndexed { index, (repairPatch, expectedBaseUrl) ->
            val temporaryDirectory = createTempDirectory("api-invalid-openai-url-history-$index").toFile()
            try {
                val configFile = temporaryDirectory.resolve("settings.json")
                val historicalContent =
                    """{"telegramToken":"100:token","chatId":"old-chat","ai":{"provider":"OPENAI","openAiApiKey":"key","openAiBaseUrl":"https://gateway.example.com/v1/%6dodels","agentEnabled":true}}"""
                configFile.writeText(historicalContent)
                val repository = SettingsChangeCoordinator.forTesting(configFile, ModelSwitchBarrier())
                val telegramService = mockk<TelegramService>(relaxed = true)

                testApplication {
                    application { configureTestApi(repository, telegramService) }

                    client.patch("/api/settings") {
                        header(HttpHeaders.IfMatch, currentSettingsETag())
                        contentType(ContentType.Application.Json)
                        setBody("""{"chatId":"unrelated-change"}""")
                    }.apply {
                        assertEquals(HttpStatusCode.Conflict, status)
                    }
                    assertTrue(repository.hasHistoricalInvalidOpenAiBaseUrl)
                    assertEquals(historicalContent, configFile.readText())

                    client.patch("/api/settings") {
                        header(HttpHeaders.IfMatch, currentSettingsETag())
                        contentType(ContentType.Application.Json)
                        setBody(repairPatch)
                    }.apply {
                        assertEquals(HttpStatusCode.OK, status)
                    }
                    assertFalse(repository.hasHistoricalInvalidOpenAiBaseUrl)
                    assertEquals(expectedBaseUrl, repository.settingsFlow.value.ai?.openAiBaseUrl)
                    assertFalse(configFile.readText() == historicalContent)
                }
            } finally {
                temporaryDirectory.deleteRecursively()
            }
        }
    }

    @Test
    fun `repairing an unparseable historical OpenAI origin requires explicit credentials`() {
        val temporaryDirectory = createTempDirectory("api-invalid-openai-origin").toFile()
        try {
            val configFile = temporaryDirectory.resolve("settings.json")
            val saved = """{"ai":{"provider":"OPENAI","openAiApiKey":"fixture-key","openAiBaseUrl":"unparseable"}}"""
            configFile.writeText(saved)
            val repository = SettingsChangeCoordinator.forTesting(configFile, ModelSwitchBarrier())

            testApplication {
                application { configureTestApi(repository, mockk<TelegramService>(relaxed = true)) }
                val revision = currentSettingsETag()
                suspend fun patchSettings(body: String) = client.patch("/api/settings") {
                    header(HttpHeaders.IfMatch, revision)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }

                assertEquals(HttpStatusCode.Conflict, patchSettings("""{"chatId":"unrelated-change"}""").status)
                assertEquals(HttpStatusCode.BadRequest, patchSettings("""{"ai":{"openAiBaseUrl":""}}""").status)
                assertTrue(repository.hasHistoricalInvalidOpenAiBaseUrl)
                assertEquals(saved, configFile.readText())
                assertEquals(revision, currentSettingsETag())

                assertEquals(HttpStatusCode.OK, patchSettings("""{"ai":{"openAiBaseUrl":"","openAiApiKey":""}}""").status)
                assertFalse(repository.hasHistoricalInvalidOpenAiBaseUrl)
                assertEquals("", repository.settingsFlow.value.ai?.openAiBaseUrl)
                assertEquals("", repository.settingsFlow.value.ai?.openAiApiKey)
            }
        } finally {
            temporaryDirectory.deleteRecursively()
        }
    }

    /**
     * 验证历史非法 HTTP 工具配置只能由原始 PATCH 中直接提供的嵌套设置或 `ai:null` 替换。
     */
    @Test
    fun `settings routes require an explicit HTTP tool replacement for historical configuration`() {
        /**
         * 一种历史非法 HTTP 工具配置修复方式。
         *
         * @property patch 提交给设置路由的 merge patch。
         * @property verifiesReplacement 验证协调器最终设置的断言。
         */
        data class RepairCase(val patch: String, val verifiesReplacement: (SettingsChangeCoordinator) -> Unit)

        val repairCases = listOf(
            RepairCase(
                patch = """{"ai":{"httpToolSettings":{"enabled":false,"targets":[],"requestTimeoutMillis":10000,"maxConcurrentRequests":2}}}""",
                verifiesReplacement = { repository ->
                    assertEquals(HttpToolSettings(), repository.settingsFlow.value.ai!!.httpToolSettings)
                    assertEquals("key", repository.settingsFlow.value.ai!!.openAiApiKey)
                    assertEquals("old-chat", repository.settingsFlow.value.chatId)
                },
            ),
            RepairCase(
                patch =
                    """{"ai":{"httpToolSettings":{"enabled":true,"targets":[{"id":"safe","scheme":"https","host":"api.example.com","port":443,"path":"/status","method":"GET","allowedCidrs":[]}]}}}""",
                verifiesReplacement = { repository ->
                    assertTrue(repository.settingsFlow.value.ai!!.httpToolSettings.enabled)
                    assertEquals("safe", repository.settingsFlow.value.ai!!.httpToolSettings.targets.single().id)
                },
            ),
            RepairCase(
                patch = """{"ai":null}""",
                verifiesReplacement = { repository -> assertEquals(null, repository.settingsFlow.value.ai) },
            ),
        )

        repairCases.forEachIndexed { index, repair ->
            val temporaryDirectory = createTempDirectory("api-invalid-http-tool-history-$index").toFile()
            try {
                val configFile = temporaryDirectory.resolve("settings.json")
                val historicalContent =
                    """{"telegramToken":"100:token","chatId":"old-chat","ai":{"provider":"OPENAI","openAiApiKey":"key","httpToolSettings":{"enabled":true,"targets":[{"id":"unsafe","scheme":"http","host":"localhost","port":8080,"path":"/admin","method":"GET"}]}}}"""
                configFile.writeText(historicalContent)
                val repository = SettingsChangeCoordinator.forTesting(configFile, ModelSwitchBarrier())
                val telegramService = mockk<TelegramService>(relaxed = true)

                testApplication {
                    application { configureTestApi(repository, telegramService) }

                    client.get("/api/settings").apply {
                        assertEquals("httpToolSettings", headers["X-Settings-Recovery"])
                        assertEquals("no-store", headers[HttpHeaders.CacheControl])
                    }
                    client.patch("/api/settings") {
                        header(HttpHeaders.IfMatch, currentSettingsETag())
                        contentType(ContentType.Application.Json)
                        setBody("""{"chatId":"unrelated-change"}""")
                    }.apply {
                        val errorBody = bodyAsText()
                        assertEquals(HttpStatusCode.Conflict, status)
                        assertSafeErrorBody(errorBody)
                        assertFalse(errorBody.contains("localhost"))
                    }
                    assertTrue(repository.hasHistoricalInvalidHttpToolSettings)
                    assertEquals(historicalContent, configFile.readText())

                    client.patch("/api/settings") {
                        header(HttpHeaders.IfMatch, currentSettingsETag())
                        contentType(ContentType.Application.Json)
                        setBody("""{"ai":{"agentEnabled":true}}""")
                    }.apply {
                        assertEquals(HttpStatusCode.Conflict, status)
                    }
                    assertTrue(repository.hasHistoricalInvalidHttpToolSettings)
                    assertEquals(historicalContent, configFile.readText())

                    client.patch("/api/settings") {
                        header(HttpHeaders.IfMatch, currentSettingsETag())
                        contentType(ContentType.Application.Json)
                        setBody("""{"ai":true}""")
                    }.apply {
                        assertEquals(HttpStatusCode.BadRequest, status)
                    }
                    assertTrue(repository.hasHistoricalInvalidHttpToolSettings)

                    client.patch("/api/settings") {
                        header(HttpHeaders.IfMatch, currentSettingsETag())
                        contentType(ContentType.Application.Json)
                        setBody(
                            """{"ai":{"httpToolSettings":{"enabled":true,"targets":[{"id":"still-unsafe","scheme":"http","host":"localhost","port":8080,"path":"/admin","method":"GET","allowedCidrs":[]}]}}}""",
                        )
                    }.apply {
                        assertEquals(HttpStatusCode.BadRequest, status)
                    }
                    assertTrue(repository.hasHistoricalInvalidHttpToolSettings)
                    assertEquals(historicalContent, configFile.readText())

                    client.patch("/api/settings") {
                        header(HttpHeaders.IfMatch, currentSettingsETag())
                        contentType(ContentType.Application.Json)
                        setBody(repair.patch)
                    }.apply {
                        assertEquals(HttpStatusCode.OK, status)
                    }
                    assertNull(client.get("/api/settings").headers["X-Settings-Recovery"])
                }

                assertFalse(repository.hasHistoricalInvalidHttpToolSettings)
                repair.verifiesReplacement(repository)
                assertFalse(configFile.readText() == historicalContent)
            } finally {
                temporaryDirectory.deleteRecursively()
            }
        }
    }

    /** 多种历史非法配置一次显式修复，保留其余设置并遵守原有版本条件。 */
    @Test
    fun `settings recovery reports all protected fields and repairs them atomically`() {
        val temporaryDirectory = createTempDirectory("api-combined-settings-recovery").toFile()
        try {
            val configFile = temporaryDirectory.resolve("settings.json")
            val historicalContent = """{
                "telegramToken":"100:token","chatId":"old-chat",
                "proxy":{"host":"proxy.example.com","port":70000,"type":"HTTP"},
                "ai":{"provider":"OPENAI","openAiApiKey":"keep-key","globalContext":"keep context",
                    "openAiBaseUrl":"https://gateway.example.com/v1/%6dodels",
                    "mcpServers":[{"name":"unsafe","url":"ftp://mcp.example.com","headers":{}}],
                    "httpToolSettings":{"enabled":true,"targets":[{"id":"unsafe","scheme":"http","host":"localhost","port":8080,"path":"/admin","method":"GET"}]}}
            }"""
            configFile.writeText(historicalContent)
            val repository = SettingsChangeCoordinator.forTesting(configFile, ModelSwitchBarrier())
            val original = repository.settingsFlow.value
            val telegramService = mockk<TelegramService>(relaxed = true)
            val repair = """{
                "proxy":{"host":"127.0.0.1","port":1080,"type":"SOCKS","username":null,"password":null},
                "ai":{"openAiBaseUrl":"https://gateway.example.com/v1","mcpServers":[],
                    "httpToolSettings":{"enabled":false,"targets":[],"requestTimeoutMillis":10000,"maxConcurrentRequests":2}}
            }"""

            testApplication {
                application { configureTestApi(repository, telegramService) }
                val initial = client.get("/api/settings")
                assertEquals("proxy,mcpServers,openAiBaseUrl,httpToolSettings", initial.headers["X-Settings-Recovery"])
                client.patch("/api/settings") {
                    header(HttpHeaders.IfMatch, "\"${"0".repeat(64)}\"")
                    contentType(ContentType.Application.Json)
                    setBody(repair)
                }.apply { assertEquals(HttpStatusCode.PreconditionFailed, status) }
                assertEquals(historicalContent, configFile.readText())
                client.patch("/api/settings") {
                    header(HttpHeaders.IfMatch, initial.headers[HttpHeaders.ETag])
                    contentType(ContentType.Application.Json)
                    setBody(repair)
                }.apply { assertEquals(HttpStatusCode.OK, status) }
                assertEquals(
                    original.copy(
                        proxy = ProxySettings("127.0.0.1", 1080, ProxyType.SOCKS),
                        ai = original.ai!!.copy(openAiBaseUrl = "https://gateway.example.com/v1"),
                    ),
                    repository.settingsFlow.value,
                )
                assertNull(client.get("/api/settings").headers["X-Settings-Recovery"])
                client.patch("/api/settings") {
                    header(HttpHeaders.IfMatch, currentSettingsETag())
                    contentType(ContentType.Application.Json)
                    setBody("""{"chatId":"new-chat"}""")
                }.apply { assertEquals(HttpStatusCode.OK, status) }
            }
            val reloaded = SettingsChangeCoordinator.forTesting(configFile, ModelSwitchBarrier())
            assertTrue(reloaded.currentSettingsWithRecovery().second.isEmpty())
            assertEquals(repository.settingsFlow.value, reloaded.settingsFlow.value)
        } finally {
            temporaryDirectory.deleteRecursively()
        }
    }

    /** 验证 PUT 与兼容 POST 完整替换都会授权修复历史非法 HTTP 工具配置。 */
    @Test
    fun `full settings PUT and POST replace historical invalid HTTP tool configuration`() {
        listOf("put", "post").forEachIndexed { index, method ->
            val temporaryDirectory = createTempDirectory("api-invalid-http-tool-full-replacement-$method").toFile()
            try {
                val configFile = temporaryDirectory.resolve("settings.json")
                configFile.writeText(
                    """{"telegramToken":"100:token","chatId":"old-chat","ai":{"provider":"OPENAI","openAiApiKey":"key","httpToolSettings":{"enabled":true,"targets":[{"id":"unsafe","scheme":"http","host":"localhost","port":8080,"path":"/admin","method":"GET"}]}}}""",
                )
                val repository = SettingsChangeCoordinator.forTesting(configFile, ModelSwitchBarrier())
                val expected = repository.settingsFlow.value.copy(chatId = "$method-replacement-$index")
                val telegramService = mockk<TelegramService>(relaxed = true)

                testApplication {
                    application { configureTestApi(repository, telegramService) }

                    val response = when (method) {
                        "put" -> client.put("/api/settings") {
                            header(HttpHeaders.IfMatch, currentSettingsETag())
                            contentType(ContentType.Application.Json)
                            setBody(completeSettingsJson.encodeToString(expected))
                        }

                        else -> client.post("/api/settings") {
                            header(HttpHeaders.IfMatch, currentSettingsETag())
                            contentType(ContentType.Application.Json)
                            setBody(completeSettingsJson.encodeToString(expected))
                        }
                    }
                    assertEquals(HttpStatusCode.OK, response.status)
                }

                assertFalse(repository.hasHistoricalInvalidHttpToolSettings)
                assertEquals(expected, repository.settingsFlow.value)
            } finally {
                temporaryDirectory.deleteRecursively()
            }
        }
    }

    /**
     * 验证完整写入拒绝顶层和嵌套未知字段、缺失嵌套字段及宽松 JSON，且错误不回显敏感请求内容。
     */
    @Test
    fun `strict complete settings reject unknown incomplete and malformed JSON safely`() =
        withTestApi { repository, _, _ ->
            val original =
                AppSettings(telegramToken = "100:stored-secret", ai = AISettings(geminiApiKey = "stored-key"))
            repository.replaceSettingsForTest(original)
            val revision = currentSettingsETag()

            client.put("/api/settings") {
                header(HttpHeaders.IfMatch, revision)
                contentType(ContentType.Application.Json)
                setBody("""{"telegramToken":"100:request-secret","chatId":"","proxy":null,"ai":null,"telegramTokne":"typo"}""")
            }.apply {
                assertEquals(HttpStatusCode.BadRequest, status)
                assertFalse(bodyAsText().contains("request-secret"))
                assertFalse(bodyAsText().contains("stored-secret"))
            }

            client.put("/api/settings") {
                header(HttpHeaders.IfMatch, revision)
                contentType(ContentType.Application.Json)
                setBody("""{"telegramToken":"","chatId":"","proxy":null,"ai":{}}""")
            }.apply {
                assertEquals(HttpStatusCode.BadRequest, status)
            }

            val complete = completeSettingsJson.encodeToJsonElement(original).jsonObject
            val aiWithUnknownField = buildJsonObject {
                complete.forEach { (key, value) -> put(key, value) }
                put("ai", buildJsonObject {
                    complete.getValue("ai").jsonObject.forEach { (key, value) -> put(key, value) }
                    put("unknownNestedField", true)
                })
            }
            client.put("/api/settings") {
                header(HttpHeaders.IfMatch, revision)
                contentType(ContentType.Application.Json)
                setBody(aiWithUnknownField.toString())
            }.apply {
                assertEquals(HttpStatusCode.BadRequest, status)
            }

            client.put("/api/settings") {
                header(HttpHeaders.IfMatch, revision)
                contentType(ContentType.Application.Json)
                setBody("""{"telegramToken":"","chatId":"","proxy":null,"ai":null,}""")
            }.apply {
                assertEquals(HttpStatusCode.BadRequest, status)
            }
            assertEquals(original, repository.settingsFlow.value)
        }

    @Test
    fun `settings PUT and PATCH preserve SOCKS authentication credentials`() =
        withTestApi { repository, _, _ ->
            val settings =
                AppSettings(proxy = ProxySettings("proxy.example.com", 1080, ProxyType.SOCKS, "user", "päss"))
            val expectedRedactedProxy = settings.proxy!!.copy(password = REDACTED_SECRET_VALUE)
            client.put("/api/settings") {
                header(HttpHeaders.IfMatch, currentSettingsETag())
                contentType(ContentType.Application.Json)
                setBody(completeSettingsJson.encodeToString(settings))
            }.apply {
                assertEquals(HttpStatusCode.OK, status)
                assertEquals(expectedRedactedProxy, Json.decodeFromString<AppSettings>(bodyAsText()).proxy)
            }
            assertEquals(settings.proxy, repository.settingsFlow.value.proxy)
            client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, currentSettingsETag())
                contentType(ContentType.Application.Json)
                setBody("""{"proxy":{"password":"new-password"}}""")
            }.apply {
                assertEquals(HttpStatusCode.OK, status)
                assertEquals(REDACTED_SECRET_VALUE, Json.decodeFromString<AppSettings>(bodyAsText()).proxy?.password)
            }
            assertEquals(settings.proxy.copy(password = "new-password"), repository.settingsFlow.value.proxy)
            assertEquals(
                expectedRedactedProxy,
                Json.decodeFromString<AppSettings>(client.get("/api/settings").bodyAsText()).proxy,
            )
        }

    /**
     * 验证 PATCH 区分缺失、显式 null 和值；对象递归合并而列表及动态 headers 映射整体替换。
     */
    @Test
    fun `settings patch merges objects and replaces collections with strict null semantics`() =
        withTestApi { repository, _, _ ->
            val original = AppSettings(
                telegramToken = "100:token",
                proxy = ProxySettings(
                    "proxy.example.com",
                    1080,
                    ProxyType.HTTP,
                    username = "user",
                    password = "password"
                ),
                ai = AISettings(
                    selectedModel = "models/kept",
                    mcpServers = listOf(
                        MCPServerConfig(
                            name = "old",
                            url = "https://old.example.com/mcp",
                            headers = mapOf("X-Old" to "old"),
                        ),
                    ),
                ),
            )
            repository.replaceSettingsForTest(original)
            val revision = currentSettingsETag()

            client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, revision)
                contentType(ContentType.Application.Json)
                setBody(
                    """
                {"ai":{"mcpServers":[
                  {"name":"replacement","url":"https://new.example.com/mcp","headers":{"Authorization":"new","X-Dynamic":"allowed"}}
                ]}}
                """.trimIndent(),
                )
            }.apply {
                assertEquals(HttpStatusCode.OK, status)
                assertEquals("models/kept", Json.decodeFromString<AppSettings>(bodyAsText()).ai?.selectedModel)
                assertNotNull(headers[HttpHeaders.ETag])
            }
            val patched = repository.settingsFlow.value
            assertEquals("proxy.example.com", patched.proxy?.host)
            assertEquals("user", patched.proxy?.username)
            assertEquals("password", patched.proxy?.password)
            assertEquals(
                mapOf("Authorization" to "new", "X-Dynamic" to "allowed"),
                patched.ai?.mcpServers?.single()?.headers,
            )

            val invalidNullRevision = currentSettingsETag()
            client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, invalidNullRevision)
                contentType(ContentType.Application.Json)
                setBody("""{"telegramToken":null}""")
            }.apply {
                assertEquals(HttpStatusCode.BadRequest, status)
            }
            client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, invalidNullRevision)
                contentType(ContentType.Application.Json)
                setBody("""{"ai":{"geminiApiKey":null}}""")
            }.apply {
                assertEquals(HttpStatusCode.BadRequest, status)
            }
            client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, invalidNullRevision)
                contentType(ContentType.Application.Json)
                setBody("""{"ai":{"unknownNestedField":"no"}}""")
            }.apply {
                assertEquals(HttpStatusCode.BadRequest, status)
            }
            assertEquals(patched, repository.settingsFlow.value)

            client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, invalidNullRevision)
                contentType(ContentType.Application.Json)
                setBody("""{"proxy":{"username":null}}""")
            }.apply {
                assertEquals(HttpStatusCode.BadRequest, status)
            }
            assertEquals(patched, repository.settingsFlow.value)

            client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, invalidNullRevision)
                contentType(ContentType.Application.Json)
                setBody("""{"proxy":{"username":null,"password":null}}""")
            }.apply {
                assertEquals(HttpStatusCode.OK, status)
            }
            assertEquals(null, repository.settingsFlow.value.proxy?.username)
            assertEquals(null, repository.settingsFlow.value.proxy?.password)

            client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, currentSettingsETag())
                contentType(ContentType.Application.Json)
                setBody("""{"proxy":null,"ai":null}""")
            }.apply {
                assertEquals(HttpStatusCode.OK, status)
            }
            assertEquals(null, repository.settingsFlow.value.proxy)
            assertEquals(null, repository.settingsFlow.value.ai)
        }

    /**
     * 验证 PUT、PATCH 和兼容聊天端点共享 ETag 条件写入、模型清理和机器人命令副作用。
     */
    @Test
    fun `settings write routes share etag model clearing and command side effects`() =
        withTestApi { repository, telegramService, _ ->
            val original = AppSettings(
                telegramToken = "100:token",
                ai = AISettings(
                    provider = AIProvider.GEMINI,
                    geminiApiKey = "gemini-key",
                    selectedModel = "models/selected",
                    agentEnabled = true,
                ),
            )
            repository.replaceSettingsForTest(original)
            val staleRevision = currentSettingsETag()

            val afterKeyPatch = client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, staleRevision)
                contentType(ContentType.Application.Json)
                setBody("""{"ai":{"geminiApiKey":"replacement-key"}}""")
            }
            assertEquals(HttpStatusCode.OK, afterKeyPatch.status)
            val keyPatchRevision = assertNotNull(afterKeyPatch.headers[HttpHeaders.ETag])
            assertEquals("", repository.settingsFlow.value.ai?.selectedModel)

            client.put("/api/settings") {
                header(HttpHeaders.IfMatch, staleRevision)
                contentType(ContentType.Application.Json)
                setBody(completeSettingsJson.encodeToString(repository.settingsFlow.value))
            }.apply {
                assertEquals(HttpStatusCode.PreconditionFailed, status)
            }

            val afterChatUpdate = client.post("/api/settings/chat") {
                header(HttpHeaders.IfMatch, keyPatchRevision)
                contentType(ContentType.Application.Json)
                setBody("""{"chatId":"new-chat"}""")
            }
            assertEquals(HttpStatusCode.OK, afterChatUpdate.status)
            val chatRevision = assertNotNull(afterChatUpdate.headers[HttpHeaders.ETag])

            client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, keyPatchRevision)
                contentType(ContentType.Application.Json)
                setBody("""{"telegramToken":"200:stale"}""")
            }.apply {
                assertEquals(HttpStatusCode.PreconditionFailed, status)
            }

            client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, chatRevision)
                contentType(ContentType.Application.Json)
                setBody("""{"ai":{"provider":"OPENAI","openAiApiKey":"openai-key","selectedModel":"gpt-selected"}}""")
            }.apply {
                assertEquals(HttpStatusCode.OK, status)
            }
            assertEquals("", repository.settingsFlow.value.ai?.selectedModel)
            coVerify(exactly = 0) { telegramService.updateBotCommands(any(), any()) }
        }

    @Test
    fun `transcription model supports custom IDs and revision conflicts`() = withTestApi { repository, _, file ->
        val key = "openAiTranscriptionModel"
        suspend fun write(method: HttpMethod, body: JsonObject, etag: String? = null) =
            client.request("/api/settings") {
                this.method = method
                header(HttpHeaders.IfMatch, etag ?: currentSettingsETag())
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        fun patch(value: JsonElement) = buildJsonObject { putJsonObject("ai") { put(key, value) } }
        val ai = AISettings(provider = AIProvider.OPENAI, openAiBaseUrl = "https://gateway.example/v1")
        val full = completeSettingsJson.encodeToJsonElement(AppSettings(ai = ai)).jsonObject
        repository.replaceSettingsForTest(AppSettings(ai = ai))
        val revision = currentSettingsETag()
        val alias = "语".repeat(85) + "a" // 正好 256 个 UTF-8 字节。
        assertEquals(HttpStatusCode.OK, write(HttpMethod.Patch, patch(JsonPrimitive("  $alias  ")), revision).status)
        assertEquals(HttpStatusCode.PreconditionFailed, write(HttpMethod.Put, full, revision).status)
        val savedRevision = currentSettingsETag()
        for (invalid in listOf(JsonNull, JsonPrimitive(123), JsonPrimitive("   "), JsonPrimitive(alias + "b"))) {
            assertEquals(HttpStatusCode.BadRequest, write(HttpMethod.Patch, patch(invalid)).status)
        }
        assertEquals(savedRevision, currentSettingsETag())
        assertEquals(alias, SettingsChangeCoordinator.forTesting(file, ModelSwitchBarrier()).settingsFlow.value.ai?.openAiTranscriptionModel)
    }

    @Test
    fun `reasoning effort accepts empty and custom strings and persists across unrelated saves`() =
        withTestApi { repository, _, file ->
            repository.replaceSettingsForTest(AppSettings(ai = AISettings(provider = AIProvider.OPENAI)))
            suspend fun patchAi(field: String, value: JsonElement) = client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, currentSettingsETag())
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { putJsonObject("ai") { put(field, value) } }.toString())
            }
            for ((input, expected) in listOf(" high " to "high", " provider-specific " to "provider-specific",
                "界".repeat(21) + "a" to "界".repeat(21) + "a", "   " to "")) {
                assertEquals(HttpStatusCode.OK, patchAi("openAiReasoningEffort", JsonPrimitive(input)).status)
                assertEquals(HttpStatusCode.OK, patchAi("globalContext", JsonPrimitive("updated")).status)
                assertEquals(expected, repository.settingsFlow.value.ai?.openAiReasoningEffort)
                assertEquals(expected, SettingsChangeCoordinator.forTesting(file, ModelSwitchBarrier())
                    .settingsFlow.value.ai?.openAiReasoningEffort)
                val saved = Json.parseToJsonElement(client.get("/api/settings").bodyAsText()).jsonObject
                assertEquals(JsonPrimitive(expected), saved.getValue("ai").jsonObject["openAiReasoningEffort"])
            }
            val revision = currentSettingsETag()
            for (invalid in listOf(JsonNull, JsonPrimitive(1), JsonPrimitive(false), JsonArray(emptyList()),
                JsonPrimitive("界".repeat(22)))) {
                assertEquals(HttpStatusCode.BadRequest, patchAi("openAiReasoningEffort", invalid).status)
            }
            assertEquals(revision, currentSettingsETag())
        }

    @Test
    fun `release 1_2_0 settings requests support all new fields being absent together`() =
        withTestApi { repository, _, _ ->
            val releaseSettings = completeSettingsJson.decodeFromString<AppSettings>(RELEASE_1_2_0_SETTINGS_JSON)
            for (method in listOf(HttpMethod.Put, HttpMethod.Post, HttpMethod.Patch)) {
                for (existing in listOf(false, true)) {
                    val ai = releaseSettings.ai!!.copy(
                        openAiFastMode = true,
                        openAiTranscriptionModel = "gateway/asr",
                        openAiReasoningEffort = "high",
                    )
                    repository.replaceSettingsForTest(if (existing) releaseSettings.copy(ai = ai) else AppSettings())
                    val response = client.request("/api/settings") {
                        this.method = method
                        header(HttpHeaders.IfMatch, currentSettingsETag())
                        contentType(ContentType.Application.Json)
                        setBody(RELEASE_1_2_0_SETTINGS_JSON)
                    }
                    assertEquals(HttpStatusCode.OK, response.status)
                    val saved = repository.settingsFlow.value.ai!!
                    // 旧版完整替换按默认值补齐新增参数；PATCH 仍只修改明确提供的字段。
                    val retainsPatchFields = existing && method == HttpMethod.Patch
                    assertEquals(retainsPatchFields, saved.openAiFastMode)
                    assertEquals(if (retainsPatchFields) "high" else "none", saved.openAiReasoningEffort)
                    assertEquals(if (existing) "gateway/asr" else "gpt-transcribe", saved.openAiTranscriptionModel)
                }
            }
        }

    /** 验证兼容 POST 仍使用与 PUT 相同的完整严格设置契约。 */
    @Test
    fun `post settings remains a strict complete replacement compatibility route`() = withTestApi { repository, _, _ ->
        val requested = AppSettings(telegramToken = "100:post-compatible")
        val revision = currentSettingsETag()

        client.post("/api/settings") {
            header(HttpHeaders.IfMatch, revision)
            contentType(ContentType.Application.Json)
            setBody(completeSettingsJson.encodeToString(requested))
        }.apply {
            assertEquals(HttpStatusCode.OK, status)
            assertNotNull(headers[HttpHeaders.ETag])
        }
        assertEquals(requested, repository.settingsFlow.value)
    }

    @Test
    fun `Fast mode PATCH accepts only booleans and survives unrelated saves and reload`() =
        withTestApi { repository, _, configFile ->
            val ai = AISettings(provider = AIProvider.OPENAI, selectedModel = "third-party-model")
            repository.replaceSettingsForTest(AppSettings(ai = ai))

            suspend fun patchAi(field: String, value: JsonElement) = client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, currentSettingsETag())
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { putJsonObject("ai") { put(field, value) } }.toString())
            }

            assertEquals(HttpStatusCode.OK, patchAi("openAiFastMode", JsonPrimitive(true)).status)
            assertEquals(HttpStatusCode.OK, patchAi("globalContext", JsonPrimitive("updated")).status)
            val revision = currentSettingsETag()
            for (invalid in listOf(JsonNull, JsonPrimitive(0), JsonPrimitive("false"), JsonObject(emptyMap()))) {
                assertEquals(HttpStatusCode.BadRequest, patchAi("openAiFastMode", invalid).status)
            }
            assertEquals(revision, currentSettingsETag())
            val expected = ai.copy(openAiFastMode = true, globalContext = "updated")
            assertEquals(expected, SettingsChangeCoordinator.forTesting(configFile, ModelSwitchBarrier()).settingsFlow.value.ai)
            val get = client.get("/api/settings")
            val saved = Json.parseToJsonElement(get.bodyAsText()).jsonObject.getValue("ai").jsonObject
            assertEquals(JsonPrimitive(true), saved["openAiFastMode"])

            assertEquals(HttpStatusCode.OK, patchAi("openAiFastMode", JsonPrimitive(false)).status)
            assertEquals(expected.copy(openAiFastMode = false), repository.settingsFlow.value.ai)
        }

    /**
     * 验证读取和成功写入响应包含严格 PUT 所需的默认值及显式 null，可直接作为完整请求体回写。
     */
    @Test
    fun `settings responses are complete strict PUT representations`() = withTestApi { repository, _, _ ->
        val original = AppSettings(
            telegramToken = "100:roundtrip",
            proxy = ProxySettings("proxy.example.com", 1080, ProxyType.HTTP, username = null, password = null),
            ai = AISettings(),
        )
        val expectedRedacted = original.copy(telegramToken = REDACTED_SECRET_VALUE)
        repository.replaceSettingsForTest(original)

        val getResponse = client.get("/api/settings")
        assertEquals(HttpStatusCode.OK, getResponse.status)
        val body = getResponse.bodyAsText()
        assertFalse(body.contains("100:roundtrip"))
        assertTrue(body.contains("\"username\":null"))
        assertTrue(body.contains("\"password\":null"))
        assertTrue(body.contains("\"httpToolSettings\""))
        val revision = assertNotNull(getResponse.headers[HttpHeaders.ETag])

        client.put("/api/settings") {
            header(HttpHeaders.IfMatch, revision)
            contentType(ContentType.Application.Json)
            setBody(body)
        }.apply {
            assertEquals(HttpStatusCode.OK, status)
            assertEquals(expectedRedacted, completeSettingsJson.decodeFromString<AppSettings>(bodyAsText()))
        }
        assertEquals(original, repository.settingsFlow.value)
    }

    @Test
    fun `settings API redacts all configured secrets in responses while preserving plaintext on roundtrip writes`() =
        withTestApi { repository, _, configFile ->
            val saved = AppSettings(
                telegramToken = "100:real-bot-token",
                chatId = "42",
                proxy = ProxySettings("proxy.example.com", 8080, ProxyType.HTTP, "alice", "real-proxy-pass"),
                ai = AISettings(
                    provider = AIProvider.OPENAI,
                    geminiApiKey = "real-gemini-key",
                    openAiApiKey = "real-openai-key",
                    openAiBaseUrl = "https://gateway.example.com/v1",
                    selectedModel = "gpt-4.1",
                    mcpServers = listOf(
                        MCPServerConfig(
                            name = "ops",
                            url = "https://mcp.example.com/v1",
                            headers = mapOf("Authorization" to "Bearer real-mcp-secret"),
                        ),
                    ),
                ),
            )
            repository.replaceSettingsForTest(saved)

            fun assertWireBodyContainsNoSecrets(wireBody: String) {
                assertFalse(wireBody.contains("real-bot-token"))
                assertFalse(wireBody.contains("real-proxy-pass"))
                assertFalse(wireBody.contains("real-gemini-key"))
                assertFalse(wireBody.contains("real-openai-key"))
                assertFalse(wireBody.contains("real-mcp-secret"))
            }

            val getResponse = client.get("/api/settings")
            assertEquals(HttpStatusCode.OK, getResponse.status)
            val wireBody = getResponse.bodyAsText()
            assertWireBodyContainsNoSecrets(wireBody)

            val redacted = completeSettingsJson.decodeFromString<AppSettings>(wireBody)
            assertEquals(REDACTED_SECRET_VALUE, redacted.telegramToken)
            assertEquals("alice", redacted.proxy?.username)
            assertEquals(REDACTED_SECRET_VALUE, redacted.proxy?.password)
            assertEquals(REDACTED_SECRET_VALUE, redacted.ai?.geminiApiKey)
            assertEquals(REDACTED_SECRET_VALUE, redacted.ai?.openAiApiKey)
            assertEquals(mapOf("Authorization" to REDACTED_SECRET_VALUE), redacted.ai?.mcpServers?.single()?.headers)

            // 兼容聊天更新接口响应同样对全部敏感字段脱敏
            val chatUpdateResponse = client.post("/api/settings/chat") {
                header(HttpHeaders.IfMatch, assertNotNull(getResponse.headers[HttpHeaders.ETag]))
                contentType(ContentType.Application.Json)
                setBody("""{"chatId":"84"}""")
            }
            assertEquals(HttpStatusCode.OK, chatUpdateResponse.status)
            assertWireBodyContainsNoSecrets(chatUpdateResponse.bodyAsText())

            // 使用脱敏占位符在同源路径内修改 Base URL 与 MCP URL（含大小写不敏感请求头匹配），且保持代理目标不变时，真实密钥与已选模型均无损保留
            val patchResponse = client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, assertNotNull(chatUpdateResponse.headers[HttpHeaders.ETag]))
                contentType(ContentType.Application.Json)
                setBody(
                    """
                    {
                      "telegramToken":"$REDACTED_SECRET_VALUE",
                      "proxy":{"host":"PROXY.EXAMPLE.COM","port":8080,"password":"$REDACTED_SECRET_VALUE"},
                      "ai":{
                        "geminiApiKey":"$REDACTED_SECRET_VALUE",
                        "openAiApiKey":"$REDACTED_SECRET_VALUE",
                        "openAiBaseUrl":"https://gateway.example.com/v2",
                        "mcpServers":[
                          {"name":"ops","url":"https://mcp.example.com/v2","headers":{"authorization":"$REDACTED_SECRET_VALUE"}}
                        ]
                      }
                    }
                    """.trimIndent(),
                )
            }
            assertEquals(HttpStatusCode.OK, patchResponse.status)
            assertWireBodyContainsNoSecrets(patchResponse.bodyAsText())

            val afterPatch = repository.settingsFlow.value
            assertEquals("100:real-bot-token", afterPatch.telegramToken)
            assertEquals(8080, afterPatch.proxy?.port)
            assertEquals("real-proxy-pass", afterPatch.proxy?.password)
            assertEquals("real-gemini-key", afterPatch.ai?.geminiApiKey)
            assertEquals("real-openai-key", afterPatch.ai?.openAiApiKey)
            assertEquals("https://gateway.example.com/v2", afterPatch.ai?.openAiBaseUrl)
            assertEquals("gpt-4.1", afterPatch.ai?.selectedModel)
            assertEquals(
                mapOf("authorization" to "Bearer real-mcp-secret"),
                afterPatch.ai?.mcpServers?.single()?.headers,
            )

            val diskContent = configFile.readText()
            assertTrue(diskContent.contains("100:real-bot-token"))
            assertTrue(diskContent.contains("real-proxy-pass"))
            assertTrue(diskContent.contains("real-gemini-key"))
            assertTrue(diskContent.contains("real-openai-key"))
            assertTrue(diskContent.contains("Bearer real-mcp-secret"))
            assertFalse(diskContent.contains(REDACTED_SECRET_VALUE))

            val sameOriginPatch = client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, currentSettingsETag())
                contentType(ContentType.Application.Json)
                setBody("""{"proxy":{"host":"proxy.example.com"},"ai":{"openAiBaseUrl":"https://gateway.example.com:443/v3"}}""")
            }
            assertEquals(HttpStatusCode.OK, sameOriginPatch.status)
            assertWireBodyContainsNoSecrets(sameOriginPatch.bodyAsText())
            assertEquals(
                afterPatch.copy(
                    proxy = afterPatch.proxy!!.copy(host = "proxy.example.com"),
                    ai = afterPatch.ai!!.copy(openAiBaseUrl = "https://gateway.example.com:443/v3"),
                ),
                repository.settingsFlow.value,
            )
        }

    @Test
    fun `settings API rejects redacted placeholder when target secret slot has no saved value`() =
        withTestApi { repository, _, configFile ->
            val initial = AppSettings(
                telegramToken = "",
                proxy = ProxySettings("proxy.example.com", 8080, ProxyType.HTTP, null, null),
                ai = AISettings(
                    provider = AIProvider.OPENAI,
                    geminiApiKey = "",
                    openAiApiKey = "",
                    mcpServers = listOf(
                        MCPServerConfig(
                            name = "ops",
                            url = "https://mcp.example.com/v1",
                            headers = mapOf("X-Existing" to "saved-header"),
                        ),
                    ),
                ),
            )
            repository.replaceSettingsForTest(initial)
            val originalDiskContent = configFile.readText()
            val revision = currentSettingsETag()

            // 空密钥与 null 密码在读取时仍回显为空串与 null，不会误回显为脱敏占位符
            val initialRedacted = completeSettingsJson.decodeFromString<AppSettings>(client.get("/api/settings").bodyAsText())
            assertEquals("", initialRedacted.telegramToken)
            assertEquals(null, initialRedacted.proxy?.password)
            assertEquals("", initialRedacted.ai?.geminiApiKey)
            assertEquals("", initialRedacted.ai?.openAiApiKey)

            val invalidPatches = listOf(
                """{"telegramToken":"$REDACTED_SECRET_VALUE"}""",
                """{"proxy":{"username":"alice","password":"$REDACTED_SECRET_VALUE"}}""",
                """{"ai":{"geminiApiKey":"$REDACTED_SECRET_VALUE"}}""",
                """{"ai":{"openAiApiKey":"$REDACTED_SECRET_VALUE"}}""",
                """{"ai":{"mcpServers":[{"name":"brand_new","url":"https://mcp.example.com/v1","headers":{"Authorization":"$REDACTED_SECRET_VALUE"}}]}}""",
                """{"ai":{"mcpServers":[{"name":"ops","url":"https://mcp.example.com/v1","headers":{"X-New-Header":"$REDACTED_SECRET_VALUE"}}]}}""",
            )
            for (patch in invalidPatches) {
                val response = client.patch("/api/settings") {
                    header(HttpHeaders.IfMatch, revision)
                    contentType(ContentType.Application.Json)
                    setBody(patch)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status, patch)
                assertFalse(response.bodyAsText().contains(REDACTED_SECRET_VALUE))
            }

            assertEquals(initial, repository.settingsFlow.value)
            assertEquals(originalDiskContent, configFile.readText())
        }

    @Test
    fun `settings API rejects inherited and redacted secrets when credential target changes`() =
        withTestApi { repository, _, configFile ->
            val initial = AppSettings(
                telegramToken = "100:real-bot-token",
                proxy = ProxySettings("proxy.example.com", 8080, ProxyType.HTTP, "alice", "real-proxy-pass"),
                ai = AISettings(
                    provider = AIProvider.OPENAI,
                    openAiApiKey = "real-openai-key",
                    openAiBaseUrl = "",
                    mcpServers = listOf(
                        MCPServerConfig(
                            name = "ops",
                            url = "https://mcp.example.com/v1",
                            headers = mapOf("Authorization" to "Bearer real-mcp-secret"),
                        ),
                    ),
                ),
            )
            repository.replaceSettingsForTest(initial)
            val originalDiskContent = configFile.readText()
            val revision = currentSettingsETag()

            val crossTargetPatches = listOf(
                // 省略凭据或回传占位符都只能在原目标上沿用凭据。
                """{"proxy":{"host":"different-proxy.example.com"}}""",
                """{"proxy":{"port":8081}}""",
                """{"proxy":{"type":"SOCKS"}}""",
                """{"proxy":{"username":"bob"}}""",
                """{"ai":{"openAiBaseUrl":"https://different-gateway.example.com/v1"}}""",
                """{"ai":{"openAiBaseUrl":"http://api.openai.com/v1"}}""",
                """{"ai":{"openAiBaseUrl":"https://api.openai.com:8443/v1"}}""",
                """{"proxy":{"host":"evil-proxy.example.com","password":"$REDACTED_SECRET_VALUE"}}""",
                """{"proxy":{"port":8081,"password":"$REDACTED_SECRET_VALUE"}}""",
                """{"proxy":{"type":"SOCKS","password":"$REDACTED_SECRET_VALUE"}}""",
                """{"proxy":{"username":"bob","password":"$REDACTED_SECRET_VALUE"}}""",
                // 更换 OpenAI 目标域名、端口或协议时均不可复用旧密钥
                """{"ai":{"openAiBaseUrl":"https://evil.example.com/v1","openAiApiKey":"$REDACTED_SECRET_VALUE"}}""",
                """{"ai":{"openAiBaseUrl":"http://api.openai.com/v1","openAiApiKey":"$REDACTED_SECRET_VALUE"}}""",
                """{"ai":{"openAiBaseUrl":"https://api.openai.com:8443/v1","openAiApiKey":"$REDACTED_SECRET_VALUE"}}""",
                // 同名 MCP 服务器更换域名、端口或协议时不可复用旧请求头
                """{"ai":{"mcpServers":[{"name":"ops","url":"https://evil-mcp.example.com/v1","headers":{"Authorization":"$REDACTED_SECRET_VALUE"}}]}}""",
                """{"ai":{"mcpServers":[{"name":"ops","url":"https://mcp.example.com:8443/v1","headers":{"Authorization":"$REDACTED_SECRET_VALUE"}}]}}""",
                """{"ai":{"mcpServers":[{"name":"ops","url":"http://mcp.example.com/v1","headers":{"Authorization":"$REDACTED_SECRET_VALUE"}}]}}""",
            )
            for (patch in crossTargetPatches) {
                val response = client.patch("/api/settings") {
                    header(HttpHeaders.IfMatch, revision)
                    contentType(ContentType.Application.Json)
                    setBody(patch)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status, patch)
                assertFalse(response.bodyAsText().contains("real-"), patch)
            }
            assertEquals(initial, repository.settingsFlow.value)
            assertEquals(originalDiskContent, configFile.readText())
            assertEquals(revision, currentSettingsETag())

            client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, "\"${"0".repeat(64)}\"")
                contentType(ContentType.Application.Json)
                setBody(crossTargetPatches.first())
            }.apply { assertEquals(HttpStatusCode.PreconditionFailed, status) }
            assertEquals(originalDiskContent, configFile.readText())

            // 显式提供新凭据（或清空凭据）后，跨目标变更是允许的
            val explicitNewCreds = client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, revision)
                contentType(ContentType.Application.Json)
                setBody(
                    """
                    {
                      "proxy":{"host":"new-proxy.example.com","port":9090,"password":"new-proxy-pass"},
                      "ai":{
                        "openAiBaseUrl":"https://new-gateway.example.com/v1",
                        "openAiApiKey":"new-openai-key",
                        "mcpServers":[
                          {"name":"ops","url":"https://new-mcp.example.com/v1","headers":{"Authorization":"Bearer new-mcp-secret"}}
                        ]
                      }
                    }
                    """.trimIndent(),
                )
            }
            assertEquals(HttpStatusCode.OK, explicitNewCreds.status)
            assertEquals("new-proxy-pass", repository.settingsFlow.value.proxy?.password)
            assertEquals("new-openai-key", repository.settingsFlow.value.ai?.openAiApiKey)
            assertEquals(
                mapOf("Authorization" to "Bearer new-mcp-secret"),
                repository.settingsFlow.value.ai?.mcpServers?.single()?.headers,
            )
        }

    @Test
    fun `settings API allows clearing configured secrets and clears selectedModel when active API key is cleared`() =
        withTestApi { repository, _, _ ->
            repository.replaceSettingsForTest(
                AppSettings(
                    telegramToken = "100:to-clear",
                    proxy = ProxySettings("proxy.example.com", 8080, ProxyType.HTTP, "alice", "pass-to-clear"),
                    ai = AISettings(
                        provider = AIProvider.OPENAI,
                        openAiApiKey = "sk-to-clear",
                        selectedModel = "gpt-4.1",
                    ),
                ),
            )

            val response = client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, currentSettingsETag())
                contentType(ContentType.Application.Json)
                setBody(
                    """
                    {
                      "telegramToken":"",
                      "proxy":{"host":"different-proxy.example.com","username":null,"password":null},
                      "ai":{"openAiBaseUrl":"https://different-gateway.example.com/v1","openAiApiKey":""}
                    }
                    """.trimIndent(),
                )
            }
            assertEquals(HttpStatusCode.OK, response.status)
            val body = completeSettingsJson.decodeFromString<AppSettings>(response.bodyAsText())
            assertEquals("", body.telegramToken)
            assertEquals(null, body.proxy?.password)
            assertEquals("", body.ai?.openAiApiKey)
            assertEquals("", body.ai?.selectedModel)

            val cleared = repository.settingsFlow.value
            assertEquals("", cleared.telegramToken)
            assertEquals("different-proxy.example.com", cleared.proxy?.host)
            assertEquals(null, cleared.proxy?.password)
            assertEquals("https://different-gateway.example.com/v1", cleared.ai?.openAiBaseUrl)
            assertEquals("", cleared.ai?.openAiApiKey)
            assertEquals("", cleared.ai?.selectedModel)

            client.patch("/api/settings") {
                header(HttpHeaders.IfMatch, assertNotNull(response.headers[HttpHeaders.ETag]))
                contentType(ContentType.Application.Json)
                setBody("""{"proxy":{"port":8081},"ai":{"openAiBaseUrl":""}}""")
            }.apply { assertEquals(HttpStatusCode.OK, status) }
            assertEquals(8081, repository.settingsFlow.value.proxy?.port)
            assertEquals("", repository.settingsFlow.value.ai?.openAiBaseUrl)
        }

    @Test
    fun `chats endpoints scrub internal exception messages`() = withTestApi { _, telegram, _ ->
        coEvery { telegram.getSavedChats() } throws IllegalStateException("/secret/path/updates.json leaked")
        coEvery { telegram.deleteChat("42") } throws IllegalStateException("internal-token-12345")

        val getResponse = client.get("/api/chats")
        assertEquals(HttpStatusCode.InternalServerError, getResponse.status)
        assertFalse(getResponse.bodyAsText().contains("updates.json"))

        val deleteResponse = client.delete("/api/chats/42")
        assertEquals(HttpStatusCode.InternalServerError, deleteResponse.status)
        assertFalse(deleteResponse.bodyAsText().contains("internal-token-12345"))
    }

    private fun withTestApi(test: suspend ApplicationTestBuilder.(SettingsChangeCoordinator, TelegramService, File) -> Unit) {
        val temporaryDirectory = createTempDirectory("api-settings-test").toFile()
        try {
            val configFile = temporaryDirectory.resolve("settings.json")
            val repository = SettingsChangeCoordinator.forTesting(configFile, ModelSwitchBarrier())
            val telegramService = mockk<TelegramService>(relaxed = true)

            testApplication {
                application { configureTestApi(repository, telegramService) }
                test(repository, telegramService, configFile)
            }
        } finally {
            temporaryDirectory.deleteRecursively()
        }
    }

    private fun Application.configureTestApi(
        settingsChangeCoordinator: SettingsChangeCoordinator,
        telegramService: TelegramService,
    ) {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
        installApiErrorPages()
        apiModule(settingsChangeCoordinator, telegramService)
    }

    private fun assertSafeErrorBody(body: String) {
        val error = Json.parseToJsonElement(body).jsonObject["error"]?.toString()?.trim('"')
        assertNotNull(error)
        assertFalse(body.contains("kotlinx"))
    }

    private suspend fun ApplicationTestBuilder.currentSettingsETag(): String =
        client.get("/api/settings").headers[HttpHeaders.ETag]
            ?: error("设置读取响应缺少 ETag")
}

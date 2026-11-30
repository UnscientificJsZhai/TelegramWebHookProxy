package com.unscientificjszhai.tgp.service

import com.unscientificjszhai.tgp.models.*
import com.unscientificjszhai.tgp.repository.*
import io.ktor.http.HttpStatusCode
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

internal class TelegramRichOutboxTest : MessagePollerFacadeTestSupport() {
    private val accepted = TelegramApiResponse(HttpStatusCode.OK, """{"ok":true}""")
    private val rejected = TelegramApiResponse(HttpStatusCode.BadRequest, """{"ok":false,"error_code":400}""")

    @Test
    fun `text and voice AI replies persist rich plans before their first send`() = runBlocking {
        for (voiceInput in listOf(false, true)) {
            val fixture = fixture()
            val reply = "# 回复\n\n**已处理**"
            val sent = CompletableDeferred<PendingTelegramReply>()
            val release = CompletableDeferred<Unit>()
            val chat = Chat(id = 123, type = "private", firstName = "Test")
            val message = if (voiceInput) authorizedMessage(1, chat, voice = Voice("voice-id", "unique", 1))
            else authorizedMessage(1, chat, text = "问题")
            fixture.updates.saveLastUpdateId("100", 10)
            fixture.saveSettings(
                AppSettings(
                    telegramToken = "100:token",
                    ai = AISettings(agentEnabled = true, agentChatId = "123")
                )
            )
            coEvery { fixture.telegram.getUpdatesForToken("100:token", 11, 30) } returns GetUpdatesResponse(
                ok = true,
                result = listOf(Update(11, message))
            )
            coEvery { fixture.telegram.getUpdatesForToken("100:token", 12, 30) } returns GetUpdatesResponse(ok = true)
            coEvery { fixture.telegram.sendChatActionForToken(any(), any(), any()) } returns accepted
            coEvery { fixture.agent.sendMessage("问题") } returns reply
            val media = byteArrayOf(1, 2, 3)
            coEvery { fixture.telegram.getFileForToken("100:token", "voice-id") } returns FileResponse(
                true,
                TelegramFile("voice-id", "unique", filePath = "voice.ogg")
            )
            coEvery { fixture.telegram.downloadFileForToken("100:token", "voice.ogg") } returns media
            coEvery { fixture.agent.sendMessage(null, listOf(MediaData(media, "audio/ogg"))) } returns reply
            coEvery {
                fixture.telegram.sendRichMessageForToken(
                    "100:token",
                    "123",
                    any(),
                    ReplyParameters(1)
                )
            } coAnswers {
                val pending = fixture.updates.getPendingTelegramReplies("100").single()
                sent.complete(pending)
                release.await()
                accepted
            }
            fixture.poller.start()
            withTestCleanup(cleanup = {
                release.complete(Unit)
                fixture.poller.closeAndJoin()
            }) {
                val pending = withTimeout(5.seconds) { sent.await() }
                assertEquals(reply, pending.text)
                assertEquals(reply, pending.deliveryPlan?.single()?.text)
                assertEquals(TelegramRichFormat.MARKDOWN, pending.deliveryPlan?.single()?.format)
                assertEquals(1, pending.deliveryAttempts)
                release.complete(Unit)
                eventually { assertTrue(fixture.updates.getPendingTelegramReplies("100").isEmpty()) }
                coVerify(exactly = 1) { fixture.telegram.sendRichMessageForToken(any(), any(), any(), any()) }
                coVerify(exactly = 0) { fixture.telegram.sendMessageForToken(any(), any(), any(), any()) }
            }
        }
    }

    @Test
    fun `quoted rich rejection falls back locally and resumes midway after restart`() = runBlocking {
        val file = tempDirectory.resolve("rich-outbox.json")
        val source = "a".repeat(5000) + "后续"
        val plan = listOf(
            TelegramReplyPart("```text\n${source.take(5000)}\n```", 0, 5000, TelegramRichFormat.MARKDOWN),
            TelegramReplyPart("**后续**", 5000, source.length, TelegramRichFormat.MARKDOWN),
        )
        val fixture = fixture(updatesOverride = UpdatesRepository(file))
        fixture.updates.completeAgentUpdate(
            "100",
            11,
            PendingTelegramReply(11, "123", source, ReplyParameters(1), deliveryPlan = plan)
        )
        fixture.saveSettings(AppSettings(telegramToken = "100:token"))
        coEvery { fixture.telegram.getUpdatesForToken("100:token", 12, 30) } returns GetUpdatesResponse(ok = true)
        coEvery {
            fixture.telegram.sendRichMessageForToken(
                "100:token",
                "123",
                InputRichMessage(markdown = plan[0].text),
                any()
            )
        } returns rejected
        coEvery { fixture.telegram.sendMessageForToken("100:token", "123", "a".repeat(4096), null) } returns accepted
        val secondPlainStarted = CompletableDeferred<Unit>()
        val releaseSecondPlain = CompletableDeferred<Unit>()
        coEvery { fixture.telegram.sendMessageForToken("100:token", "123", "a".repeat(904), null) } coAnswers {
            secondPlainStarted.complete(Unit)
            releaseSecondPlain.await()
            accepted
        }

        fixture.poller.start()
        withTestCleanup(cleanup = {
            fixture.poller.closeAndJoin()
        }) {
            withTimeout(8.seconds) { secondPlainStarted.await() }
            val saved = UpdatesRepository(file).getPendingTelegramReplies("100").single()
            assertEquals(plan, saved.deliveryPlan)
            assertEquals(TelegramReplyDeliveryStage.PLAIN_FALLBACK, saved.deliveryStage)
            assertEquals(4096, saved.plainFallbackStart)
            coVerifyOrder {
                fixture.telegram.sendRichMessageForToken(
                    "100:token",
                    "123",
                    InputRichMessage(markdown = plan[0].text),
                    ReplyParameters(1)
                )
                fixture.telegram.sendRichMessageForToken(
                    "100:token",
                    "123",
                    InputRichMessage(markdown = plan[0].text),
                    null
                )
                fixture.telegram.sendMessageForToken("100:token", "123", "a".repeat(4096), null)
                fixture.telegram.sendMessageForToken("100:token", "123", "a".repeat(904), null)
            }
        }

        val restarted = fixture(updatesOverride = UpdatesRepository(file))
        restarted.saveSettings(AppSettings(telegramToken = "100:token"))
        coEvery { restarted.telegram.getUpdatesForToken("100:token", 12, 30) } returns GetUpdatesResponse(ok = true)
        coEvery { restarted.telegram.sendMessageForToken("100:token", "123", "a".repeat(904), null) } returns accepted
        coEvery {
            restarted.telegram.sendRichMessageForToken(
                "100:token",
                "123",
                InputRichMessage(markdown = "**后续**"),
                null
            )
        } returns accepted
        restarted.poller.start()
        withTestCleanup(cleanup = {
            restarted.poller.closeAndJoin()
        }) {
            eventually { assertTrue(restarted.updates.getPendingTelegramReplies("100").isEmpty()) }
            coVerifyOrder {
                restarted.telegram.sendMessageForToken("100:token", "123", "a".repeat(904), null)
                restarted.telegram.sendRichMessageForToken(
                    "100:token",
                    "123",
                    InputRichMessage(markdown = "**后续**"),
                    null
                )
            }
            coVerify(exactly = 1) { restarted.telegram.sendMessageForToken(any(), any(), any(), any()) }
            coVerify(exactly = 1) { restarted.telegram.sendRichMessageForToken(any(), any(), any(), any()) }
            coVerify(exactly = 0) { restarted.agent.sendMessage(any<String>()) }
        }
    }

    @Test
    fun `temporary rich failures keep format and quoted state until accepted`() = runBlocking {
        val fixture = fixture()
        val plan = listOf(TelegramReplyPart("**回复**", 0, 2, TelegramRichFormat.MARKDOWN))
        fixture.updates.completeAgentUpdate(
            "100",
            11,
            PendingTelegramReply(11, "123", "回复", ReplyParameters(1), deliveryPlan = plan)
        )
        fixture.saveSettings(AppSettings(telegramToken = "100:token"))
        coEvery { fixture.telegram.getUpdatesForToken("100:token", 12, 30) } returns GetUpdatesResponse(ok = true)
        val attempts = AtomicInteger()
        val failures = listOf(
            TelegramApiResponse(HttpStatusCode.TooManyRequests, """{"ok":false}"""),
            TelegramApiResponse(HttpStatusCode.ServiceUnavailable, """{"ok":false}"""),
            TelegramApiResponse(HttpStatusCode.RequestTimeout, """{"ok":false}"""),
            TelegramApiResponse(HttpStatusCode.OK, """{"ok":"true"}"""),
        )
        coEvery {
            fixture.telegram.sendRichMessageForToken(
                "100:token",
                "123",
                InputRichMessage(markdown = "**回复**"),
                ReplyParameters(1)
            )
        } coAnswers {
            val pending = fixture.updates.getPendingTelegramReplies("100").single()
            assertEquals(TelegramReplyDeliveryStage.ORIGINAL, pending.deliveryStage)
            assertEquals(0, pending.nextPartIndex)
            assertTrue(pending.deliveryAttempts > 0, "发请求前已持久化次数")
            when (val attempt = attempts.getAndIncrement()) {
                in failures.indices -> failures[attempt]
                failures.size -> throw IOException("unknown network outcome")
                else -> accepted
            }
        }
        fixture.poller.start()
        withTestCleanup(cleanup = {
            fixture.poller.closeAndJoin()
        }) {
            eventually(10.seconds) { assertTrue(fixture.updates.getPendingTelegramReplies("100").isEmpty()) }
            assertEquals(failures.size + 2, attempts.get())
            coVerify(exactly = 0) { fixture.telegram.sendMessageForToken(any(), any(), any(), any()) }
        }
    }

    @Test
    fun `proactive message handles rich local fallback rate limit and resumes across restart`() = runBlocking {
        val file = tempDirectory.resolve("proactive-rich-outbox.json")
        val source = "b".repeat(5000) + "尾部总结"
        val plan = listOf(
            TelegramReplyPart("```text\n${source.take(5000)}\n```", 0, 5000, TelegramRichFormat.MARKDOWN),
            TelegramReplyPart("**尾部总结**", 5000, source.length, TelegramRichFormat.MARKDOWN),
        )
        val fixture = fixture(updatesOverride = UpdatesRepository(file))
        fixture.saveSettings(
            AppSettings(
                telegramToken = "100:token",
                ai = AISettings(agentEnabled = true, agentChatId = "123"),
            ),
        )
        assertTrue(
            fixture.updates.enqueueProactiveTelegramMessage(
                "100",
                PendingProactiveTelegramMessage(
                    messageId = "proactive-1",
                    chatId = "123",
                    tokenFingerprint = telegramTokenOutboxFingerprint("100:token"),
                    text = source,
                    deliveryPlan = plan,
                ),
            ),
        )
        coEvery { fixture.telegram.getUpdatesForToken("100:token", null, 0) } returns GetUpdatesResponse(ok = true)
        coEvery { fixture.telegram.getUpdatesForToken("100:token", 1, 30) } returns GetUpdatesResponse(ok = true)

        val richCalls = AtomicInteger(0)
        coEvery {
            fixture.telegram.sendRichMessageForToken(
                "100:token",
                "123",
                InputRichMessage(markdown = plan[0].text),
                null,
            )
        } coAnswers {
            if (richCalls.getAndIncrement() == 0) {
                TelegramApiResponse(
                    HttpStatusCode.TooManyRequests,
                    """{"ok":false,"error_code":429,"parameters":{"retry_after":1}}""",
                )
            } else {
                rejected
            }
        }
        coEvery { fixture.telegram.sendMessageForToken("100:token", "123", "b".repeat(4096), null) } returns accepted
        val secondPlainEntered = CompletableDeferred<Unit>()
        val releaseSecondPlain = CompletableDeferred<Unit>()
        coEvery { fixture.telegram.sendMessageForToken("100:token", "123", "b".repeat(904), null) } coAnswers {
            secondPlainEntered.complete(Unit)
            releaseSecondPlain.await()
            accepted
        }

        fixture.poller.start()
        fixture.poller.signalOutboxForBot("100")
        withTestCleanup(cleanup = {
            fixture.poller.closeAndJoin()
        }) {
            withTimeout(8.seconds) { secondPlainEntered.await() }
            val saved = UpdatesRepository(file).getPendingProactiveMessages("100").single()
            assertEquals(TelegramReplyDeliveryStage.PLAIN_FALLBACK, saved.deliveryStage)
            assertEquals(4096, saved.plainFallbackStart)
        }

        // 模拟进程重启后使用同一 Token 断点续传剩余片段
        val restarted = fixture(updatesOverride = UpdatesRepository(file))
        restarted.saveSettings(
            AppSettings(
                telegramToken = "100:token",
                ai = AISettings(agentEnabled = true, agentChatId = "123"),
            ),
        )
        coEvery { restarted.telegram.getUpdatesForToken("100:token", null, 0) } returns GetUpdatesResponse(ok = true)
        coEvery { restarted.telegram.getUpdatesForToken("100:token", 1, 30) } returns GetUpdatesResponse(ok = true)
        coEvery { restarted.telegram.sendMessageForToken("100:token", "123", "b".repeat(904), null) } returns accepted
        coEvery {
            restarted.telegram.sendRichMessageForToken(
                "100:token",
                "123",
                InputRichMessage(markdown = "**尾部总结**"),
                null,
            )
        } returns accepted

        restarted.poller.start()
        withTestCleanup(cleanup = {
            restarted.poller.closeAndJoin()
        }) {
            eventually(8.seconds) { assertTrue(restarted.updates.getPendingProactiveMessages("100").isEmpty()) }
            coVerifyOrder {
                restarted.telegram.sendMessageForToken("100:token", "123", "b".repeat(904), null)
                restarted.telegram.sendRichMessageForToken(
                    "100:token",
                    "123",
                    InputRichMessage(markdown = "**尾部总结**"),
                    null,
                )
            }
        }
    }

    @Test
    fun `proactive message remaining chunks are dropped immediately on same bot token rotation or chat change`() = runBlocking {
        // 1. 同一 botId 密钥轮换（100:old -> 100:new）时立即删除旧主动消息且绝不用新密钥发送
        val tokenRotateFixture = fixture()
        val fullText = "c".repeat(4096) + "tail"
        tokenRotateFixture.saveSettings(
            AppSettings(
                telegramToken = "100:old",
                ai = AISettings(agentEnabled = true, agentChatId = "123"),
            ),
        )
        coEvery { tokenRotateFixture.telegram.getUpdatesForToken(any(), any(), any()) } returns GetUpdatesResponse(ok = true)
        val firstChunkEntered = CompletableDeferred<Unit>()
        val releaseFirstChunk = CompletableDeferred<Unit>()
        coEvery { tokenRotateFixture.telegram.sendMessageForToken("100:old", "123", "c".repeat(4096), null) } coAnswers {
            firstChunkEntered.complete(Unit)
            releaseFirstChunk.await()
            accepted
        }
        tokenRotateFixture.poller.start()
        withTestCleanup(cleanup = {
            releaseFirstChunk.complete(Unit)
            tokenRotateFixture.poller.closeAndJoin()
        }) {
            assertTrue(
                tokenRotateFixture.updates.enqueueProactiveTelegramMessage(
                    "100",
                    PendingProactiveTelegramMessage(
                        messageId = "rot-1",
                        chatId = "123",
                        tokenFingerprint = telegramTokenOutboxFingerprint("100:old"),
                        text = fullText,
                    ),
                ),
            )
            tokenRotateFixture.poller.signalOutboxForBot("100")
            withTimeout(5.seconds) { firstChunkEntered.await() }

            // 在首段发送中途将 Token 轮换为同一 botId 的新密钥 100:new
            tokenRotateFixture.saveSettings(
                AppSettings(
                    telegramToken = "100:new",
                    ai = AISettings(agentEnabled = true, agentChatId = "123"),
                ),
            )
            releaseFirstChunk.complete(Unit)

            eventually(5.seconds) {
                assertTrue(tokenRotateFixture.updates.getPendingProactiveMessages("100").isEmpty())
            }
            coVerify(exactly = 0) { tokenRotateFixture.telegram.sendMessageForToken("100:new", any(), any(), any()) }
        }

        // 2. agentChatId 变更时同样立即丢弃待投递主动消息，不向旧或新会话发送
        val chatChangeFixture = fixture()
        chatChangeFixture.saveSettings(
            AppSettings(
                telegramToken = "100:stable",
                ai = AISettings(agentEnabled = true, agentChatId = "999"),
            ),
        )
        coEvery { chatChangeFixture.telegram.getUpdatesForToken(any(), any(), any()) } returns GetUpdatesResponse(ok = true)
        assertTrue(
            chatChangeFixture.updates.enqueueProactiveTelegramMessage(
                "100",
                PendingProactiveTelegramMessage(
                    messageId = "chat-mismatch-1",
                    chatId = "123",
                    tokenFingerprint = telegramTokenOutboxFingerprint("100:stable"),
                    text = "stale-chat-proactive",
                ),
            ),
        )
        chatChangeFixture.poller.start()
        withTestCleanup(cleanup = {
            chatChangeFixture.poller.closeAndJoin()
        }) {
            eventually(5.seconds) {
                assertTrue(chatChangeFixture.updates.getPendingProactiveMessages("100").isEmpty())
            }
            coVerify(exactly = 0) { chatChangeFixture.telegram.sendMessageForToken(any(), any(), any(), any()) }
        }
    }

    @Test
    fun `rate limited head reply blocks later replies and proactive messages for the same chat without blocking other chats`() =
        runBlocking {
            val f = fixture()
            f.saveSettings(
                AppSettings(
                    telegramToken = "100:rate-order",
                    ai = AISettings(agentEnabled = true, agentChatId = "123"),
                ),
            )
            coEvery { f.telegram.getUpdatesForToken(any(), any(), any()) } returns GetUpdatesResponse(ok = true)

            val part1 = "a".repeat(4096)
            val part2 = "tail-after-429"
            val sentOrder = java.util.Collections.synchronizedList(mutableListOf<String>())
            val part2RateLimited = CompletableDeferred<Unit>()
            val otherChatDelivered = CompletableDeferred<Unit>()
            val allDelivered = CompletableDeferred<Unit>()
            var part2Attempts = 0

            coEvery { f.telegram.sendMessageForToken("100:rate-order", any(), any(), any()) } coAnswers {
                val chatId = arg<String>(1)
                val text = arg<String>(2)
                when {
                    chatId == "123" && text == part1 -> {
                        sentOrder.add("chat123:r1-part1")
                        accepted
                    }

                    chatId == "123" && text == part2 -> {
                        part2Attempts++
                        if (part2Attempts == 1) {
                            sentOrder.add("chat123:r1-part2-429")
                            part2RateLimited.complete(Unit)
                            TelegramApiResponse(
                                HttpStatusCode.TooManyRequests,
                                """{"ok":false,"error_code":429,"description":"Too Many Requests: retry after 1","parameters":{"retry_after":1}}""",
                            )
                        } else {
                            sentOrder.add("chat123:r1-part2")
                            accepted
                        }
                    }

                    chatId == "456" && text == "other-chat" -> {
                        sentOrder.add("chat456:r3")
                        otherChatDelivered.complete(Unit)
                        accepted
                    }

                    chatId == "123" && text == "later-reply" -> {
                        sentOrder.add("chat123:r2")
                        accepted
                    }

                    chatId == "123" && text == "later-proactive" -> {
                        sentOrder.add("chat123:proactive")
                        allDelivered.complete(Unit)
                        accepted
                    }

                    else -> accepted
                }
            }

            // 仅先入队 R1（两片），等第 2 片触发 429 退避后再入队同聊天的 R2、主动消息以及另一聊天的 R3
            f.updates.updateData("100") { current ->
                current.copy(
                    lastUpdateId = 10L,
                    pendingTelegramReplies = listOf(
                        PendingTelegramReply(
                            updateId = 10L,
                            chatId = "123",
                            text = part1 + part2,
                        ),
                    ),
                )
            }
            f.poller.start()
            withTestCleanup(cleanup = {
                f.poller.closeAndJoin()
            }) {
                f.poller.signalOutboxForBot("100")
                withTimeout(5.seconds) { part2RateLimited.await() }

                // 在 R1 退避期间，向同一聊天 123 追加后续回复 R2 与主动消息，同时向另一聊天 456 追加回复 R3
                f.updates.updateData("100") { current ->
                    current.copy(
                        lastUpdateId = 12L,
                        pendingTelegramReplies = current.pendingTelegramReplies + listOf(
                            PendingTelegramReply(updateId = 11L, chatId = "123", text = "later-reply"),
                            PendingTelegramReply(updateId = 12L, chatId = "456", text = "other-chat"),
                        ),
                    )
                }
                assertTrue(
                    f.updates.enqueueProactiveTelegramMessage(
                        "100",
                        PendingProactiveTelegramMessage(
                            messageId = "proactive-after-429",
                            chatId = "123",
                            tokenFingerprint = telegramTokenOutboxFingerprint("100:rate-order"),
                            text = "later-proactive",
                        ),
                    ),
                )
                // 入队信号立即唤醒 worker
                f.poller.signalOutboxForBot("100")

                // 另一聊天 456 的消息应立即投递，不被聊天 123 的退避阻塞
                withTimeout(5.seconds) { otherChatDelivered.await() }
                // 全部消息最终按严格顺序完成投递
                withTimeout(10.seconds) { allDelivered.await() }
                eventually(5.seconds) {
                    assertTrue(f.updates.getPendingTelegramReplies("100").isEmpty())
                    assertTrue(f.updates.getPendingProactiveMessages("100").isEmpty())
                }

                // 验证聊天 123 内部严格保持 r1-part1 -> r1-part2-429 -> r1-part2 -> r2 -> proactive，没有插队
                val chat123Order = sentOrder.filter { it.startsWith("chat123:") }
                assertEquals(
                    listOf(
                        "chat123:r1-part1",
                        "chat123:r1-part2-429",
                        "chat123:r1-part2",
                        "chat123:r2",
                        "chat123:proactive",
                    ),
                    chat123Order,
                )
            }
        }
}

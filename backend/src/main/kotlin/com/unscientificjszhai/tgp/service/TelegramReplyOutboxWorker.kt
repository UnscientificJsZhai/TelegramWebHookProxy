package com.unscientificjszhai.tgp.service

import com.unscientificjszhai.tgp.models.InputRichMessage
import com.unscientificjszhai.tgp.models.ReplyParameters
import com.unscientificjszhai.tgp.repository.FallbackFailureCommitResult
import com.unscientificjszhai.tgp.repository.PendingProactiveTelegramMessage
import com.unscientificjszhai.tgp.repository.PendingTelegramReply
import com.unscientificjszhai.tgp.repository.RetryCheckpointCommitResult
import com.unscientificjszhai.tgp.repository.TelegramReplyDeliveryStage
import com.unscientificjszhai.tgp.repository.UpdatesRepository
import com.unscientificjszhai.tgp.repository.isFirstOriginalPart
import com.unscientificjszhai.tgp.repository.isRichDelivery
import com.unscientificjszhai.tgp.repository.originalDeliveryText
import com.unscientificjszhai.tgp.repository.telegramTokenOutboxFingerprint
import com.unscientificjszhai.tgp.utils.SafeLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.Logger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val TELEGRAM_REPLY_FALLBACK_MESSAGE = "抱歉，上一条回复未能发送。"
private const val TELEGRAM_PROACTIVE_FALLBACK_MESSAGE = "抱歉，上一条主动消息未能发送。"

/** 限制秒数相加时饱和到 Long.MAX_VALUE，避免异常响应导致期限溢出。 */
internal fun telegramReplyRateLimitDeadline(nowEpochMillis: Long, retryAfterSeconds: Long): Long {
    require(retryAfterSeconds > 0)
    val now = nowEpochMillis.coerceAtLeast(0)
    return if (retryAfterSeconds > (Long.MAX_VALUE - now) / 1_000) {
        Long.MAX_VALUE
    } else {
        now + retryAfterSeconds * 1_000
    }
}

/**
 * 按持久化顺序投递 Telegram 回复与主动消息；worker 始终运行在所属 [PollingSession.scope]。
 *
 * @param runtime 提供当前会话复核和线性化仓储操作的共享运行时。
 * @param telegramService 发送已持久化回复的 Telegram 服务。
 * @param updatesRepository 读取并推进回复与主动消息 outbox 的仓储。
 * @param admissionPolicy 在创建回复时复核原消息授权的策略。
 * @param settingsChangeCoordinator 提供当前 AI 启用态与目标会话标识快照以复核主动消息授权。
 * @param logger 记录投递与恢复结果的日志器。
 */
internal class TelegramReplyOutboxWorker(
    private val runtime: MessagePollingRuntime,
    private val telegramService: TelegramService,
    private val updatesRepository: UpdatesRepository,
    private val admissionPolicy: UpdateAdmissionPolicy,
    private val settingsChangeCoordinator: SettingsChangeCoordinator,
    private val logger: Logger,
) {
    /**
     * 持续投递当前会话的待发送回复与主动消息，直至会话被取消或信号通道关闭。
     *
     * @param session 拥有 outbox worker 与唤醒信号的轮询会话。
     */
    suspend fun run(session: PollingSession) {
        while (currentCoroutineContext().isActive) {
            when (val delivery = deliverNextPendingItem(session)) {
                OutboxDelivery.DELIVERED -> Unit
                OutboxDelivery.EMPTY -> {
                    if (session.outboxSignal.receiveCatching().getOrNull() == null) {
                        return
                    }
                }

                OutboxDelivery.RETRY -> {
                    withTimeoutOrNull(1.seconds) {
                        session.outboxSignal.receiveCatching().getOrNull()
                    }
                }

                is OutboxDelivery.DEFERRED -> {
                    val remaining =
                        (delivery.nextDeliveryAtEpochMillis - System.currentTimeMillis()
                            .coerceAtLeast(0)).coerceAtLeast(1)
                    val signalResult = withTimeoutOrNull(remaining.coerceAtMost(60_000).milliseconds) {
                        session.outboxSignal.receiveCatching()
                    }
                    if (signalResult != null && signalResult.isClosed) {
                        return
                    }
                }
            }
        }
    }

    /**
     * 优先投递未处于限流期的被动回复，其次投递主动消息；对已失去 Token 指纹或目标会话授权的主动消息立即原子清理。
     */
    private suspend fun deliverNextPendingItem(session: PollingSession): OutboxDelivery {
        val snapshot = try {
            runtime.readForCurrent(session) {
                updatesRepository.getPendingTelegramReplies(session.botId) to
                    updatesRepository.getPendingProactiveMessages(session.botId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(
                "Failed to read Telegram outbox for bot {}; retrying later; category={}",
                session.botId,
                SafeLogging.failureCategory(e).wireName,
            )
            return OutboxDelivery.RETRY
        } ?: return if (runtime.isCurrent(session)) OutboxDelivery.EMPTY else OutboxDelivery.RETRY

        val (replies, proactiveMessages) = snapshot
        proactiveMessages.firstOrNull { !isProactiveMessageAuthorized(session, it) }?.let { unauthorized ->
            return revokeUnauthorizedProactiveMessage(session, unauthorized.messageId)
        }

        val now = System.currentTimeMillis()
        // 同一聊天内保持队头顺序与退避期限：若某聊天的较早回复或主动消息处于退避期，
        // 则阻止该聊天的后续回复与主动消息插队发出，同时允许其他无退避的聊天继续投递。
        val blockedChatIds = HashSet<String>()
        var earliestDeadline: Long? = null
        for (pendingReply in replies) {
            if (pendingReply.chatId in blockedChatIds) {
                continue
            }
            if (pendingReply.nextDeliveryAtEpochMillis > now) {
                blockedChatIds.add(pendingReply.chatId)
                earliestDeadline = minOf(earliestDeadline ?: Long.MAX_VALUE, pendingReply.nextDeliveryAtEpochMillis)
                continue
            }
            return deliverPendingReply(session, pendingReply)
        }
        for (pendingMessage in proactiveMessages) {
            if (pendingMessage.chatId in blockedChatIds) {
                continue
            }
            if (pendingMessage.nextDeliveryAtEpochMillis > now) {
                blockedChatIds.add(pendingMessage.chatId)
                earliestDeadline = minOf(earliestDeadline ?: Long.MAX_VALUE, pendingMessage.nextDeliveryAtEpochMillis)
                continue
            }
            return deliverProactiveMessage(session, pendingMessage)
        }
        if (replies.isEmpty() && proactiveMessages.isEmpty()) {
            return if (runtime.isCurrent(session)) OutboxDelivery.EMPTY else OutboxDelivery.RETRY
        }
        return OutboxDelivery.DEFERRED(earliestDeadline ?: now)
    }

    /**
     * 每次网络请求前先持久化投递次数；只有 Telegram HTTP 和正文均成功后才在线性化门内推进被动回复 outbox。
     */
    private suspend fun deliverPendingReply(
        session: PollingSession,
        pendingReply: PendingTelegramReply,
    ): OutboxDelivery {
        var replyToSend: PendingTelegramReply? = null
        val deliveryPrepared = try {
            runtime.saveForCurrent(session) {
                replyToSend =
                    updatesRepository.preparePendingTelegramReplyDelivery(session.botId, pendingReply.updateId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(
                "Failed to persist Telegram outbox delivery attempt for update {}; not sending it; category={}",
                pendingReply.updateId,
                SafeLogging.failureCategory(e).wireName,
            )
            return OutboxDelivery.RETRY
        }
        if (!deliveryPrepared) {
            return OutboxDelivery.RETRY
        }
        val reply = replyToSend ?: return OutboxDelivery.DELIVERED

        val response = try {
            runtime.ensureCurrent(session)
            if (reply.isRichDelivery()) {
                telegramService.sendRichMessageForToken(
                    session.token,
                    reply.chatId,
                    InputRichMessage(markdown = reply.deliveryText()),
                    reply.deliveryReplyParameters(),
                )
            } else {
                telegramService.sendMessageForToken(
                    session.token,
                    reply.chatId,
                    reply.deliveryText(),
                    reply.deliveryReplyParameters()
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "Telegram outbox send failed for update {} of bot {}; retrying later; category={}",
                reply.updateId,
                session.botId,
                SafeLogging.failureCategory(e).wireName,
            )
            null
        }
        if (response?.isTelegramAccepted() != true) {
            val retryAfterSeconds = response?.rateLimitRetryAfterSeconds()
            if (retryAfterSeconds != null) {
                val deadline = telegramReplyRateLimitDeadline(System.currentTimeMillis(), retryAfterSeconds)
                val deferred = try {
                    // 旧会话的 429 对同一 Bot 仍有效；仓储快照 CAS 阻止它覆盖新会话已推进的回复。
                    updatesRepository.deferRateLimitedPendingTelegramReply(session.botId, reply, deadline)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.error(
                        "Failed to persist Telegram rate limit for reply {}; retaining its attempt; category={}",
                        reply.updateId,
                        SafeLogging.failureCategory(e).wireName,
                    )
                    false
                }
                return if (deferred) OutboxDelivery.DEFERRED(deadline) else OutboxDelivery.RETRY
            }
            if (reply.deliveryStage == TelegramReplyDeliveryStage.FALLBACK) {
                if (response?.isPermanentTelegramRejection() != true) return OutboxDelivery.RETRY
                var result = FallbackFailureCommitResult.STALE
                val failureRecorded = try {
                    runtime.saveForCurrent(session) {
                        result = updatesRepository.recordPendingTelegramReplyFallbackFailure(session.botId, reply)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.error(
                        "Failed to persist Telegram fallback failure for reply {}; retaining it; category={}",
                        reply.updateId,
                        SafeLogging.failureCategory(e).wireName,
                    )
                    false
                }
                if (!failureRecorded) return OutboxDelivery.RETRY
                if (result == FallbackFailureCommitResult.DISCARDED) {
                    logger.warn(
                        "Telegram fallback reply {} of bot {} was rejected three times; terminating that reply.",
                        reply.updateId,
                        session.botId,
                    )
                    return OutboxDelivery.DELIVERED
                }
                return OutboxDelivery.RETRY
            }
            val replacement = when {
                response?.isPermanentTelegramRejection() == true &&
                        reply.shouldRetryFirstChunkWithoutReplyParameters() ->
                    reply.withoutFirstChunkReplyParameters()

                response?.isPermanentTelegramRejection() == true && reply.isRichDelivery() -> reply.copy(
                    replyParameters = null,
                    deliveryStage = TelegramReplyDeliveryStage.PLAIN_FALLBACK,
                    deliveryAttempts = 0,
                    permanentRejectionCount = 0,
                    plainFallbackStart = 0,
                )

                response?.isPermanentTelegramRejection() == true -> reply.afterPermanentTelegramRejection()
                else -> reply.afterRetryableTelegramFailure()
            }
            if (replacement == reply) {
                logger.warn(
                    "Telegram did not accept outbox reply chunk for update {} of bot {}; retrying later.",
                    reply.updateId,
                    session.botId,
                )
                return OutboxDelivery.RETRY
            }
            var replaced = false
            val replacementPersisted = try {
                runtime.saveForCurrent(session) {
                    replaced = updatesRepository.replacePendingTelegramReply(session.botId, reply, replacement)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(
                    "Failed to persist Telegram outbox delivery state for reply {}; retrying later; category={}",
                    reply.updateId,
                    SafeLogging.failureCategory(e).wireName,
                )
                false
            }
            if (!replacementPersisted || !replaced) {
                return OutboxDelivery.RETRY
            }
            if (replacement.deliveryStage == TelegramReplyDeliveryStage.FALLBACK) {
                logger.warn(
                    "Telegram permanently rejected outbox reply {} of bot {} twice; sending fallback next.",
                    reply.updateId,
                    session.botId,
                )
            } else if (
                response?.isPermanentTelegramRejection() == true &&
                reply.shouldRetryFirstChunkWithoutReplyParameters()
            ) {
                logger.warn(
                    "Telegram permanently rejected the quoted first chunk for outbox reply {} of bot {}; retrying original without reply parameters.",
                    reply.updateId,
                    session.botId,
                )
            } else if (reply.isRichDelivery() && replacement.deliveryStage == TelegramReplyDeliveryStage.PLAIN_FALLBACK) {
                logger.warn(
                    "Telegram 明确拒绝回复 {} 的富片段 {}；下一次投递仅降级该片段原文。",
                    reply.updateId,
                    reply.nextPartIndex,
                )
            } else if (replacement.permanentRejectionCount == 0) {
                logger.warn(
                    "Telegram retryable failure reset permanent rejection count for outbox reply {} of bot {}.",
                    reply.updateId,
                    session.botId,
                )
            } else {
                logger.warn(
                    "Telegram permanently rejected outbox reply {} of bot {}; retaining original for one final retry.",
                    reply.updateId,
                    session.botId,
                )
            }
            return OutboxDelivery.RETRY
        }

        val advanced = try {
            runtime.acknowledgeOutboxDelivery(session) {
                updatesRepository.advancePendingTelegramReplyDelivery(session.botId, reply)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(
                "Failed to persist delivered Telegram outbox reply chunk {}; retaining it; category={}",
                reply.updateId,
                SafeLogging.failureCategory(e).wireName,
            )
            false
        }
        return if (advanced) OutboxDelivery.DELIVERED else OutboxDelivery.RETRY
    }

    private fun isProactiveMessageAuthorized(
        session: PollingSession,
        message: PendingProactiveTelegramMessage,
    ): Boolean {
        if (telegramTokenOutboxFingerprint(session.token) != message.tokenFingerprint) {
            return false
        }
        val aiSettings = settingsChangeCoordinator.settingsFlow.value.ai ?: return false
        return aiSettings.agentEnabled && aiSettings.agentChatId == message.chatId
    }

    private fun revokeUnauthorizedProactiveMessage(
        session: PollingSession,
        messageId: String,
    ): OutboxDelivery {
        val cleaned = try {
            runtime.saveForCurrent(session) {
                updatesRepository.removePendingProactiveMessage(session.botId, messageId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(
                "Failed to revoke unauthorized proactive Telegram message {} for bot {}; retrying later; category={}",
                messageId,
                session.botId,
                SafeLogging.failureCategory(e).wireName,
            )
            return OutboxDelivery.RETRY
        }
        if (cleaned) {
            logger.info(
                "Dropped proactive Telegram outbox message {} for bot {} because token or target chat changed.",
                messageId,
                session.botId,
            )
        }
        return if (cleaned) OutboxDelivery.DELIVERED else OutboxDelivery.RETRY
    }

    private suspend fun deliverProactiveMessage(
        session: PollingSession,
        pendingMessage: PendingProactiveTelegramMessage,
    ): OutboxDelivery {
        var messageToSend: PendingProactiveTelegramMessage? = null
        var revokedBeforePrepare = false
        val deliveryPrepared = try {
            runtime.saveForCurrent(session) {
                if (!isProactiveMessageAuthorized(session, pendingMessage)) {
                    updatesRepository.removePendingProactiveMessage(session.botId, pendingMessage.messageId)
                    revokedBeforePrepare = true
                } else {
                    messageToSend =
                        updatesRepository.preparePendingProactiveMessageDelivery(session.botId, pendingMessage.messageId)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(
                "Failed to persist Telegram proactive outbox attempt for message {}; not sending it; category={}",
                pendingMessage.messageId,
                SafeLogging.failureCategory(e).wireName,
            )
            return OutboxDelivery.RETRY
        }
        if (!deliveryPrepared) {
            return OutboxDelivery.RETRY
        }
        if (revokedBeforePrepare) {
            return OutboxDelivery.DELIVERED
        }
        val message = messageToSend ?: return OutboxDelivery.DELIVERED

        if (!isProactiveMessageAuthorized(session, message)) {
            return revokeUnauthorizedProactiveMessage(session, message.messageId)
        }

        val response = try {
            runtime.ensureCurrent(session)
            if (!isProactiveMessageAuthorized(session, message)) {
                return revokeUnauthorizedProactiveMessage(session, message.messageId)
            }
            if (message.isRichDelivery()) {
                telegramService.sendRichMessageForToken(
                    session.token,
                    message.chatId,
                    InputRichMessage(markdown = message.deliveryText()),
                    null,
                )
            } else {
                telegramService.sendMessageForToken(
                    session.token,
                    message.chatId,
                    message.deliveryText(),
                    null,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "Telegram proactive outbox send failed for message {} of bot {}; retrying later; category={}",
                message.messageId,
                session.botId,
                SafeLogging.failureCategory(e).wireName,
            )
            null
        }
        if (response?.isTelegramAccepted() != true) {
            val retryAfterSeconds = response?.rateLimitRetryAfterSeconds()
            if (retryAfterSeconds != null) {
                val deadline = telegramReplyRateLimitDeadline(System.currentTimeMillis(), retryAfterSeconds)
                val deferred = try {
                    updatesRepository.deferRateLimitedPendingProactiveMessage(session.botId, message, deadline)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.error(
                        "Failed to persist Telegram rate limit for proactive message {}; retaining its attempt; category={}",
                        message.messageId,
                        SafeLogging.failureCategory(e).wireName,
                    )
                    false
                }
                return if (deferred) OutboxDelivery.DEFERRED(deadline) else OutboxDelivery.RETRY
            }
            if (message.deliveryStage == TelegramReplyDeliveryStage.FALLBACK) {
                if (response?.isPermanentTelegramRejection() != true) return OutboxDelivery.RETRY
                var result = FallbackFailureCommitResult.STALE
                val failureRecorded = try {
                    runtime.saveForCurrent(session) {
                        result = updatesRepository.recordPendingProactiveMessageFallbackFailure(session.botId, message)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.error(
                        "Failed to persist Telegram fallback failure for proactive message {}; retaining it; category={}",
                        message.messageId,
                        SafeLogging.failureCategory(e).wireName,
                    )
                    false
                }
                if (!failureRecorded) return OutboxDelivery.RETRY
                if (result == FallbackFailureCommitResult.DISCARDED) {
                    logger.warn(
                        "Telegram fallback proactive message {} of bot {} was rejected three times; terminating it.",
                        message.messageId,
                        session.botId,
                    )
                    return OutboxDelivery.DELIVERED
                }
                return OutboxDelivery.RETRY
            }
            val replacement = when {
                response?.isPermanentTelegramRejection() == true && message.isRichDelivery() -> message.copy(
                    deliveryStage = TelegramReplyDeliveryStage.PLAIN_FALLBACK,
                    deliveryAttempts = 0,
                    permanentRejectionCount = 0,
                    plainFallbackStart = 0,
                )

                response?.isPermanentTelegramRejection() == true -> message.afterPermanentTelegramRejection()
                else -> message.afterRetryableTelegramFailure()
            }
            if (replacement == message) {
                logger.warn(
                    "Telegram did not accept proactive outbox chunk for message {} of bot {}; retrying later.",
                    message.messageId,
                    session.botId,
                )
                return OutboxDelivery.RETRY
            }
            var replaced = false
            val replacementPersisted = try {
                runtime.saveForCurrent(session) {
                    replaced = updatesRepository.replacePendingProactiveMessage(session.botId, message, replacement)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(
                    "Failed to persist proactive outbox delivery state for message {}; retrying later; category={}",
                    message.messageId,
                    SafeLogging.failureCategory(e).wireName,
                )
                false
            }
            if (!replacementPersisted || !replaced) {
                return OutboxDelivery.RETRY
            }
            return OutboxDelivery.RETRY
        }

        val advanced = try {
            runtime.acknowledgeOutboxDelivery(session) {
                updatesRepository.advancePendingProactiveMessageDelivery(session.botId, message)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(
                "Failed to persist delivered proactive Telegram outbox chunk {}; retaining it; category={}",
                message.messageId,
                SafeLogging.failureCategory(e).wireName,
            )
            false
        }
        return if (advanced) OutboxDelivery.DELIVERED else OutboxDelivery.RETRY
    }

    /**
     * 在仍持有匹配授权票据时把回复和源更新偏移量原子写入 outbox。
     *
     * @param session 回复所属的当前轮询会话。
     * @param ticket 更新通过准入时捕获的设置票据。
     * @param authorization 原消息携带的授权事实。
     * @param updateId 回复对应的 Telegram 更新标识。
     * @param expectedRetryCheckpointTarget 提交 offset 时必须匹配的重试检查点目标。
     * @param text 要持久化并发送的回复文本。
     * @return 持久化完成后对轮询 offset 的处理要求。
     */
    suspend fun persistAuthorizedReply(
        session: PollingSession,
        ticket: AdmissionTicket,
        authorization: AuthorizedMessageContext,
        updateId: Long,
        expectedRetryCheckpointTarget: Long?,
        text: String,
    ): UpdateCompletion {
        val committed = when (
            val result = admissionPolicy.runWhenAuthorized(session, ticket, authorization) {
                runtime.writeForCurrent(session) {
                    updatesRepository.completeAgentUpdateAtRetryCheckpoint(
                        botId = session.botId,
                        updateId = updateId,
                        reply = PendingTelegramReply(
                            updateId = updateId,
                            chatId = authorization.chatId,
                            text = text,
                            replyParameters = ReplyParameters(authorization.messageId),
                        ),
                        expectedRetryTarget = expectedRetryCheckpointTarget,
                    )
                }
            }
        ) {
            AuthorizedEffect.Confirmed -> return UpdateCompletion.Confirmed
            is AuthorizedEffect.Executed -> result.value
        }
        if (committed == RetryCheckpointCommitResult.Committed) {
            signal(session.botId)
            return UpdateCompletion.Persisted
        }
        return if (runtime.isCurrent(session)) UpdateCompletion.Retry else UpdateCompletion.Confirmed
    }

    /**
     * 唤醒指定 Bot 当前会话的 outbox worker。
     *
     * @param botId 存在待发送回复的 Bot 标识。
     */
    fun signal(botId: String) {
        runtime.signalOutboxForBot(botId)
    }

    private fun PendingTelegramReply.afterPermanentTelegramRejection(): PendingTelegramReply {
        check(deliveryStage != TelegramReplyDeliveryStage.FALLBACK) {
            "only original replies can record permanent rejections."
        }
        val rejectionCount = permanentRejectionCount + 1
        return if (rejectionCount < 2) {
            copy(permanentRejectionCount = rejectionCount)
        } else {
            copy(
                replyParameters = null,
                deliveryStage = TelegramReplyDeliveryStage.FALLBACK,
                plainFallbackStart = 0,
                deliveryAttempts = 0,
                permanentRejectionCount = 0,
            )
        }
    }

    private fun PendingTelegramReply.shouldRetryFirstChunkWithoutReplyParameters(): Boolean =
        isFirstOriginalPart() && replyParameters != null

    private fun PendingTelegramReply.withoutFirstChunkReplyParameters(): PendingTelegramReply {
        check(shouldRetryFirstChunkWithoutReplyParameters()) {
            "only an original first chunk with reply parameters can retry without them."
        }
        return copy(
            replyParameters = null,
            deliveryAttempts = 0,
            permanentRejectionCount = 0,
        )
    }

    private fun PendingTelegramReply.afterRetryableTelegramFailure(): PendingTelegramReply {
        check(deliveryStage != TelegramReplyDeliveryStage.FALLBACK) {
            "only original replies can reset permanent rejections."
        }
        return if (permanentRejectionCount == 0) this else copy(permanentRejectionCount = 0)
    }

    private fun PendingTelegramReply.deliveryText(): String = when (deliveryStage) {
        TelegramReplyDeliveryStage.ORIGINAL, TelegramReplyDeliveryStage.PLAIN_FALLBACK -> originalDeliveryText()
        TelegramReplyDeliveryStage.FALLBACK -> TELEGRAM_REPLY_FALLBACK_MESSAGE
    }

    private fun PendingTelegramReply.deliveryReplyParameters(): ReplyParameters? =
        replyParameters.takeIf {
            isFirstOriginalPart()
        }

    private fun PendingProactiveTelegramMessage.afterPermanentTelegramRejection(): PendingProactiveTelegramMessage {
        check(deliveryStage != TelegramReplyDeliveryStage.FALLBACK) {
            "only original proactive messages can record permanent rejections."
        }
        val rejectionCount = permanentRejectionCount + 1
        return if (rejectionCount < 2) {
            copy(permanentRejectionCount = rejectionCount)
        } else {
            copy(
                deliveryStage = TelegramReplyDeliveryStage.FALLBACK,
                plainFallbackStart = 0,
                deliveryAttempts = 0,
                permanentRejectionCount = 0,
            )
        }
    }

    private fun PendingProactiveTelegramMessage.afterRetryableTelegramFailure(): PendingProactiveTelegramMessage {
        check(deliveryStage != TelegramReplyDeliveryStage.FALLBACK) {
            "only original proactive messages can reset permanent rejections."
        }
        return if (permanentRejectionCount == 0) this else copy(permanentRejectionCount = 0)
    }

    private fun PendingProactiveTelegramMessage.deliveryText(): String = when (deliveryStage) {
        TelegramReplyDeliveryStage.ORIGINAL, TelegramReplyDeliveryStage.PLAIN_FALLBACK -> originalDeliveryText()
        TelegramReplyDeliveryStage.FALLBACK -> TELEGRAM_PROACTIVE_FALLBACK_MESSAGE
    }

    private sealed interface OutboxDelivery {
        data object DELIVERED : OutboxDelivery
        data object EMPTY : OutboxDelivery
        data object RETRY : OutboxDelivery
        data class DEFERRED(val nextDeliveryAtEpochMillis: Long) : OutboxDelivery
    }
}

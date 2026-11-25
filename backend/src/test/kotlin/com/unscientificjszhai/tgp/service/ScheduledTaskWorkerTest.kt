package com.unscientificjszhai.tgp.service

import com.unscientificjszhai.tgp.models.AISettings
import com.unscientificjszhai.tgp.models.AppSettings
import com.unscientificjszhai.tgp.models.GetUpdatesResponse
import com.unscientificjszhai.tgp.models.InputRichMessage
import com.unscientificjszhai.tgp.models.LoopMode
import com.unscientificjszhai.tgp.repository.UpdatesRepository
import com.unscientificjszhai.tgp.repository.telegramTokenOutboxFingerprint
import com.unscientificjszhai.tgp.service.ai.ScheduledTaskService
import com.unscientificjszhai.tgp.service.ai.ScheduledTaskWorker
import com.unscientificjszhai.tgp.service.ai.agent.AgentService
import com.unscientificjszhai.tgp.service.ai.agent.ModelSwitchBarrier
import com.unscientificjszhai.tgp.utils.AtomicJsonFileOperations
import com.unscientificjszhai.tgp.utils.DefaultAtomicJsonFileOperations
import com.unscientificjszhai.tgp.utils.TelegramRichTextChunks
import io.ktor.http.*
import io.mockk.*
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** 定时任务 worker 的耐久预消费、无状态回合执行与持久化 Outbox 边界测试。 */
class ScheduledTaskWorkerTest {
    private val fixedInstant = Instant.parse("2026-01-01T00:00:00Z")
    private val clock = Clock.fixed(fixedInstant, ZoneId.of("UTC"))
    private val tempDirectory = createTempDirectory("scheduled-task-worker-test").toFile()
    private val scheduleFile = File(tempDirectory, "schedule.json")
    private val updatesFile = File(tempDirectory, "updates.json")
    private lateinit var parentJob: Job
    private lateinit var parentScope: CoroutineScope
    private lateinit var modelSwitchBarrier: ModelSwitchBarrier
    private lateinit var settingsChangeCoordinator: SettingsChangeCoordinator
    private lateinit var updatesRepository: UpdatesRepository
    private lateinit var scheduledTaskService: ScheduledTaskService
    private lateinit var telegramService: TelegramService
    private lateinit var agentService: AgentService
    private lateinit var signaledBots: CopyOnWriteArrayList<String>
    private lateinit var outboxSignaler: (String) -> Unit
    private lateinit var worker: ScheduledTaskWorker

    @BeforeTest
    fun setup() {
        parentJob = SupervisorJob()
        parentScope = CoroutineScope(parentJob)
        modelSwitchBarrier = ModelSwitchBarrier()
        settingsChangeCoordinator = SettingsChangeCoordinator.forTesting(
            File(tempDirectory, "settings.json"),
            modelSwitchBarrier,
        )
        settingsChangeCoordinator.replaceSettingsForTest(enabledSettings())
        updatesRepository = UpdatesRepository(updatesFile)
        scheduledTaskService = ScheduledTaskService(scheduleFile, zoneId = clock.zone)
        telegramService = mockk()
        agentService = mockk()
        signaledBots = CopyOnWriteArrayList()
        outboxSignaler = { signaledBots += it }
        allowReadyServiceScope(agentService)
        worker = newWorker(scheduledTaskService)
    }

    @AfterTest
    fun teardown() {
        runBlocking {
            closeWorkerAndWait()
            parentJob.cancelAndJoin()
            tempDirectory.deleteRecursively()
        }
    }

    @Test
    fun `durable precommit happens before stateless agent turn and enqueues proactive outbox once`() = runBlocking {
        scheduledTaskService.createTask(
            "run once",
            fixedInstant.minusSeconds(1).toEpochMilli(),
            LoopMode.ONCE,
            CHAT_ID,
        )
        coEvery { agentService.executeStatelessTurn(any()) } coAnswers {
            assertTrue(scheduledTaskService.listTasks().isEmpty(), "Agent must run only after durable precommit")
            "**finished**"
        }

        worker.scanAndExecute()
        worker.scanAndExecute()

        assertTrue(scheduledTaskService.listTasks().isEmpty())
        coVerify(exactly = 1) { agentService.executeStatelessTurn(match { it.contains("run once") }) }
        coVerify(exactly = 0) { agentService.sendMessage(any<String>()) }
        assertEquals(listOf("100"), signaledBots.toList())
        val queued = updatesRepository.getPendingProactiveMessages("100").single()
        assertEquals(CHAT_ID, queued.chatId)
        assertEquals(telegramTokenOutboxFingerprint(BOT_TOKEN), queued.tokenFingerprint)
        assertEquals("⏰ 定时任务执行结果：\n\n**finished**", queued.text)
        assertTrue(queued.deliveryPlan != null)
    }

    @Test
    fun `revoked chat task is durably removed without agent or outbox side effects`() = runBlocking {
        scheduledTaskService.createTask(
            "old chat",
            fixedInstant.minusSeconds(1).toEpochMilli(),
            LoopMode.ONCE,
            "old-chat",
        )

        worker.scanAndExecute()

        assertTrue(scheduledTaskService.listTasks().isEmpty())
        coVerify(exactly = 0) { agentService.executeStatelessTurn(any()) }
        coVerify(exactly = 0) { agentService.sendMessage(any<String>()) }
        assertTrue(updatesRepository.getPendingProactiveMessages("100").isEmpty())
        assertTrue(signaledBots.isEmpty())
    }

    @Test
    fun `unknown precommit durability withholds side effects until a durable retry`() = runBlocking {
        val fileOperations = ToggleDirectorySyncFileOperations()
        scheduledTaskService = ScheduledTaskService(scheduleFile, fileOperations, clock.zone)
        scheduledTaskService.createTask(
            "retry durable commit",
            fixedInstant.minusSeconds(1).toEpochMilli(),
            LoopMode.ONCE,
            CHAT_ID,
        )
        closeWorkerAndWait()
        worker = newWorker(scheduledTaskService)
        coEvery { agentService.executeStatelessTurn(any()) } returns "finished"

        fileOperations.failDirectorySync = true
        worker.scanAndExecute()

        assertEquals(1, scheduledTaskService.listTasks().size)
        coVerify(exactly = 0) { agentService.executeStatelessTurn(any()) }
        assertTrue(updatesRepository.getPendingProactiveMessages("100").isEmpty())

        fileOperations.failDirectorySync = false
        worker.scanAndExecute()

        assertTrue(scheduledTaskService.listTasks().isEmpty())
        coVerify(exactly = 1) { agentService.executeStatelessTurn(any()) }
        assertEquals(1, updatesRepository.getPendingProactiveMessages("100").size)
    }

    @Test
    fun `stopped worker does not admit a due task`() = runBlocking {
        scheduledTaskService.createTask(
            "keep after stop",
            fixedInstant.minusSeconds(1).toEpochMilli(),
            LoopMode.ONCE,
            CHAT_ID,
        )
        worker.requestStop()

        worker.scanAndExecute()

        assertEquals(1, scheduledTaskService.listTasks().size)
        coVerify(exactly = 0) { agentService.executeStatelessTurn(any()) }
    }

    @Test
    fun `scheduled rich rejection falls back for only current part via outbox without replaying task`() = runBlocking {
        val poller = newPoller()
        outboxSignaler = poller::signalOutboxForBot
        scheduledTaskService.createTask("rich", fixedInstant.minusSeconds(1).toEpochMilli(), LoopMode.ONCE, CHAT_ID)
        val reply = "第一段\n\n" + "x".repeat(40000) + "\n\n**后记**"
        val source = "⏰ 定时任务执行结果：\n\n$reply"
        val parts = TelegramRichTextChunks.plan(source)
        assertTrue(parts.size > 1)
        val rejectedPart = parts[1]

        coEvery { telegramService.getUpdatesForToken(any(), any(), any()) } returns GetUpdatesResponse(ok = true)
        coEvery { agentService.executeStatelessTurn(any()) } returns reply
        coEvery { telegramService.sendRichMessageForToken(BOT_TOKEN, CHAT_ID, any(), null) } coAnswers {
            val markdown = thirdArg<InputRichMessage>().markdown
            if (markdown == rejectedPart.text) TelegramApiResponse(
                HttpStatusCode.BadRequest,
                """{"ok":false,"error_code":400}""",
            ) else successfulTelegramResponse()
        }
        coEvery {
            telegramService.sendMessageForToken(BOT_TOKEN, CHAT_ID, any(), null)
        } returns successfulTelegramResponse()

        poller.start()
        try {
            worker.scanAndExecute()
            worker.scanAndExecute()
            awaitProactiveOutboxDrained()

            coVerifyOrder {
                telegramService.sendRichMessageForToken(BOT_TOKEN, CHAT_ID, match { it.markdown == parts[0].text }, null)
                telegramService.sendRichMessageForToken(
                    BOT_TOKEN,
                    CHAT_ID,
                    match { it.markdown == rejectedPart.text },
                    null,
                )
                telegramService.sendMessageForToken(BOT_TOKEN, CHAT_ID, any(), null)
                telegramService.sendRichMessageForToken(
                    BOT_TOKEN,
                    CHAT_ID,
                    match { it.markdown == parts.last().text },
                    null,
                )
            }
            coVerify(exactly = 1) { agentService.executeStatelessTurn(any()) }
            assertTrue(scheduledTaskService.listTasks().isEmpty())
        } finally {
            poller.closeAndJoin()
        }
    }

    @Test
    fun `scheduled rate limit error recovers via persistent outbox without replaying task`() = runBlocking {
        val poller = newPoller()
        outboxSignaler = poller::signalOutboxForBot
        settingsChangeCoordinator.replaceSettingsForTest(enabledSettings())
        scheduledTaskService.createTask(
            "recover-429",
            fixedInstant.minusSeconds(1).toEpochMilli(),
            LoopMode.ONCE,
            CHAT_ID,
        )
        clearMocks(agentService, telegramService)
        allowReadyServiceScope(agentService)
        coEvery { telegramService.getUpdatesForToken(any(), any(), any()) } returns GetUpdatesResponse(ok = true)
        coEvery { agentService.executeStatelessTurn(any()) } returns "**429恢复结果**"
        val sendCalls = AtomicInteger(0)
        coEvery {
            telegramService.sendRichMessageForToken(BOT_TOKEN, CHAT_ID, any(), null)
        } coAnswers {
            if (sendCalls.getAndIncrement() == 0) {
                TelegramApiResponse(
                    HttpStatusCode.TooManyRequests,
                    """{"ok":false,"error_code":429,"parameters":{"retry_after":1}}""",
                )
            } else {
                successfulTelegramResponse()
            }
        }

        poller.start()
        try {
            worker.scanAndExecute()
            worker.scanAndExecute()
            awaitProactiveOutboxDrained()

            assertEquals(2, sendCalls.get())
            coVerify(exactly = 1) { agentService.executeStatelessTurn(any()) }
            coVerify(exactly = 0) { telegramService.sendMessageForToken(any(), any(), any(), any()) }
        } finally {
            poller.closeAndJoin()
        }
    }

    @Test
    fun `scheduled token rotation stops remaining delivery and drops mid-turn rotated output without replay`() = runBlocking {
        val poller = newPoller()
        outboxSignaler = poller::signalOutboxForBot
        settingsChangeCoordinator.replaceSettingsForTest(enabledSettings())
        scheduledTaskService.createTask(
            "stop-rotation",
            fixedInstant.minusSeconds(1).toEpochMilli(),
            LoopMode.ONCE,
            CHAT_ID,
        )
        clearMocks(agentService, telegramService)
        allowReadyServiceScope(agentService)
        coEvery { telegramService.getUpdatesForToken(any(), any(), any()) } returns GetUpdatesResponse(ok = true)
        coEvery { agentService.executeStatelessTurn(any()) } returns "x".repeat(70000)
        val firstSent = CompletableDeferred<Unit>()
        coEvery { telegramService.sendRichMessageForToken(BOT_TOKEN, CHAT_ID, any(), null) } coAnswers {
            rotateTelegramToken("100:rotated")
            firstSent.complete(Unit)
            successfulTelegramResponse()
        }

        poller.start()
        try {
            worker.scanAndExecute()
            withTimeout(5.seconds) { firstSent.await() }
            awaitProactiveOutboxDrained()
            worker.scanAndExecute()

            coVerify(exactly = 1) { agentService.executeStatelessTurn(any()) }
            coVerify(exactly = 1) { telegramService.sendRichMessageForToken(BOT_TOKEN, CHAT_ID, any(), null) }
            coVerify(exactly = 0) { telegramService.sendRichMessageForToken("100:rotated", any(), any(), any()) }
            coVerify(exactly = 0) { telegramService.sendMessageForToken(any(), any(), any(), any()) }
        } finally {
            poller.closeAndJoin()
        }

        // 若在 executeStatelessTurn 执行期间 Token 已轮换，直接不写入 Outbox
        settingsChangeCoordinator.replaceSettingsForTest(enabledSettings().copy(telegramToken = "100:before-turn"))
        scheduledTaskService.createTask(
            "rotate-during-turn",
            fixedInstant.minusSeconds(1).toEpochMilli(),
            LoopMode.ONCE,
            CHAT_ID,
        )
        signaledBots.clear()
        outboxSignaler = { signaledBots += it }
        coEvery { agentService.executeStatelessTurn(any()) } coAnswers {
            rotateTelegramToken("100:after-turn")
            "stale-turn-output"
        }

        worker.scanAndExecute()

        assertTrue(updatesRepository.getPendingProactiveMessages("100").isEmpty())
        assertTrue(signaledBots.isEmpty())
    }

    @Test
    fun `stopping worker rejects task creation while preserving existing tasks`() {
        val existingId = scheduledTaskService.createTask(
            "existing",
            fixedInstant.plusSeconds(60).toEpochMilli(),
            LoopMode.ONCE,
            CHAT_ID,
        )

        worker.requestStop()

        assertFailsWith<IllegalStateException> {
            scheduledTaskService.createTask(
                "late",
                fixedInstant.plusSeconds(120).toEpochMilli(),
                LoopMode.ONCE,
                CHAT_ID,
            )
        }
        assertEquals(listOf(existingId), scheduledTaskService.listTasks().map { it.id })
    }

    @Test
    fun `shutdown atomically closes creation and scan admission under contention`() = runBlocking {
        closeWorkerAndWait()
        val contentionFile = File(tempDirectory, "contention-schedule.json")
        scheduledTaskService = spyk(ScheduledTaskService(contentionFile, zoneId = clock.zone))
        val existingId = scheduledTaskService.createTask(
            "existing due task",
            fixedInstant.minusSeconds(1).toEpochMilli(),
            LoopMode.ONCE,
            CHAT_ID,
        )

        val creationGateClosed = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val scanReachedAdmission = CountDownLatch(1)
        val releaseScanToAdmission = CountDownLatch(1)
        every { scheduledTaskService.stopAcceptingNewTasks() } answers {
            callOriginal()
            creationGateClosed.countDown()
            check(releaseStop.await(5, TimeUnit.SECONDS)) {
                "Timed out waiting to release the shutdown admission boundary."
            }
        }
        every { scheduledTaskService.dueTaskSnapshots(any()) } answers {
            callOriginal().also {
                scanReachedAdmission.countDown()
                check(releaseScanToAdmission.await(5, TimeUnit.SECONDS)) {
                    "Timed out waiting to release the scan at its lifecycle admission boundary."
                }
            }
        }
        worker = newWorker(scheduledTaskService)

        val stopFailure = AtomicReference<Throwable?>()
        val stopper = thread(start = false, name = "scheduled-task-stopper") {
            runCatching { worker.requestStop() }.exceptionOrNull()?.let(stopFailure::set)
        }

        val scanFinished = CountDownLatch(1)
        val scanFailure = AtomicReference<Throwable?>()
        val scanner = thread(start = false, name = "scheduled-task-scanner") {
            runCatching { runBlocking { worker.scanAndExecute() } }
                .exceptionOrNull()
                ?.let(scanFailure::set)
            scanFinished.countDown()
        }

        val createFailure = AtomicReference<Throwable?>()
        val creator = thread(start = false, name = "scheduled-task-late-creator") {
            runCatching {
                scheduledTaskService.createTask(
                    "late task",
                    fixedInstant.plusSeconds(60).toEpochMilli(),
                    LoopMode.ONCE,
                    CHAT_ID,
                )
            }.exceptionOrNull()?.let(createFailure::set)
        }

        try {
            stopper.start()
            assertTrue(creationGateClosed.await(5, TimeUnit.SECONDS))
            scanner.start()
            assertTrue(scanReachedAdmission.await(5, TimeUnit.SECONDS))
            creator.start()
            creator.join(5_000)
            assertFalse(creator.isAlive)
            assertTrue(createFailure.get() is IllegalStateException)
            releaseScanToAdmission.countDown()
            val lifecycleLock = workerLifecycleLock()
            withTimeout(5.seconds) {
                while (!lifecycleLock.hasQueuedThread(scanner)) {
                    delay(5.milliseconds)
                }
            }
            assertEquals(1L, scanFinished.count)
        } finally {
            releaseScanToAdmission.countDown()
            releaseStop.countDown()
            stopper.join(5_000)
            scanner.join(5_000)
            creator.join(5_000)
        }

        assertFalse(creator.isAlive)
        assertFalse(stopper.isAlive)
        assertFalse(scanner.isAlive)
        stopFailure.get()?.let { throw it }
        scanFailure.get()?.let { throw it }
        assertEquals(listOf(existingId), scheduledTaskService.listTasks().map { it.id })
        coVerify(exactly = 0) { agentService.executeStatelessTurn(any()) }
    }

    private fun newWorker(
        taskService: ScheduledTaskService,
        signalOutbox: (String) -> Unit = { outboxSignaler(it) },
    ): ScheduledTaskWorker = ScheduledTaskWorker(
        parentScope = parentScope,
        scheduledTaskService = taskService,
        updatesRepository = updatesRepository,
        agentService = agentService,
        settingsChangeCoordinator = settingsChangeCoordinator,
        signalOutbox = signalOutbox,
        clock = clock,
    )

    private fun newPoller(): MessagePoller = MessagePoller(
        parentScope = parentScope,
        telegramService = telegramService,
        agentService = agentService,
        settingsChangeCoordinator = settingsChangeCoordinator,
        updatesRepository = updatesRepository,
        modelSwitchBarrier = modelSwitchBarrier,
    )

    private suspend fun awaitProactiveOutboxDrained() {
        withTimeout(8.seconds) {
            while (updatesRepository.getPendingProactiveMessages("100").isNotEmpty()) {
                yield()
                delay(10.milliseconds)
            }
        }
    }

    private fun rotateTelegramToken(newToken: String) {
        settingsChangeCoordinator.updateSettings { enabledSettings().copy(telegramToken = newToken) }
        modelSwitchBarrier.completeSettingsThrough(settingsChangeCoordinator.settingsUpdateFlow.value.switchGeneration)
    }

    private suspend fun closeWorkerAndWait() {
        worker.requestStop()
        worker.awaitStopped()
    }

    private fun workerLifecycleLock(): ReentrantLock =
        ScheduledTaskWorker::class.java.getDeclaredField("lifecycleLock").apply { isAccessible = true }
            .get(worker) as ReentrantLock

    private fun allowReadyServiceScope(agent: AgentService) {
        every { agent.resetSession() } returns CompletableDeferred(Unit)
        coEvery { agent.withReadyService<Any?>(any()) } coAnswers {
            firstArg<suspend (AgentService) -> Any?>().invoke(agent)
        }
    }

    private fun successfulTelegramResponse(): TelegramApiResponse =
        TelegramApiResponse(HttpStatusCode.OK, """{"ok":true}""")

    private class ToggleDirectorySyncFileOperations(
        var failDirectorySync: Boolean = false,
    ) : AtomicJsonFileOperations by DefaultAtomicJsonFileOperations {
        override fun forceDirectory(path: Path) {
            if (failDirectorySync) {
                throw IOException("injected directory sync failure")
            }
            DefaultAtomicJsonFileOperations.forceDirectory(path)
        }
    }

    private companion object {
        const val BOT_TOKEN = "100:token-a"
        const val CHAT_ID = "12345"

        fun enabledSettings(): AppSettings = AppSettings(
            telegramToken = BOT_TOKEN,
            ai = AISettings(geminiApiKey = "test-key", agentEnabled = true, agentChatId = CHAT_ID),
        )
    }
}

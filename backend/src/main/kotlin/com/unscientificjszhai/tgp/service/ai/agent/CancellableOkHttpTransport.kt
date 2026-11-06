package com.unscientificjszhai.tgp.service.ai.agent

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okio.AsyncTimeout
import okio.Buffer
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 将 OkHttp 请求与协程取消精确关联的私有传输层。
 *
 * 每次执行都会登记唯一的 [Call]。调用协程取消、服务关闭和客户端回调之间通过 [activeCalls] 的
 * 原子移除协调：任一路径都可以安全地调用 [Call.cancel]，但响应体只会由回调路径读取并关闭。
 */
internal class CancellableOkHttpTransport(
    private val client: OkHttpClient,
) {
    private val lifecycleLock = Any()
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()

    @Volatile
    private var closed = false

    /**
     * 执行一个原生可取消的 HTTP 请求。
     *
     * @param request 要执行的完整 OkHttp 请求。
     * @param inspectAudioRejection 仅首次携带本条语音的聊天请求开启；400/422 仅读取短前缀用于分类。
     * @return 响应状态、响应头和成功响应的受限正文；非成功响应不返回正文。
     * @throws IllegalStateException 当传输层已经关闭时抛出。
     * @throws IOException 当请求被取消、连接失败或读取响应失败时抛出。
     */
    suspend fun execute(request: Request, inspectAudioRejection: Boolean = false): HttpResult = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        val accepted = synchronized(lifecycleLock) { !closed && activeCalls.add(call) }
        if (!accepted) {
            call.cancel()
            continuation.resumeWithException(IllegalStateException("AI HTTP transport is closed."))
            return@suspendCancellableCoroutine
        }

        continuation.invokeOnCancellation {
            if (activeCalls.remove(call)) {
                call.cancel()
            }
        }

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                activeCalls.remove(call)
                if (continuation.isActive) {
                    continuation.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        val result = HttpResult(
                            statusCode = it.code,
                            headers = it.headers.toMultimap(),
                            body = if (it.isSuccessful) {
                                it.body.readUtf8AtMost(MAX_RAW_RESPONSE_BYTES)
                            } else {
                                ""
                            },
                            audioRejection = if (inspectAudioRejection && (it.code == 400 || it.code == 422)) {
                                it.body.readAudioRejection(call)
                            } else null,
                        )
                        if (continuation.isActive) {
                            continuation.resume(result)
                        }
                    }
                } catch (e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                } finally {
                    activeCalls.remove(call)
                }
            }
        })
    }

    /**
     * 拒绝后续请求并取消所有已经登记的原生调用。
     *
     * 该方法不会等待任一调用的回调或会话锁，从而保证服务关闭能够先中断网络 I/O。
     */
    fun close() {
        val calls = synchronized(lifecycleLock) {
            if (closed) {
                return
            }
            closed = true
            activeCalls.toList().also { activeCalls.clear() }
        }
        calls.forEach(Call::cancel)
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }
}

internal const val MAX_RAW_RESPONSE_BYTES = 1024 * 1024

/** 已收到拒绝状态；诊断预算用完时按已读前缀分类。真实的 I/O 异常与协程取消仍向上传播。 */
private fun ResponseBody.readAudioRejection(call: Call): OpenAIAudioRejection {
    val limit = 4096L
    val deadline = object : AsyncTimeout() {
        override fun timedOut() = call.cancel()
    }
    deadline.timeout(250, TimeUnit.MILLISECONDS)
    val buffer = Buffer()
    deadline.enter()
    var readFailure: IOException? = null
    val diagnosticTimeout: Boolean
    try {
        val source = source()
        while (buffer.size < limit && source.read(buffer, limit - buffer.size) != -1L) {
            // 网络端可能分块或缓慢发送；整个读取共享同一个截止时间。
        }
    } catch (failure: IOException) {
        readFailure = failure
    } finally {
        diagnosticTimeout = deadline.exit()
    }
    if (readFailure != null && !diagnosticTimeout) throw readFailure
    // 不让 close() 为复用连接而继续排空超出诊断上限的响应体。
    if (buffer.size == limit && contentLength() != limit) call.cancel()
    return classifyOpenAIAudioRejection(buffer.readUtf8())
}

/** 上游原生 AI 响应在解压后的实际读取字节超过上限。 */
internal class UpstreamResponseTooLargeException : IOException("上游响应超过 1 MiB 限制。")

private fun ResponseBody.readUtf8AtMost(limit: Int): String {
    if (contentLength() > limit) throw UpstreamResponseTooLargeException()
    val source = source()
    val buffer = Buffer()
    var total = 0L
    while (true) {
        val read = source.read(buffer, 8192)
        if (read == -1L) break
        total += read
        if (total > limit) throw UpstreamResponseTooLargeException()
    }
    return buffer.readUtf8()
}

/** 已由 [CancellableOkHttpTransport] 读取并关闭响应体的 HTTP 响应快照。 */
internal data class HttpResult(
    val statusCode: Int,
    val headers: Map<String, List<String>>,
    val body: String,
    val audioRejection: OpenAIAudioRejection? = null,
)

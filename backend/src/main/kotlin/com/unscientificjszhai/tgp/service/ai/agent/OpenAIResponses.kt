package com.unscientificjszhai.tgp.service.ai.agent

import com.openai.core.jsonMapper
import com.openai.models.chat.completions.ChatCompletion
import com.openai.models.chat.completions.ChatCompletionCreateParams
import com.openai.models.chat.completions.ChatCompletionMessage
import com.openai.models.chat.completions.ChatCompletionMessageParam
import com.unscientificjszhai.tgp.utils.JsonStructureLimits
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.IdentityHashMap

private val GPT_54_MODEL = Regex("gpt-5\\.4(?:-[a-z0-9]+)*")
private val GPT_56_MODEL = Regex("gpt-5\\.6(?:-[a-z0-9]+)*")

/**
 * 判断官方地址的带函数工具回合是否应使用 Responses。
 * GPT-5.4 的默认推理强度为 `none`，GPT-5.6 留空时使用会启用推理的模型默认值。
 */
internal fun requiresOpenAIResponses(baseUrl: String?, model: String, effort: String): Boolean {
    val requestedEffort = effort.trim()
    if (requestedEffort == "none") return false
    if (!GPT_56_MODEL.matches(model) && (!GPT_54_MODEL.matches(model) || requestedEffort.isEmpty())) return false
    val url = baseUrl?.toHttpUrlOrNull() ?: return false
    return url.isHttps && url.host == "api.openai.com" && url.port == 443 && url.encodedPath.trimEnd('/') == "/v1"
}

/**
 * 复用本地对话历史，在同一回合内把 Responses 原始输出和工具结果传回模型。
 * 原始输出含加密推理和调用标识，只留在当前回合，历史裁剪后也不会重新加入已移除的消息。
 */
internal class OpenAIResponsesTurn {
    private val outputByMessage = IdentityHashMap<ChatCompletionMessageParam, JsonArray>()
    private var outputBytes = 0

    fun rememberOutput(message: ChatCompletionMessageParam, reply: OpenAIResponsesReply) {
        if (reply.bytes > MAX_AGENT_TURN_RESERVATION_BYTES - outputBytes) {
            throw AgentTurnFailedException("OpenAI Responses 工具续轮超过本地内容限制。")
        }
        outputBytes += reply.bytes
        outputByMessage[message] = reply.output
    }

    fun requestBody(params: ChatCompletionCreateParams): String {
        val chat = Json.parseToJsonElement(jsonMapper().writeValueAsString(params._body())).jsonObject
        val tools = chat.getValue("tools").jsonArray.map { tool ->
            buildJsonObject {
                tool.jsonObject.getValue("function").jsonObject.forEach { (key, value) -> put(key, value) }
                put("type", "function")
                put("strict", false)
            }
        }
        return buildJsonObject {
            put("model", chat.getValue("model"))
            put("input", toInput(params.messages(), chat.getValue("messages").jsonArray))
            put("tools", JsonArray(tools))
            chat["reasoning_effort"]?.let { put("reasoning", buildJsonObject { put("effort", it) }) }
            chat["service_tier"]?.let { put("service_tier", it) }
            put("store", false)
            put("include", JsonArray(listOf(JsonPrimitive("reasoning.encrypted_content"))))
        }.toString()
    }

    fun inputBytes(messages: List<ChatCompletionMessageParam>): Int {
        val serialized = Json.parseToJsonElement(jsonMapper().writeValueAsString(messages)).jsonArray
        return toInput(messages, serialized).toString().toByteArray(Charsets.UTF_8).size
    }

    private fun toInput(messages: List<ChatCompletionMessageParam>, serialized: JsonArray): JsonArray =
        JsonArray(messages.zip(serialized).flatMap { (original, encoded) ->
            outputByMessage[original] ?: toResponseInput(encoded.jsonObject)
        })
}

internal data class OpenAIResponsesReply(
    val message: ChatCompletionMessage,
    val finishReason: ChatCompletion.Choice.FinishReason,
    val output: JsonArray,
    val serviceTier: String?,
    val bytes: Int,
)

internal fun parseOpenAIResponsesReply(body: String): OpenAIResponsesReply {
    val response = JsonStructureLimits.parseToJsonElement(Json, body).jsonObject
    if (response.string("status") != "completed") {
        throw AgentTurnFailedException("OpenAI Responses 未完成本次代理回合。")
    }
    val output = response.getValue("output").jsonArray
    if (output.isEmpty()) throw AgentTurnFailedException("OpenAI Responses 未返回输出。")

    val text = mutableListOf<String>()
    var hasAssistantMessage = false
    val refusals = mutableListOf<String>()
    val calls = mutableListOf<JsonObject>()
    for (item in output.map(JsonElement::jsonObject)) {
        when (item.string("type")) {
            "reasoning" -> Unit
            "message" -> {
                if (item.string("role") != "assistant" || item.string("status") != "completed") {
                    throw AgentTurnFailedException("OpenAI Responses 返回了未完成的 assistant 消息。")
                }
                if (item.string("phase") == "commentary") continue
                hasAssistantMessage = true
                for (part in item.getValue("content").jsonArray.map(JsonElement::jsonObject)) {
                    when (part.string("type")) {
                        "output_text" -> text.add(part.requiredString("text"))
                        "refusal" -> refusals.add(part.requiredString("refusal"))
                        else -> throw AgentTurnFailedException("OpenAI Responses 返回了未知消息内容。")
                    }
                }
            }
            "function_call" -> {
                val status = item.string("status")
                if (status != null && status != "completed") {
                    throw AgentTurnFailedException("OpenAI Responses 返回了未完成的工具调用。")
                }
                calls.add(toChatFunctionCall(item))
            }
            else -> throw AgentTurnFailedException("OpenAI Responses 返回了未知输出类型。")
        }
    }
    if (!hasAssistantMessage && calls.isEmpty()) {
        throw AgentTurnFailedException("OpenAI Responses 未返回 assistant 消息或工具调用。")
    }

    val assistant = buildJsonObject {
        put("role", "assistant")
        if (text.isNotEmpty()) put("content", text.joinToString(""))
        if (refusals.isNotEmpty()) put("refusal", refusals.joinToString(""))
        if (calls.isNotEmpty()) put("tool_calls", JsonArray(calls))
    }
    return OpenAIResponsesReply(
        jsonMapper().readValue(assistant.toString(), ChatCompletionMessage::class.java),
        if (calls.isEmpty()) ChatCompletion.Choice.FinishReason.STOP else ChatCompletion.Choice.FinishReason.TOOL_CALLS,
        JsonArray(output.map { JsonObject(it.jsonObject - "created_by") }),
        response.string("service_tier")?.takeIf { it in setOf("auto", "default", "flex", "priority", "scale") },
        body.toByteArray(Charsets.UTF_8).size,
    )
}

private fun toChatFunctionCall(item: JsonObject): JsonObject = buildJsonObject {
    put("type", "function")
    put("id", item.requiredString("call_id"))
    put("function", buildJsonObject {
        put("name", item.requiredString("name"))
        put("arguments", item.requiredString("arguments"))
    })
}

private fun toResponseInput(message: JsonObject): List<JsonObject> = when (val role = message.string("role")) {
    "system", "user" -> listOf(buildJsonObject {
        put("role", role)
        val content = message.getValue("content")
        put("content", if (content is JsonArray) JsonArray(content.map { toResponseUserPart(it.jsonObject) }) else content)
    })
    "assistant" -> buildList {
        val toolCalls = (message["tool_calls"] as? JsonArray).orEmpty()
        (message.string("content") ?: message.string("refusal"))?.let { content ->
            add(buildJsonObject {
                put("role", "assistant")
                put("content", content)
                put("phase", if (toolCalls.isEmpty()) "final_answer" else "commentary")
            })
        }
        for (tool in toolCalls) {
            val call = tool.jsonObject
            val function = call.getValue("function").jsonObject
            add(buildJsonObject {
                put("type", "function_call")
                put("call_id", call.requiredString("id"))
                put("name", function.requiredString("name"))
                put("arguments", function.requiredString("arguments"))
            })
        }
    }
    "tool" -> listOf(buildJsonObject {
        put("type", "function_call_output")
        put("call_id", message.requiredString("tool_call_id"))
        put("output", message.requiredString("content"))
    })
    else -> throw AgentTurnFailedException("无法将会话消息转换为 OpenAI Responses 输入。")
}

private fun toResponseUserPart(part: JsonObject): JsonObject = buildJsonObject {
    when (part.string("type")) {
        "text" -> {
            put("type", "input_text")
            put("text", part.requiredString("text"))
        }
        "image_url" -> {
            val image = part.getValue("image_url").jsonObject
            put("type", "input_image")
            put("image_url", image.requiredString("url"))
            put("detail", image.string("detail") ?: "auto")
        }
        else -> throw AgentTurnFailedException("无法将用户内容转换为 OpenAI Responses 输入。")
    }
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.requiredString(key: String): String =
    string(key) ?: throw AgentTurnFailedException("OpenAI Responses 请求或响应缺少必要字段。")

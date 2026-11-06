package com.unscientificjszhai.tgp.service.ai.agent

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.StreamReadConstraints
import com.unscientificjszhai.tgp.utils.JsonStructureLimits
import java.io.IOException

internal enum class OpenAIAudioRejection { AUDIO, UNSPECIFIED, OTHER_PARAMETER }

private val audioTerm = Regex("""(?<![a-z0-9])(input[_ -]audio|audio|ogg|opus|wav|mp3|m4a|modalit(?:y|ies)|unsupported_media_type)(?![a-z0-9])""")
private val otherChatTerm = Regex("""\b(service[_ -]tier|priority tier|tools?|tool_choice|tool_calls|functions?|function_call|reasoning[_ -]effort|temperature|top_p|max_tokens|max_completion_tokens|response_format|model_not_found|context_length_exceeded|invalid_api_key|insufficient_quota|rate_limit_exceeded)\b""")
private val accessFailure = Regex("""\b(unauthori[sz]ed|invalid[ _-]api[ _-]key|incorrect api key|permission[ _-]denied|rate[ _-]limit(?:ed| exceeded)?|quota exceeded|model not found)\b""")
private val rejectedAudio = Regex("""(?:not support|unsupported|rejects?|cannot accept)\s+(?:the\s+)?(?:input[_ -]audio|audio)\b|\b(?:input[_ -]audio|audio input) (?:is )?not supported""")
private val rejectionCue = Regex("""not |unsupported|invalid|unrecognized|unknown|unexpected|forbidden|denied|required|must |only |not_found|exceeded|insufficient|不支持|无效|不允许""")
private val namedParameter = Regex(
    """(?:unknown|unsupported|unrecognized|unexpected|invalid) (?:request |keyword )?(?:parameter|field|argument)(?: supplied)?(?:\s*[:=]\s*[`'"]?|\s+[`'"])([\w.\[\]-]+)""",
)
private val messagePath = Regex("""messages(?:\[\d+]|\.\d+)?(?:\.content(?:\[\d+]|\.\d+)?(?:\.(?:type|format))?)?""")

private val diagnosticJson = JsonFactory.builder().streamReadConstraints(
    StreamReadConstraints.builder().maxNestingDepth(JsonStructureLimits.MAX_DEPTH).build(),
).build()
// OpenAI 的 error 对象，或 Pydantic/FastAPI 的根数组、detail 数组中的校验项。
private val diagnosticPath = Regex("""(|/error|/(?:(?:error/)?detail/)?\d+)/(param|code|type|message|error|detail|msg|loc/\d+)""")

private class Diagnostic {
    var param = ""
    val location = mutableListOf<String>()
    val description = mutableListOf<String>()

    fun classify(): OpenAIAudioRejection {
        val path = location.dropWhile { it == "body" }
        // Pydantic 的 str、list[...] 是 content 联合类型的候选分支，不是独立请求参数。
        val contentUnionBranch = param.isBlank() && path.firstOrNull() == "messages" &&
                path.getOrNull(1)?.toIntOrNull()?.let { it >= 0 } == true &&
                path.getOrNull(2) == "content" &&
                path.getOrNull(3)?.let { it == "str" || it.startsWith("list[") } == true
        return classifyDiagnostic(
            param.ifBlank { path.joinToString(".") },
            description.joinToString(" "),
            contentUnionBranch,
        )
    }
}

/** 仅读取完整诊断 token：即使 4 KiB 处截断，也可保留开头已读到的 param；绝不扫描回显的请求。 */
internal fun classifyOpenAIAudioRejection(body: String): OpenAIAudioRejection {
    val source = body.trimStart()
    if (!source.startsWith('{') && !source.startsWith('[')) return classifyDiagnostic("", source.lowercase())
    val diagnostics = mutableMapOf<String, Diagnostic>()
    try {
        diagnosticJson.createParser(source).use { parser ->
            while (parser.nextToken() != null) {
                if (parser.currentToken() != JsonToken.VALUE_STRING && parser.currentToken() != JsonToken.VALUE_NUMBER_INT) continue
                val path = diagnosticPath.matchEntire(parser.parsingContext.pathAsPointer().toString()) ?: continue
                val value = parser.text.lowercase()
                val item = diagnostics.getOrPut(path.groupValues[1], ::Diagnostic)
                val field = path.groupValues[2]
                when {
                    field == "param" -> item.param = value
                    field.startsWith("loc/") -> item.location.add(value)
                    else -> item.description.add(value)
                }
            }
        }
    } catch (_: IOException) {
        // 截断或无效 JSON：仅已完成的诊断字段参与分类，不保留异常或原文。
    }
    val categories = diagnostics.values.map(Diagnostic::classify)
    return when {
        OpenAIAudioRejection.OTHER_PARAMETER in categories -> OpenAIAudioRejection.OTHER_PARAMETER
        OpenAIAudioRejection.AUDIO in categories -> OpenAIAudioRejection.AUDIO
        else -> OpenAIAudioRejection.UNSPECIFIED
    }
}

private fun classifyDiagnostic(
    param: String,
    description: String,
    contentUnionBranch: Boolean = false,
): OpenAIAudioRejection {
    val field = param.ifBlank { namedParameter.find(description)?.groupValues?.get(1).orEmpty() }
    val genericField = contentUnionBranch || field.isBlank() || field == "body" || field == "content" ||
            field == "model" || messagePath.matches(field)
    return when {
        accessFailure.containsMatchIn(description) -> OpenAIAudioRejection.OTHER_PARAMETER
        // 工具参数名本身也可能包含 audio；明确拒绝工具结构时，转写无法解决。
        otherChatTerm.containsMatchIn(field) -> OpenAIAudioRejection.OTHER_PARAMETER
        field == "format" || audioTerm.containsMatchIn(field) -> OpenAIAudioRejection.AUDIO
        !genericField -> OpenAIAudioRejection.OTHER_PARAMETER
        rejectedAudio.containsMatchIn(description) -> OpenAIAudioRejection.AUDIO
        otherChatTerm.containsMatchIn(description) && rejectionCue.containsMatchIn(description) ->
            OpenAIAudioRejection.OTHER_PARAMETER
        audioTerm.containsMatchIn(description) -> OpenAIAudioRejection.AUDIO
        field == "model" -> OpenAIAudioRejection.OTHER_PARAMETER
        else -> OpenAIAudioRejection.UNSPECIFIED
    }
}

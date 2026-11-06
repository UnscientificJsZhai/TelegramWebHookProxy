package com.unscientificjszhai.tgp.service.ai.agent

import com.openai.models.chat.completions.ChatCompletionContentPart
import com.openai.models.chat.completions.ChatCompletionContentPartInputAudio
import com.openai.models.chat.completions.ChatCompletionContentPartText
import com.openai.models.chat.completions.ChatCompletionMessageParam
import java.util.Base64
import kotlin.jvm.optionals.getOrNull

/** 聊天和转写共用原始字节；文件扩展名、聊天 format 和上传 MIME 必须描述同一种容器。 */
internal class OpenAIAudioFormat private constructor(val extension: String, val mimeType: String) {
    fun contentPart(bytes: ByteArray): ChatCompletionContentPart = ChatCompletionContentPart.ofInputAudio(
        ChatCompletionContentPartInputAudio.builder().inputAudio(
            ChatCompletionContentPartInputAudio.InputAudio.builder()
                .data(Base64.getEncoder().encodeToString(bytes))
                .format(ChatCompletionContentPartInputAudio.InputAudio.Format.of(extension))
                .build(),
        ).build(),
    )

    companion object {
        private val OGG = OpenAIAudioFormat("ogg", "audio/ogg")
        private val MP3 = OpenAIAudioFormat("mp3", "audio/mpeg")
        private val WAV = OpenAIAudioFormat("wav", "audio/wav")
        private val M4A = OpenAIAudioFormat("m4a", "audio/mp4")
        private val audioSubtype = Regex("""audio/([a-z0-9][a-z0-9.+-]{0,63})""")

        fun fromMime(normalized: String): OpenAIAudioFormat? = when (normalized) {
            "audio/ogg", "audio/x-ogg", "application/ogg", "audio/opus" -> OGG
            "audio/mpeg", "audio/mp3" -> MP3
            "audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave" -> WAV
            "audio/mp4", "audio/m4a", "audio/x-m4a" -> M4A
            // 兼容网关可以支持其他音频容器，避免仅向聊天模型发送配文。
            else -> audioSubtype.matchEntire(normalized)?.let { OpenAIAudioFormat(it.groupValues[1], normalized) }
        }
    }
}

internal fun openAITextPart(text: String): ChatCompletionContentPart =
    ChatCompletionContentPart.ofText(ChatCompletionContentPartText.builder().text(text).build())

/** 回退请求只发送历史文字和工具记录；保留媒体配文，无配文时保留一条占位消息。 */
internal fun ChatCompletionMessageParam.asTextHistory(): ChatCompletionMessageParam {
    if (!isUser()) return this
    val user = asUser()
    val parts = user.content().arrayOfContentParts().getOrNull() ?: return this
    if (parts.all { it.isText() }) return this
    val retained = parts.filter { it.isText() && it.asText().text().isNotBlank() }.ifEmpty {
        listOf(openAITextPart(if (parts.any { it.isInputAudio() }) "[历史语音]" else "[历史媒体]"))
    }
    return ChatCompletionMessageParam.ofUser(user.toBuilder().contentOfArrayOfContentParts(retained).build())
}

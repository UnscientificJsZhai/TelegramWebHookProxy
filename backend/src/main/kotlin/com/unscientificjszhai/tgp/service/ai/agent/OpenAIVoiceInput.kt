package com.unscientificjszhai.tgp.service.ai.agent

import com.openai.models.chat.completions.ChatCompletionContentPart
import com.openai.models.chat.completions.ChatCompletionContentPartText

/** 转写使用原始字节；上传文件扩展名和 MIME 必须描述同一种容器。 */
internal class OpenAIAudioFormat private constructor(val extension: String, val mimeType: String) {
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
            // 兼容网关的转写接口可以支持其他音频容器。
            else -> audioSubtype.matchEntire(normalized)?.let { OpenAIAudioFormat(it.groupValues[1], normalized) }
        }
    }
}

internal fun openAITextPart(text: String): ChatCompletionContentPart =
    ChatCompletionContentPart.ofText(ChatCompletionContentPartText.builder().text(text).build())

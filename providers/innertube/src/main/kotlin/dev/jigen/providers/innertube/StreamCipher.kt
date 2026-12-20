package dev.jigen.providers.innertube

import dev.jigen.providers.innertube.models.PlayerResponse
import java.util.Collections

data class WebPoTokens(
    val playerRequestPoToken: String,
    val streamingDataPoToken: String
)

/**
 * Platform-supplied YouTube stream cipher, n-parameter, and BotGuard PoToken provider
 * (implemented in the Android app module via ZemerCipher).
 */
interface StreamCipherProvider {
    suspend fun getSignatureTimestamp(): Int?
    suspend fun getWebPoTokens(videoId: String, visitorData: String): WebPoTokens?
    suspend fun deobfuscateStreamUrl(
        formatUrl: String?,
        signatureCipher: String?,
        videoId: String,
        streamingDataPoToken: String? = null
    ): String?
    suspend fun onStreamRejected(): Boolean = false
}

object StreamCipher {
    @Volatile
    var provider: StreamCipherProvider? = null

    private val streamingPoTokens: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 32
        }
    )

    suspend fun getSignatureTimestamp(): Result<Int?> = runCatching {
        provider?.getSignatureTimestamp()
    }

    suspend fun getWebPoTokens(videoId: String, visitorData: String): WebPoTokens? = runCatching {
        provider?.getWebPoTokens(videoId, visitorData)?.also { tokens ->
            streamingPoTokens[videoId] = tokens.streamingDataPoToken
        }
    }.getOrNull()

    fun getStreamingPoToken(videoId: String): String? = streamingPoTokens[videoId]

    suspend fun onStreamRejected(): Boolean = runCatching {
        provider?.onStreamRejected() ?: false
    }.getOrDefault(false)

    suspend fun getStreamUrl(
        format: PlayerResponse.StreamingData.Format,
        videoId: String,
        streamingDataPoToken: String? = streamingPoTokens[videoId]
    ): Result<String> = runCatching {
        val activeProvider = provider
            ?: error("StreamCipher.provider has not been initialized")
        activeProvider.deobfuscateStreamUrl(
            formatUrl = format.url,
            signatureCipher = format.signatureCipher,
            videoId = videoId,
            streamingDataPoToken = streamingDataPoToken
        ) ?: error("Could not resolve or deobfuscate stream URL for $videoId")
    }
}

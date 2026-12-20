package dev.jigen.providers.innertube.requests

import dev.jigen.providers.innertube.Innertube
import dev.jigen.providers.innertube.StreamCipher
import dev.jigen.providers.innertube.YouTube
import dev.jigen.providers.innertube.json
import dev.jigen.providers.innertube.models.Context
import dev.jigen.providers.innertube.models.PlayerResponse
import dev.jigen.providers.innertube.models.bodies.PlayerBody
import dev.jigen.providers.utils.runCatchingCancellable
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.util.generateNonce



private val MAIN_CONTEXT = Context.DefaultVisionOS

private val FALLBACK_CONTEXTS = arrayOf(
    Context.YouTubeAndroid,
    Context.DefaultVR,
    Context.TvSimply,
    Context.DefaultWebNoLang,
    Context.OnlyWeb
)

private val PlayerResponse.isValid
    get() = playabilityStatus.status == "OK" &&
        (streamingData?.adaptiveFormats?.any { it.url != null || it.signatureCipher != null } == true ||
         streamingData?.formats?.any { it.url != null || it.signatureCipher != null } == true ||
         (!streamingData?.serverAbrStreamingUrl.isNullOrBlank() &&
             streamingData.adaptiveFormats.any { it.isAudio }))

private val PlayerResponse.StreamingData.highestQualityFormat: PlayerResponse.StreamingData.Format?
    get() = (adaptiveFormats + formats.orEmpty())
        .filter { it.isAudio }
        .maxWithOrNull(
            compareBy<PlayerResponse.StreamingData.Format> { it.averageBitrate ?: it.bitrate ?: 0 }
                .thenBy { it.itag == 251 }
                .thenBy { it.mimeType.contains("webm") }
        )



private val WEB_POTOKEN_CLIENTS = setOf("WEB_REMIX", "TVHTML5_SIMPLY", "WEB", "WEB_CREATOR")

private suspend fun Innertube.getPlayerResponse(
    body: PlayerBody,
    context: Context
): Result<PlayerResponse> = runCatching {
    logger.info("Trying ${context.client.clientName} ${context.client.clientVersion} ${context.client.platform}")

    context.client.getConfiguration()
        ?: error("Failed to get configuration for client ${context.client.clientName}")

    val cpn = generateNonce(16).decodeToString()
    val isWebCipherClient = context.client.clientName in WEB_POTOKEN_CLIENTS
    val timestamp = if (isWebCipherClient) {
        StreamCipher.getSignatureTimestamp().getOrNull()
    } else null
    val poTokens = if (isWebCipherClient) {
        context.client.visitorData?.let { visitorData ->
            StreamCipher.getWebPoTokens(body.videoId, visitorData)
        }
    } else null

    // Fixed: Applied withRetry to handle network flakes automatically
    val responseAsText = Innertube.withRetry {
        val httpResponse = client.post(if (context.client.music) PLAYER_MUSIC else PLAYER) {
            setBody(
                body.copy(
                    context = context,
                    cpn = cpn,
                    playbackContext = timestamp?.let {
                        PlayerBody.PlaybackContext(
                            PlayerBody.PlaybackContext.ContentPlaybackContext(
                                signatureTimestamp = it.toString()
                            )
                        )
                    } ?: body.playbackContext,
                    serviceIntegrityDimensions = poTokens?.let {
                        PlayerBody.ServiceIntegrityDimensions(poToken = it.playerRequestPoToken)
                    } ?: body.serviceIntegrityDimensions
                )
            )
            context.apply()
            header("X-Goog-Api-Format-Version", "2")
        }
        httpResponse.bodyAsText()
    }

    val response = json.decodeFromString<PlayerResponse>(responseAsText)
    response.userAgent = context.client.userAgent
    response
}

suspend fun Innertube.player(body: PlayerBody): Result<PlayerResponse?>? = runCatchingCancellable {
    val mainPlayerResponse = getPlayerResponse(body, MAIN_CONTEXT).getOrNull()

    // 1. Check Main Context
    if (mainPlayerResponse != null && mainPlayerResponse.isValid) {
        val format = mainPlayerResponse.streamingData?.highestQualityFormat
        if (format != null) {
            val streamUrl = StreamCipher.getStreamUrl(format, body.videoId).getOrNull()
            if (streamUrl != null || !mainPlayerResponse.streamingData.serverAbrStreamingUrl.isNullOrBlank()) {
                logger.info("Success! Found working stream with ${MAIN_CONTEXT.client.clientName}")
                return@runCatchingCancellable mainPlayerResponse
            }
        }
    }

    logger.warn("Main client failed. Trying fallback clients sequentially...")

    // 2. Sequential Fallback Fetching
    for (context in FALLBACK_CONTEXTS) {
        val currentPlayerResponse = getPlayerResponse(body, context).getOrNull()

        if (currentPlayerResponse != null && currentPlayerResponse.isValid) {
            val format = currentPlayerResponse.streamingData?.highestQualityFormat
            if (format != null) {
                val streamUrl = StreamCipher.getStreamUrl(format, body.videoId).getOrNull()
                if (streamUrl != null || !currentPlayerResponse.streamingData.serverAbrStreamingUrl.isNullOrBlank()) {
                    logger.info("Success! Found working stream with ${context.client.clientName}")
                    val finalResponse = mainPlayerResponse?.copy(
                        streamingData = currentPlayerResponse.streamingData,
                        playerConfig = currentPlayerResponse.playerConfig ?: mainPlayerResponse.playerConfig
                    ) ?: currentPlayerResponse
                    finalResponse.userAgent = currentPlayerResponse.userAgent
                    return@runCatchingCancellable finalResponse
                }
            }
        }
    }

    logger.error("Could not find any working stream for videoId: ${body.videoId}")
    null
}

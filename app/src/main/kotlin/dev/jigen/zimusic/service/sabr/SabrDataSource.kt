package dev.jigen.zimusic.service.sabr

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.math.min

internal object SabrSessionStore {
    private val sessions: MutableMap<String, SabrStreamSession> = Collections.synchronizedMap(
        object : LinkedHashMap<String, SabrStreamSession>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SabrStreamSession>?): Boolean = size > 32
        }
    )

    fun put(videoId: String, session: SabrStreamSession) {
        sessions[videoId] = session
    }

    fun get(videoId: String): SabrStreamSession? = sessions[videoId]
}

@UnstableApi
internal class SabrDataSource(
    private val httpClient: OkHttpClient
) : BaseDataSource(/* isNetwork = */ true) {

    private var uri: Uri? = null
    private var session: SabrStreamSession? = null
    private var client: SabrClient? = null
    private var currentBuffer: ByteArray = ByteArray(0)
    private var bufferOffset: Int = 0
    private var bytesToSkip: Long = 0L
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var opened = false
    private var eos = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)

        val videoId = dataSpec.uri.getQueryParameter("videoId")
            ?: throw IOException("Missing videoId in SABR URI: ${dataSpec.uri}")
        val stored = SabrSessionStore.get(videoId)
            ?: throw IOException("No active SABR session for videoId=$videoId")

        val activeSession = stored.copy()
        val sabrClient = SabrClient(httpClient)

        // Approximate seek position if ExoPlayer opens at a non-zero byte offset
        if (dataSpec.position > 0L) {
            val clen = activeSession.contentLength
            if (clen != null && clen > 0L && activeSession.totalDurationMs > 0L) {
                val approxMs = (dataSpec.position * activeSession.totalDurationMs) / clen
                sabrClient.resetForSeek(approxMs)
                bytesToSkip = 0L
            } else {
                sabrClient.resetForSeek(0L)
                bytesToSkip = dataSpec.position
            }
        } else {
            bytesToSkip = 0L
        }

        session = activeSession
        client = sabrClient
        currentBuffer = ByteArray(0)
        bufferOffset = 0
        eos = false

        val totalLength = activeSession.contentLength
        val resolvedLength = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            totalLength != null && dataSpec.position < totalLength -> totalLength - dataSpec.position
            else -> C.LENGTH_UNSET.toLong()
        }
        bytesRemaining = resolvedLength
        opened = true
        transferStarted(dataSpec)
        return resolvedLength
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        val activeSession = session ?: return C.RESULT_END_OF_INPUT
        val activeClient = client ?: return C.RESULT_END_OF_INPUT

        while (bufferOffset >= currentBuffer.size) {
            if (eos) return C.RESULT_END_OF_INPUT
            val chunk = activeClient.fetchNextChunk(activeSession)
            if (chunk.errorCode != null && chunk.audioBytes.isEmpty()) {
                throw IOException("SABR error ${chunk.errorCode} (${chunk.errorType})")
            }
            if (chunk.backoffTimeMs > 0L) {
                try {
                    Thread.sleep(chunk.backoffTimeMs.coerceAtMost(5_000L))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return C.RESULT_END_OF_INPUT
                }
            }
            if (chunk.isStreamFinished && chunk.audioBytes.isEmpty()) {
                eos = true
                return C.RESULT_END_OF_INPUT
            }
            if (chunk.audioBytes.isEmpty()) {
                if (chunk.bufferedRanges.isEmpty()) {
                    eos = true
                    return C.RESULT_END_OF_INPUT
                }
                continue
            }

            if (bytesToSkip > 0L) {
                if (bytesToSkip >= chunk.audioBytes.size) {
                    bytesToSkip -= chunk.audioBytes.size
                    continue
                } else {
                    currentBuffer = chunk.audioBytes
                    bufferOffset = bytesToSkip.toInt()
                    bytesToSkip = 0L
                }
            } else {
                currentBuffer = chunk.audioBytes
                bufferOffset = 0
            }
        }

        val available = currentBuffer.size - bufferOffset
        val maxRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            min(length, available)
        } else {
            min(min(length.toLong(), available.toLong()), bytesRemaining).toInt()
        }

        System.arraycopy(currentBuffer, bufferOffset, buffer, offset, maxRead)
        bufferOffset += maxRead
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= maxRead
        }
        bytesTransferred(maxRead)
        return maxRead
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        session = null
        client = null
        currentBuffer = ByteArray(0)
        bufferOffset = 0
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    class Factory(
        private val upstreamFactory: DataSource.Factory
    ) : DataSource.Factory {
        private val sabrHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
        }

        override fun createDataSource(): DataSource {
            val httpSource = upstreamFactory.createDataSource()
            return RoutingDataSource(httpSource, SabrDataSource(sabrHttpClient))
        }
    }

    private class RoutingDataSource(
        private val httpSource: DataSource,
        private val sabrSource: SabrDataSource
    ) : DataSource {
        private var activeSource: DataSource = httpSource

        override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
            httpSource.addTransferListener(transferListener)
            sabrSource.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            activeSource = if (dataSpec.uri.scheme == "sabr") sabrSource else httpSource
            return activeSource.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            activeSource.read(buffer, offset, length)

        override fun getUri(): Uri? = activeSource.uri

        override fun getResponseHeaders(): Map<String, List<String>> = activeSource.responseHeaders

        override fun close() = activeSource.close()
    }
}

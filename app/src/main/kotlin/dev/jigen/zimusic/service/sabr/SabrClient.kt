package dev.jigen.zimusic.service.sabr

import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException

internal data class SabrFormatId(
    val itag: Int,
    val lastModified: Long = 0L,
    val xtags: String? = null
)

internal data class SabrBufferedRange(
    val formatId: SabrFormatId,
    val startTimeMs: Long,
    val durationMs: Long,
    val startSegmentIndex: Int,
    val endSegmentIndex: Int
)

internal data class SabrMediaHeader(
    val headerId: Int,
    val itag: Int,
    val lastModified: Long,
    val startRange: Long,
    val isInitSeg: Boolean,
    val sequenceNumber: Int,
    val startMs: Long,
    val durationMs: Long,
    val contentLength: Long?
)

internal data class SabrStreamSession(
    val videoId: String,
    var serverAbrStreamingUrl: String,
    val ustreamerConfigBase64: String?,
    val formatId: SabrFormatId,
    val userAgent: String?,
    val poToken: String? = null,
    val totalDurationMs: Long = 0L,
    val contentLength: Long? = null
)

internal data class SabrResponseChunk(
    val audioBytes: ByteArray,
    val nextPlaybackCookie: ByteArray?,
    val redirectUrl: String?,
    val backoffTimeMs: Long,
    val errorCode: Int?,
    val errorType: String?,
    val bufferedRanges: List<SabrBufferedRange>,
    val isStreamFinished: Boolean
)

/**
 * Lightweight Kotlin Protobuf + UMP (Universal Media Protocol) client for YouTube SABR streams.
 */
internal class SabrClient(
    private val httpClient: OkHttpClient
) {
    private var requestNumber = 0
    private var playbackCookie: ByteArray? = null
    private val bufferedRanges = mutableListOf<SabrBufferedRange>()
    private var currentStartMs = 0L

    fun resetForSeek(targetTimeMs: Long) {
        currentStartMs = targetTimeMs.coerceAtLeast(0L)
        bufferedRanges.clear()
    }

    fun fetchNextChunk(session: SabrStreamSession): SabrResponseChunk {
        val requestBytes = encodeVideoPlaybackAbrRequest(
            playerTimeMs = currentStartMs,
            formatId = session.formatId,
            bufferedRanges = bufferedRanges,
            ustreamerConfig = decodeBase64(session.ustreamerConfigBase64),
            playbackCookie = playbackCookie,
            poToken = decodeBase64(session.poToken)
        )

        val rn = requestNumber++
        val urlWithRn = buildString {
            append(session.serverAbrStreamingUrl)
            append(if ('?' in session.serverAbrStreamingUrl) "&" else "?")
            append("rn=").append(rn)
        }

        val reqBuilder = Request.Builder()
            .url(urlWithRn)
            .post(requestBytes.toRequestBody("application/x-protobuf".toMediaType()))
            .header("Accept", "application/vnd.yt-ump")
            .header("Content-Type", "application/x-protobuf")

        session.userAgent?.let { reqBuilder.header("User-Agent", it) }

        val response = httpClient.newCall(reqBuilder.build()).execute()
        response.use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("SABR HTTP ${resp.code}: ${resp.message}")
            }
            val raw = resp.body?.bytes() ?: ByteArray(0)
            return parseUmpResponse(raw, session.formatId).also { chunk ->
                chunk.nextPlaybackCookie?.let { playbackCookie = it }
                chunk.redirectUrl?.let { session.serverAbrStreamingUrl = it }
                if (chunk.bufferedRanges.isNotEmpty()) {
                    bufferedRanges.clear()
                    bufferedRanges.addAll(chunk.bufferedRanges)
                    currentStartMs = chunk.bufferedRanges.maxOf { it.startTimeMs + it.durationMs }
                }
            }
        }
    }

    private fun parseUmpResponse(data: ByteArray, targetFormat: SabrFormatId): SabrResponseChunk {
        val headersById = mutableMapOf<Int, SabrMediaHeader>()
        val audioOut = ByteArrayOutputStream()
        var nextCookie: ByteArray? = null
        var redirectUrl: String? = null
        var backoffMs = 0L
        var errCode: Int? = null
        var errType: String? = null
        val newRanges = mutableListOf<SabrBufferedRange>()
        var streamFinished = false

        var pos = 0
        while (pos < data.size) {
            val (partType, nextPos1) = readUmpVarInt(data, pos) ?: break
            val (partSize, nextPos2) = readUmpVarInt(data, nextPos1) ?: break
            pos = nextPos2
            if (partSize < 0 || pos + partSize > data.size) break
            val partEnd = pos + partSize

            when (partType) {
                UMP_MEDIA_HEADER -> {
                    val hdr = parseMediaHeader(data, pos, partEnd)
                    if (hdr != null) {
                        headersById[hdr.headerId] = hdr
                    }
                }
                UMP_MEDIA -> {
                    val (hdrId, dataStart) = readUmpVarInt(data, pos) ?: (null to pos)
                    if (hdrId != null && dataStart <= partEnd) {
                        val hdr = headersById[hdrId]
                        if (hdr == null || hdr.itag == targetFormat.itag || targetFormat.itag == 0) {
                            audioOut.write(data, dataStart, partEnd - dataStart)
                        }
                    }
                }
                UMP_MEDIA_END -> {
                    val (hdrId, _) = readUmpVarInt(data, pos) ?: (null to pos)
                    val hdr = hdrId?.let { headersById.remove(it) }
                    if (hdr != null && !hdr.isInitSeg && hdr.durationMs > 0) {
                        newRanges.add(
                            SabrBufferedRange(
                                formatId = targetFormat,
                                startTimeMs = hdr.startMs,
                                durationMs = hdr.durationMs,
                                startSegmentIndex = hdr.sequenceNumber,
                                endSegmentIndex = hdr.sequenceNumber
                            )
                        )
                    }
                    if (hdr != null && hdr.durationMs == 0L && !hdr.isInitSeg) {
                        streamFinished = true
                    }
                }
                UMP_NEXT_REQUEST_POLICY -> {
                    parseNextRequestPolicy(data, pos, partEnd)?.let { (cookie, backoff) ->
                        if (cookie != null) nextCookie = cookie
                        if (backoff > 0) backoffMs = backoff
                    }
                }
                UMP_SABR_REDIRECT -> {
                    parseStringField(data, pos, partEnd, 1)?.let { redirectUrl = it }
                }
                UMP_SABR_ERROR -> {
                    val (type, code) = parseSabrError(data, pos, partEnd)
                    errType = type
                    errCode = code
                }
                UMP_STREAM_PROTECTION_STATUS -> {
                    // Field 1: status (3 = attestation rejected)
                    val status = parseIntField(data, pos, partEnd, 1)
                    if (status == 3) {
                        errType = "STREAM_PROTECTION_REJECTED"
                        errCode = 3
                    }
                }
            }
            pos = partEnd
        }

        return SabrResponseChunk(
            audioBytes = audioOut.toByteArray(),
            nextPlaybackCookie = nextCookie,
            redirectUrl = redirectUrl,
            backoffTimeMs = backoffMs,
            errorCode = errCode,
            errorType = errType,
            bufferedRanges = newRanges,
            isStreamFinished = streamFinished
        )
    }

    private fun decodeBase64(value: String?): ByteArray? {
        if (value.isNullOrBlank()) return null
        return runCatching {
            Base64.decode(value, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        }.getOrElse {
            runCatching { Base64.decode(value, Base64.DEFAULT) }.getOrNull()
        }
    }

    companion object {
        private const val UMP_MEDIA_HEADER = 20
        private const val UMP_MEDIA = 21
        private const val UMP_MEDIA_END = 22
        private const val UMP_NEXT_REQUEST_POLICY = 35
        private const val UMP_SABR_REDIRECT = 43
        private const val UMP_SABR_ERROR = 44
        private const val UMP_STREAM_PROTECTION_STATUS = 58
    }
}

private fun readUmpVarInt(data: ByteArray, offset: Int): Pair<Int, Int>? {
    if (offset >= data.size) return null
    val b0 = data[offset].toInt() and 0xFF
    return when {
        b0 < 0x80 -> b0 to (offset + 1)
        b0 < 0xC0 -> {
            if (offset + 2 > data.size) return null
            val b1 = data[offset + 1].toInt() and 0xFF
            ((b0 and 0x3F) + (b1 shl 6)) to (offset + 2)
        }
        b0 < 0xE0 -> {
            if (offset + 3 > data.size) return null
            val b1 = data[offset + 1].toInt() and 0xFF
            val b2 = data[offset + 2].toInt() and 0xFF
            ((b0 and 0x1F) + (b1 shl 5) + (b2 shl 13)) to (offset + 3)
        }
        b0 < 0xF0 -> {
            if (offset + 4 > data.size) return null
            val b1 = data[offset + 1].toInt() and 0xFF
            val b2 = data[offset + 2].toInt() and 0xFF
            val b3 = data[offset + 3].toInt() and 0xFF
            ((b0 and 0x0F) + (b1 shl 4) + (b2 shl 12) + (b3 shl 20)) to (offset + 4)
        }
        else -> {
            if (offset + 5 > data.size) return null
            val b1 = data[offset + 1].toInt() and 0xFF
            val b2 = data[offset + 2].toInt() and 0xFF
            val b3 = data[offset + 3].toInt() and 0xFF
            val b4 = data[offset + 4].toInt() and 0xFF
            (b1 + (b2 shl 8) + (b3 shl 16) + (b4 shl 24)) to (offset + 5)
        }
    }
}

private fun encodeVideoPlaybackAbrRequest(
    playerTimeMs: Long,
    formatId: SabrFormatId,
    bufferedRanges: List<SabrBufferedRange>,
    ustreamerConfig: ByteArray?,
    playbackCookie: ByteArray?,
    poToken: ByteArray?
): ByteArray {
    val out = ByteArrayOutputStream()

    // Field 1: ClientAbrState
    val abrState = ProtoWriter().apply {
        writeVarIntField(2, playerTimeMs)
        writeVarIntField(29, 0L) // visibility
        writeVarIntField(31, 1L) // playerState = PLAYING
        writeVarIntField(40, 1L) // enabledTrackTypesBitfield = AUDIO_ONLY (1)
    }.toByteArray()
    val writer = ProtoWriter()
    writer.writeBytesField(1, abrState)

    // Field 2 & Field 19: selectedFormatIds & selectedAudioFormatIds
    val encodedFormatId = ProtoWriter().apply {
        writeVarIntField(1, formatId.itag.toLong())
        if (formatId.lastModified > 0L) writeVarIntField(2, formatId.lastModified)
        formatId.xtags?.let { writeBytesField(3, it.toByteArray()) }
    }.toByteArray()
    writer.writeBytesField(2, encodedFormatId)
    writer.writeBytesField(19, encodedFormatId)

    // Field 3: bufferedRanges
    for (range in bufferedRanges) {
        val rangeBytes = ProtoWriter().apply {
            writeBytesField(1, encodedFormatId)
            writeVarIntField(2, range.startTimeMs)
            writeVarIntField(3, range.durationMs)
            writeVarIntField(4, range.startSegmentIndex.toLong())
            writeVarIntField(5, range.endSegmentIndex.toLong())
        }.toByteArray()
        writer.writeBytesField(3, rangeBytes)
    }

    // Field 4: playerTimeMs
    writer.writeVarIntField(4, playerTimeMs)

    // Field 5: videoPlaybackUstreamerConfig
    ustreamerConfig?.let { writer.writeBytesField(5, it) }

    // Field 16: playbackCookie
    playbackCookie?.let { writer.writeBytesField(16, it) }

    // Field 17: poToken
    poToken?.let { writer.writeBytesField(17, it) }

    out.write(writer.toByteArray())
    return out.toByteArray()
}

private class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun writeVarIntField(fieldNumber: Int, value: Long) {
        writeTag(fieldNumber, 0)
        writeRawVarInt(value)
    }

    fun writeBytesField(fieldNumber: Int, bytes: ByteArray) {
        writeTag(fieldNumber, 2)
        writeRawVarInt(bytes.size.toLong())
        out.write(bytes)
    }

    private fun writeTag(fieldNumber: Int, wireType: Int) {
        writeRawVarInt(((fieldNumber shl 3) or wireType).toLong())
    }

    private fun writeRawVarInt(v: Long) {
        var value = v
        while (true) {
            if ((value and 0x7FL.inv()) == 0L) {
                out.write(value.toInt())
                return
            } else {
                out.write(((value.toInt() and 0x7F) or 0x80))
                value = value ushr 7
            }
        }
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

private fun readProtoVarInt(data: ByteArray, start: Int, end: Int): Pair<Long, Int>? {
    var result = 0L
    var shift = 0
    var pos = start
    while (pos < end && shift < 64) {
        val b = data[pos++].toInt() and 0xFF
        result = result or ((b and 0x7F).toLong() shl shift)
        if ((b and 0x80) == 0) return result to pos
        shift += 7
    }
    return null
}

private fun skipProtoField(data: ByteArray, wireType: Int, start: Int, end: Int): Int {
    return when (wireType) {
        0 -> readProtoVarInt(data, start, end)?.second ?: end
        1 -> (start + 8).coerceAtMost(end)
        2 -> {
            val (len, next) = readProtoVarInt(data, start, end) ?: return end
            (next + len.toInt()).coerceAtMost(end)
        }
        5 -> (start + 4).coerceAtMost(end)
        else -> end
    }
}

private fun parseMediaHeader(data: ByteArray, start: Int, end: Int): SabrMediaHeader? {
    var headerId = 0
    var itag = 0
    var lmt = 0L
    var startRange = 0L
    var isInitSeg = false
    var seqNum = 0
    var startMs = 0L
    var durationMs = 0L
    var contentLength: Long? = null

    var pos = start
    while (pos < end) {
        val (tag, nextPos) = readProtoVarInt(data, pos, end) ?: break
        pos = nextPos
        val fieldNum = (tag ushr 3).toInt()
        val wireType = (tag and 0x07).toInt()
        when {
            wireType == 0 -> {
                val (v, np) = readProtoVarInt(data, pos, end) ?: break
                pos = np
                when (fieldNum) {
                    1 -> headerId = v.toInt()
                    3 -> itag = v.toInt()
                    4 -> lmt = v
                    6 -> startRange = v
                    8 -> isInitSeg = v != 0L
                    9 -> seqNum = v.toInt()
                    11 -> startMs = v
                    12 -> durationMs = v
                    14 -> contentLength = v
                }
            }
            else -> pos = skipProtoField(data, wireType, pos, end)
        }
    }
    return SabrMediaHeader(headerId, itag, lmt, startRange, isInitSeg, seqNum, startMs, durationMs, contentLength)
}

private fun parseNextRequestPolicy(data: ByteArray, start: Int, end: Int): Pair<ByteArray?, Long>? {
    var cookie: ByteArray? = null
    var backoffMs = 0L
    var pos = start
    while (pos < end) {
        val (tag, nextPos) = readProtoVarInt(data, pos, end) ?: break
        pos = nextPos
        val fieldNum = (tag ushr 3).toInt()
        val wireType = (tag and 0x07).toInt()
        when {
            wireType == 0 && fieldNum == 4 -> {
                val (v, np) = readProtoVarInt(data, pos, end) ?: break
                pos = np
                backoffMs = v
            }
            wireType == 2 && fieldNum == 7 -> {
                val (len, np) = readProtoVarInt(data, pos, end) ?: break
                val byteEnd = (np + len.toInt()).coerceAtMost(end)
                cookie = data.copyOfRange(np, byteEnd)
                pos = byteEnd
            }
            else -> pos = skipProtoField(data, wireType, pos, end)
        }
    }
    return cookie to backoffMs
}

private fun parseStringField(data: ByteArray, start: Int, end: Int, targetField: Int): String? {
    var pos = start
    while (pos < end) {
        val (tag, nextPos) = readProtoVarInt(data, pos, end) ?: break
        pos = nextPos
        val fieldNum = (tag ushr 3).toInt()
        val wireType = (tag and 0x07).toInt()
        if (wireType == 2 && fieldNum == targetField) {
            val (len, np) = readProtoVarInt(data, pos, end) ?: break
            val byteEnd = (np + len.toInt()).coerceAtMost(end)
            return String(data, np, byteEnd - np, Charsets.UTF_8)
        }
        pos = skipProtoField(data, wireType, pos, end)
    }
    return null
}

private fun parseIntField(data: ByteArray, start: Int, end: Int, targetField: Int): Int? {
    var pos = start
    while (pos < end) {
        val (tag, nextPos) = readProtoVarInt(data, pos, end) ?: break
        pos = nextPos
        val fieldNum = (tag ushr 3).toInt()
        val wireType = (tag and 0x07).toInt()
        if (wireType == 0 && fieldNum == targetField) {
            val (v, _) = readProtoVarInt(data, pos, end) ?: break
            return v.toInt()
        }
        pos = skipProtoField(data, wireType, pos, end)
    }
    return null
}

private fun parseSabrError(data: ByteArray, start: Int, end: Int): Pair<String?, Int?> {
    var type: String? = null
    var code: Int? = null
    var pos = start
    while (pos < end) {
        val (tag, nextPos) = readProtoVarInt(data, pos, end) ?: break
        pos = nextPos
        val fieldNum = (tag ushr 3).toInt()
        val wireType = (tag and 0x07).toInt()
        when {
            wireType == 2 && fieldNum == 1 -> {
                val (len, np) = readProtoVarInt(data, pos, end) ?: break
                val byteEnd = (np + len.toInt()).coerceAtMost(end)
                type = String(data, np, byteEnd - np, Charsets.UTF_8)
                pos = byteEnd
            }
            wireType == 0 && fieldNum == 2 -> {
                val (v, np) = readProtoVarInt(data, pos, end) ?: break
                code = v.toInt()
                pos = np
            }
            else -> pos = skipProtoField(data, wireType, pos, end)
        }
    }
    return type to code
}

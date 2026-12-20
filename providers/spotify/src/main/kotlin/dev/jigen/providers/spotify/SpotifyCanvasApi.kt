package dev.jigen.providers.spotify

import dev.jigen.providers.spotify.models.CanvasType
import dev.jigen.providers.spotify.models.SpotifyCanvas
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

object SpotifyCanvasApi {

    private const val CANVAZ_URL = "https://spclient.wg.spotify.com/canvaz-cache/v0/canvases"
    private const val GQL_URL    = "https://api-partner.spotify.com/pathfinder/v2/query"
    private const val DECORATE_HASH =
        "383de00240775c39a6afe0b1055dc562b2a3930894201f9762f3fc32a74971c7"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val client by lazy {
        HttpClient(OkHttp) {
            install(ContentNegotiation) { json(json) }
            defaultRequest {
                header("User-Agent", USER_AGENT)
                header("App-Platform", "WebPlayer")
                header("Origin", "https://open.spotify.com")
                header("Referer", "https://open.spotify.com/")
            }
            expectSuccess = false
        }
    }

    @Suppress("unused")
    suspend fun fetchCanvas(
        accessToken: String,
        trackUri: String,       // "spotify:track:4Q0qVhFQa7j6jRKzo3HDmP"
    ): Result<SpotifyCanvas?> = runCatching {
        fetchCanvases(accessToken, listOf(trackUri)).getOrThrow().firstOrNull()
    }

    suspend fun fetchCanvases(
        accessToken: String,
        trackUris: List<String>,
    ): Result<List<SpotifyCanvas>> = runCatching {
        if (trackUris.isEmpty()) return@runCatching emptyList()

        // Try proto endpoint first (most accurate + gives direct CDN URLs)
        val protoResult = runCatching { fetchCanvasesProto(accessToken, trackUris) }
        if (protoResult.isSuccess) {
            // Deduplicate: multiple track variants (same song, different regions/albums)
            // can all map to the same canvas file. Keep first occurrence of each URL.
            return@runCatching protoResult.getOrThrow().distinctBy { it.url }
        }

        fetchCanvasesViaGqlFallback(accessToken, trackUris).distinctBy { it.url }
    }

    private suspend fun fetchCanvasesProto(
        accessToken: String,
        trackUris: List<String>,
    ): List<SpotifyCanvas> {
        val requestBytes = buildCanvazRequest(trackUris)

        val response = client.post(CANVAZ_URL) {
            header("Authorization", "Bearer $accessToken")
            header("Accept", "application/x-protobuf")
            setBody(
                io.ktor.http.content.ByteArrayContent(
                    bytes = requestBytes,
                    contentType = ContentType("application", "x-protobuf"),
                )
            )
        }

        if (response.status == HttpStatusCode.Unauthorized)
            throw SpotifyAuthException(401, "Canvas: token expired")
        if (response.status != HttpStatusCode.OK)
            throw Exception("Canvas proto HTTP ${response.status.value}")

        val responseBytes = response.bodyAsBytes()
        return parseCanvazResponse(responseBytes)
    }

    private fun buildCanvazRequest(trackUris: List<String>): ByteArray {
        val out = mutableListOf<Byte>()
        for (uri in trackUris) {
            val uriBytes = uri.encodeToByteArray()
            val inner = mutableListOf<Byte>()
            inner.add(0x0A.toByte())
            inner.addAll(varint(uriBytes.size))
            inner.addAll(uriBytes.toList())
            out.add(0x0A.toByte())
            out.addAll(varint(inner.size))
            out.addAll(inner)
        }
        return out.toByteArray()
    }

    private fun parseCanvazResponse(
        bytes: ByteArray,
    ): List<SpotifyCanvas> {
        val canvases = mutableListOf<SpotifyCanvas>()
        var i = 0
        while (i < bytes.size) {
            val tag = bytes[i].toInt() and 0xFF; i++
            val fieldNum = tag ushr 3
            val wireType = tag and 0x07

            when (wireType) {
                2 -> {
                    val (length, consumed) = readVarint(bytes, i); i += consumed
                    val chunk = bytes.copyOfRange(i, (i + length).toInt()); i += length.toInt()

                    if (fieldNum == 1) {
                        // Parse inner canvas message
                        parseCanvasEntry(chunk)?.let { canvases.add(it) }
                    }
                }
                else -> {
                    // skip unknown wire types gracefully
                    i = skipField(bytes, i, wireType)
                }
            }
        }
        return canvases
    }

    private fun parseCanvasEntry(bytes: ByteArray): SpotifyCanvas? {
        var canvasFileHash = ""  // field 1
        var canvasUrl      = ""  // field 2
        var canvasHash     = ""  // field 3 — checksum string, NOT durationMs
        var typeInt        = 3   // field 4 — 3=VIDEO, 2=IMAGE
        var trackUri       = ""  // field 5 — the real track URI
        var canvasUri      = ""  // field 11

        var i = 0
        while (i < bytes.size) {
            val tag = bytes[i].toInt() and 0xFF; i++
            val fieldNum = tag ushr 3
            val wireType = tag and 0x07

            when (wireType) {
                2 -> {
                    val (length, consumed) = readVarint(bytes, i); i += consumed
                    val chunk = bytes.copyOfRange(i, (i + length).toInt()); i += length.toInt()
                    when (fieldNum) {
                        1  -> canvasFileHash = chunk.decodeToString()
                        2  -> canvasUrl      = chunk.decodeToString()
                        3  -> canvasHash     = chunk.decodeToString()
                        5  -> trackUri       = chunk.decodeToString()
                        11 -> canvasUri      = chunk.decodeToString()
                    }
                }
                0 -> {
                    val (value, consumed) = readVarint(bytes, i); i += consumed
                    when (fieldNum) {
                        4 -> typeInt = value.toInt()
                    }
                }
                else -> {
                    i = skipField(bytes, i, wireType)
                }
            }
        }

        if (trackUri.isBlank() || canvasUrl.isBlank()) return null
        return SpotifyCanvas(
            trackUri   = trackUri,
            url        = canvasUrl,
            durationMs = 0,  // not present in this proto; fetch separately if needed
            type       = if (typeInt == 2) CanvasType.IMAGE else CanvasType.VIDEO,
        )
    }

    private suspend fun fetchCanvasesViaGqlFallback(
        accessToken: String,
        trackUris: List<String>,
    ): List<SpotifyCanvas> {
        val urisWithCanvas = checkHasCanvasGql(accessToken, trackUris)
        if (urisWithCanvas.isEmpty()) return emptyList()
        return fetchCanvasesProto(accessToken, urisWithCanvas)
    }

    private suspend fun checkHasCanvasGql(
        accessToken: String,
        trackUris: List<String>,
    ): List<String> {
        val urisJson = trackUris.joinToString(",") { "\"$it\"" }
        val body = """
            {
              "variables": { "uris": [$urisJson] },
              "operationName": "decorateContextTracks",
              "extensions": {
                "persistedQuery": {
                  "version": 1,
                  "sha256Hash": "$DECORATE_HASH"
                }
              }
            }
        """.trimIndent()

        val response = client.post(GQL_URL) {
            header("Authorization", "Bearer $accessToken")
            setBody(TextContent(body, ContentType.Application.Json))
        }
        if (response.status != HttpStatusCode.OK) return emptyList()

        val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
        val tracks = root["data"]?.jsonObject
            ?.get("tracks")?.jsonArray
            ?: return emptyList()

        return tracks.mapNotNull { trackElem ->
            val obj = trackElem.jsonObject
            val uri = obj["uri"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val videoCount = obj["associationsV3"]
                ?.jsonObject?.get("videoAssociations")
                ?.jsonObject?.get("totalCount")
                ?.jsonPrimitive?.content?.toIntOrNull() ?: 0
            if (videoCount > 0) uri else null
        }
    }

    private fun varint(value: Int): List<Byte> {
        val out = mutableListOf<Byte>()
        var v = value
        while (v > 0x7F) {
            out.add((v and 0x7F or 0x80).toByte())
            v = v ushr 7
        }
        out.add(v.toByte())
        return out
    }

    private fun readVarint(bytes: ByteArray, start: Int): Pair<Long, Int> {
        var value = 0L
        var shift = 0
        var i = start
        while (i < bytes.size) {
            val b = bytes[i++].toInt() and 0xFF
            value = value or ((b and 0x7F).toLong() shl shift)
            shift += 7
            if (b and 0x80 == 0) break
        }
        return value to (i - start)
    }

    private fun skipField(bytes: ByteArray, start: Int, wireType: Int): Int {
        var i = start
        return when (wireType) {
            0 -> {
                while (i < bytes.size && bytes[i].toInt() and 0x80 != 0) i++
                i + 1
            }
            1 -> i + 8
            2 -> {
                val (length, consumed) = readVarint(bytes, i)
                i + consumed + length.toInt()
            }
            5 -> i + 4
            else -> bytes.size
        }
    }
}

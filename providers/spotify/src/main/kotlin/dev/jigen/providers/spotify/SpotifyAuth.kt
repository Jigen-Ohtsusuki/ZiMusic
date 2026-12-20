package dev.jigen.providers.spotify

import dev.jigen.providers.spotify.models.SpotifyInternalToken
import dev.jigen.providers.spotify.models.SpotifyUser
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URL
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.floor
import kotlin.time.Duration.Companion.milliseconds

class SpotifyAuthException(val statusCode: Int, override val message: String) : Exception(message)

object SpotifyAuth {
    private const val TOKEN_URL = "https://open.spotify.com/api/token"
    private const val SERVER_TIME_URL = "https://open.spotify.com/api/server-time"
    private const val GQL_URL = "https://api-partner.spotify.com/pathfinder/v2/query"
    private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    const val LOGIN_URL = "https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F"

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
    }

    private val ktorClient by lazy {
        HttpClient(OkHttp) {
            install(ContentNegotiation) { json(json) }
            defaultRequest {
                header("User-Agent", USER_AGENT)
                header("App-Platform", "WebPlayer")
                header("Origin", "https://open.spotify.com")
                header("Referer", "https://open.spotify.com/")
                header("Accept", "application/json")
                header("Connection", "keep-alive")
            }
            expectSuccess = false
        }
    }

    @Serializable
    private data class Nuance(val s: String, val v: Int)

    @Serializable
    private data class ServerTimeResponse(val serverTime: Long)

    suspend fun fetchAccessToken(
        spDc: String,
        spKey: String = "",
    ): Result<SpotifyInternalToken> = runCatching {
        val nuance = fetchNuance()
        val serverTimeSec = fetchServerTime()
        val totp = generateTotp(nuance.s, serverTimeSec)

        val tokenUrl = buildString {
            append(TOKEN_URL)
            append("?reason=transport")
            append("&productType=web-player")
            append("&totp=$totp")
            append("&totpServer=$totp")
            append("&totpVer=${nuance.v}")
        }

        val cookieHeader = buildString {
            append("sp_dc=$spDc")
            if (spKey.isNotEmpty()) {
                append("; sp_key=$spKey")
            }
        }

        val headers = mapOf(
            "Cookie" to cookieHeader,
            "App-Platform" to "WebPlayer",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin",
        )

        val body = withContext(Dispatchers.IO) {
            httpGet(tokenUrl, headers)
        }

        val token = json.decodeFromString<SpotifyInternalToken>(body)

        if (token.isAnonymous || token.accessToken.isBlank()) {
            throw SpotifyAuthException(
                401,
                "Received anonymous token — sp_dc cookie is invalid or expired",
            )
        }

        token
    }

    suspend fun fetchCurrentUser(accessToken: String, spDcCookie: String): Result<SpotifyUser> = runCatching {
        try {
            fetchCurrentUserGql(accessToken, spDcCookie)
        } catch (_: Exception) {
            fetchCurrentUserRest(accessToken, spDcCookie)
        }
    }

    private suspend fun fetchCurrentUserGql(accessToken: String, spDcCookie: String): SpotifyUser {
        val profileHash = SpotifyHashRegistry.getHash("profileAttributes")
        val body = """{"variables":{},"operationName":"profileAttributes","extensions":{"persistedQuery":{"version":1,"sha256Hash":"$profileHash"}}}"""

        val response = ktorClient.post(GQL_URL) {
            header("Authorization", "Bearer $accessToken")
            header("Cookie", "sp_dc=$spDcCookie")
            setBody(TextContent(body, ContentType.Application.Json))
        }

        if (response.status == HttpStatusCode.Unauthorized)
            throw SpotifyAuthException(401, "Token expired")
        if (response.status.value !in 200..299)
            throw SpotifyAuthException(response.status.value, "GQL error ${response.status.value}")

        val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
        val profile = root["data"]?.jsonObject
            ?.get("me")?.jsonObject
            ?.get("profile")?.jsonObject
            ?: throw SpotifyAuthException(500, "Invalid profileAttributes response")

        val uri = profile["uri"]?.jsonPrimitive?.contentOrNull ?: ""
        return SpotifyUser(
            id = uri.substringAfterLast(":"),
            displayName = profile["name"]?.jsonPrimitive?.contentOrNull,
            email = null,
            images = emptyList(),
        )
    }

    private suspend fun fetchCurrentUserRest(accessToken: String, spDcCookie: String): SpotifyUser {
        val maxRetries = 3
        for (attempt in 0 until maxRetries) {
            val response = ktorClient.get("https://api.spotify.com/v1/me") {
                header("Authorization", "Bearer $accessToken")
                header("Cookie", "sp_dc=$spDcCookie")
            }
            when {
                response.status == HttpStatusCode.OK ->
                    return response.body<SpotifyUser>()
                response.status == HttpStatusCode.TooManyRequests -> {
                    val wait = response.headers["Retry-After"]?.toLongOrNull() ?: ((attempt + 1) * 2L)
                    if (attempt < maxRetries - 1) delay((wait * 1000L).milliseconds)
                }
                response.status == HttpStatusCode.Unauthorized ->
                    throw SpotifyAuthException(401, "Token expired")
                else ->
                    throw SpotifyAuthException(response.status.value, "REST error ${response.status.value}")
            }
        }
        throw SpotifyAuthException(429, "Rate limited after $maxRetries retries")
    }

    private suspend fun fetchNuance(): Nuance = withContext(Dispatchers.IO) {
        val body = try {
            httpGet(SpotifyHashRegistry.TOTP_URL, emptyMap())
        } catch (e: Exception) {
            throw SpotifyAuthException(503, "Failed to fetch TOTP secret: ${e.message}")
        }
        val nuances = json.decodeFromString<List<Nuance>>(body)
        nuances.maxByOrNull { it.v }
            ?: throw SpotifyAuthException(500, "No nuance data found in gist")
    }

    private suspend fun fetchServerTime(): Long = withContext(Dispatchers.IO) {
        val headers = mapOf(
            "App-Platform" to "WebPlayer",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin",
        )
        val body = try {
            httpGet(SERVER_TIME_URL, headers)
        } catch (e: Exception) {
            throw SpotifyAuthException(503, "Failed to fetch Spotify server time: ${e.message}")
        }
        json.decodeFromString<ServerTimeResponse>(body).serverTime
    }

    private fun generateTotp(secret: String, serverTimeSec: Long): String {
        val key = base32Decode(secret)
        val interval = 30L
        val timeStep = floor(serverTimeSec.toDouble() / interval).toLong()

        val timeBytes = ByteArray(8)
        var value = timeStep
        for (i in 7 downTo 0) {
            timeBytes[i] = (value and 0xFF).toByte()
            value = value shr 8
        }

        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        val hash = mac.doFinal(timeBytes)

        val offset = hash[hash.size - 1].toInt() and 0x0F
        val code = ((hash[offset].toInt() and 0x7F) shl 24) or
            ((hash[offset + 1].toInt() and 0xFF) shl 16) or
            ((hash[offset + 2].toInt() and 0xFF) shl 8) or
            (hash[offset + 3].toInt() and 0xFF)

        return (code % 1_000_000).toString().padStart(6, '0')
    }

    private fun base32Decode(input: String): ByteArray {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val cleaned = input.uppercase().replace("=", "")

        val output = mutableListOf<Byte>()
        var buffer = 0
        var bitsLeft = 0

        for (c in cleaned) {
            val value = alphabet.indexOf(c)
            if (value < 0) continue
            buffer = (buffer shl 5) or value
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                output.add(((buffer shr bitsLeft) and 0xFF).toByte())
            }
        }

        return output.toByteArray()
    }

    private fun httpGet(urlString: String, extraHeaders: Map<String, String>): String {
        val connection = URL(urlString).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = true
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Connection", "keep-alive")
            connection.setRequestProperty("Accept", "application/json, text/plain, */*")
            connection.setRequestProperty("Accept-Language", "en-US,en;q=0.9")

            for ((key, value) in extraHeaders) {
                connection.setRequestProperty(key, value)
            }

            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                val errorBody = connection.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                throw SpotifyAuthException(responseCode, "HTTP $responseCode: $errorBody")
            }

            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}

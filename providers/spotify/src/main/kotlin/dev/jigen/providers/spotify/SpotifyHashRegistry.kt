package dev.jigen.providers.spotify

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal object SpotifyHashRegistry {
    const val HASHES_URL =
        "https://raw.githubusercontent.com/Jigen-Ohtsusuki/spotify-gql-registry/main/hashes.json"
    const val TOTP_URL =
        "https://raw.githubusercontent.com/Jigen-Ohtsusuki/spotify-gql-registry/main/spotify_totp.json"

    private val defaultHashes = mapOf(
        "canvas" to "575138ab27cd5c1b3e54da54d0a7cc8d85485402de26340c2145f0f6bb5e7a9f",
        "fetchLibraryTracks" to "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240",
        "fetchPlaylist" to "9d10e82a075b6d371a5a8161fc8b1b802ca55971d52bb79d127a0251a432c57e",
        "libraryV3" to "83c39c86ce0bd2f045ba068154ef1bf7a75483951fa1c7f1bf28a77b9540f38c",
        "profileAttributes" to "08ffb4730af3746e04a8301396f20875dbbce10c75243803091a9274eacc8ac0",
        "searchTracks" to "b02683192a98dde7966b5e6655a79eeb62713eab703eda9902c932818dd52751",
    )

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
    }

    private val client by lazy {
        HttpClient(OkHttp) {
            expectSuccess = false
        }
    }

    private val mutex = Mutex()
    @Volatile
    private var cachedHashes: Map<String, String>? = null
    @Volatile
    private var fetchedAtMs: Long = 0L

    suspend fun getHash(operation: String): String {
        val now = System.currentTimeMillis()
        val existing = cachedHashes
        if (existing != null && now - fetchedAtMs < 3_600_000L) {
            return existing[operation] ?: defaultHashes[operation].orEmpty()
        }

        val fetched = mutex.withLock {
            val current = cachedHashes
            if (current != null && System.currentTimeMillis() - fetchedAtMs < 3_600_000L) {
                current
            } else {
                fetchRemoteHashes()?.also {
                    cachedHashes = it
                    fetchedAtMs = System.currentTimeMillis()
                } ?: current
            }
        }

        return fetched?.get(operation) ?: defaultHashes[operation].orEmpty()
    }

    private suspend fun fetchRemoteHashes(): Map<String, String>? = runCatching {
        val response = client.get(HASHES_URL)
        if (response.status != HttpStatusCode.OK) return@runCatching null

        val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
        val ops = root["operations"]?.takeIf { it !is JsonNull }?.jsonObject ?: return@runCatching null

        buildMap {
            for ((name, value) in ops) {
                val hash = (value as? kotlinx.serialization.json.JsonObject)
                    ?.get("hash")
                    ?.takeIf { it !is JsonNull }
                    ?.jsonPrimitive
                    ?.contentOrNull
                if (!hash.isNullOrBlank()) put(name, hash)
            }
        }.takeIf { it.isNotEmpty() }
    }.getOrNull()
}

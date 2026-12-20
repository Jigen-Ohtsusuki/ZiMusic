package dev.jigen.providers.spotify

import dev.jigen.providers.spotify.models.SpotifyImage
import dev.jigen.providers.spotify.models.SpotifyPaging
import dev.jigen.providers.spotify.models.SpotifyPlaylist
import dev.jigen.providers.spotify.models.SpotifyPlaylistOwner
import dev.jigen.providers.spotify.models.SpotifyPlaylistTracksRef
import dev.jigen.providers.spotify.models.SpotifyTrack
import io.ktor.client.HttpClient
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

object SpotifyApi {
    private const val GQL_URL = "https://api-partner.spotify.com/pathfinder/v2/query"
    private const val CLIENT_TOKEN_URL = "https://clienttoken.spotify.com/v1/clienttoken"
    private const val WEB_PLAYER_CLIENT_ID = "d8a5ed958d274c2e8ee717e6a4b0971d"
    private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    @Volatile
    private var cachedClientToken: String? = null
    @Volatile
    private var cachedClientTokenExpiresAtMs: Long = 0L

    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        coerceInputValues = true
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
            }
            expectSuccess = false
        }
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key]?.takeIf { it !is JsonNull }?.jsonObject
    private fun JsonObject.str(key: String): String? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
    private fun JsonObject.int(key: String): Int? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull
    private fun JsonObject.arr(key: String): JsonArray? = this[key]?.takeIf { it !is JsonNull }?.jsonArray

    suspend fun fetchPlaylists(accessToken: String, limit: Int = 50, offset: Int = 0): Result<SpotifyPaging<SpotifyPlaylist>> = runCatching {
        val variables = buildJsonObject {
            putJsonArray("filters") { add("Playlists") }
            put("order", null as String?)
            put("textFilter", "")
            putJsonArray("features") {
                add("LIKED_SONGS")
                add("YOUR_EPISODES_V2")
                add("PRERELEASES")
                add("EVENTS")
            }
            put("limit", limit)
            put("offset", offset)
            put("flatten", true)
            putJsonArray("expandedFolders") {}
            put("folderUri", null as String?)
            put("includeFoldersWhenFlattening", false)
        }

        val libraryHash = SpotifyHashRegistry.getHash("libraryV3")
        val body = buildJsonObject {
            put("variables", variables)
            put("operationName", "libraryV3")
            put("extensions", buildJsonObject {
                put("persistedQuery", buildJsonObject {
                    put("version", 1)
                    put("sha256Hash", libraryHash)
                })
            })
        }

        val clientToken = getClientToken()
        val response = ktorClient.post(GQL_URL) {
            header("Authorization", "Bearer $accessToken")
            if (!clientToken.isNullOrBlank()) header("client-token", clientToken)
            setBody(TextContent(body.toString(), ContentType.Application.Json))
        }

        if (response.status != HttpStatusCode.OK) throw Exception("HTTP ${response.status.value}")

        val rawJsonText = response.bodyAsText()

        val root = json.parseToJsonElement(rawJsonText).jsonObject
        val libraryData = root.obj("data")?.obj("me")?.obj("libraryV3") ?: throw Exception("Invalid response")

        val rawItems = libraryData.arr("items").orEmpty()

        val playlists = rawItems.mapNotNull { itemElem ->
            val wrapper = itemElem.jsonObject.obj("item") ?: return@mapNotNull null
            val typeName = wrapper.str("__typename") ?: ""
            if (typeName == "LibraryPseudoPlaylistResponseWrapper") {
                val data = wrapper.obj("data") ?: return@mapNotNull null
                val playlistUri = wrapper.str("_uri") ?: data.str("uri") ?: return@mapNotNull null
                val playlistId = playlistUri.substringAfterLast(":")

                val images = data.obj("image")?.arr("sources")?.mapNotNull { src ->
                    val url = src.jsonObject.str("url") ?: return@mapNotNull null
                    SpotifyImage(
                        url = url,
                        height = src.jsonObject.int("height"),
                        width = src.jsonObject.int("width")
                    )
                } ?: emptyList()

                val count = data.int("count") ?: 0

                return@mapNotNull SpotifyPlaylist(
                    id = playlistId,
                    name = data.str("name") ?: "",
                    description = null,
                    images = images,
                    uri = playlistUri,
                    tracks = SpotifyPlaylistTracksRef(total = count)
                )
            }

            if (typeName != "PlaylistResponseWrapper" && !typeName.contains("Playlist", ignoreCase = true)) return@mapNotNull null

            val data = wrapper.obj("data") ?: return@mapNotNull null
            val playlistUri = wrapper.str("_uri") ?: wrapper.str("uri") ?: return@mapNotNull null
            val playlistId = playlistUri.substringAfterLast(":")

            val ownerData = data.obj("ownerV2")?.obj("data")
            val ownerId = ownerData?.str("uri")?.substringAfterLast(":") ?: ownerData?.str("id") ?: ""

            val images = data.obj("images")?.arr("items")?.flatMap { imageGroup ->
                imageGroup.jsonObject.arr("sources")?.mapNotNull { src ->
                    val url = src.jsonObject.str("url") ?: return@mapNotNull null
                    SpotifyImage(
                        url = url,
                        height = src.jsonObject.int("height"),
                        width = src.jsonObject.int("width")
                    )
                } ?: emptyList()
            } ?: emptyList()

            SpotifyPlaylist(
                id = playlistId,
                name = data.str("name") ?: "",
                description = data.str("description"),
                images = images,
                owner = SpotifyPlaylistOwner(
                    id = ownerId,
                    displayName = ownerData?.str("name"),
                    uri = ownerData?.str("uri")
                ),
                uri = playlistUri
            )
        }

        SpotifyPaging(
            items = playlists,
            total = libraryData.int("totalCount") ?: 0,
            limit = limit,
            offset = offset
        )
    }

    suspend fun searchTracksGql(
        accessToken: String,
        title: String,
        artist: String
    ): Result<List<SpotifyTrack>> = runCatching {

        // Dynamic persisted query hash from spotify-gql-registry
        val searchHash = SpotifyHashRegistry.getHash("searchTracks")
        val rawQuery = "track:$title artist:$artist"

        val variables = buildJsonObject {
            put("searchTerm", rawQuery)
            put("offset", 0)
            put("limit", 10) // Fetch up to 10 variations
            put("numberOfTopResults", 5)
            put("includeAudiobooks", false)
        }

        val body = buildJsonObject {
            put("variables", variables)
            put("operationName", "searchTracks")
            put("extensions", buildJsonObject {
                put("persistedQuery", buildJsonObject {
                    put("version", 1)
                    put("sha256Hash", searchHash)
                })
            })
        }

        val response = ktorClient.post(GQL_URL) {
            header("Authorization", "Bearer $accessToken")
            setBody(TextContent(body.toString(), ContentType.Application.Json))
        }

        if (response.status != HttpStatusCode.OK) throw Exception("GQL HTTP ${response.status.value}")

        val root = json.parseToJsonElement(response.bodyAsText()).jsonObject

        val trackItems = root.obj("data")
            ?.obj("searchV2")
            ?.obj("tracksV2")
            ?.arr("items")

        if (trackItems == null || trackItems.isEmpty()) return@runCatching emptyList()

        trackItems.mapNotNull { node ->
            val trackData = node.jsonObject.obj("item")?.obj("data") ?: return@mapNotNull null

            val rawUri = trackData.str("uri")
            val rawId = trackData.str("id")
            val trackId = rawUri?.substringAfterLast(":") ?: rawId ?: ""

            val trackDuration = trackData.obj("albumOfTrack")?.obj("tracks")?.arr("items")?.firstOrNull()
                ?.jsonObject?.obj("trackDuration")?.int("totalMilliseconds")
                ?: trackData.obj("trackDuration")?.int("totalMilliseconds")
                ?: 0

            SpotifyTrack(
                id = trackId,
                name = trackData.str("name") ?: title,
                durationMs = trackDuration,
                uri = rawUri ?: "spotify:track:$trackId"
            )
        }
    }

    private suspend fun getClientToken(): String? {
        val now = System.currentTimeMillis()
        cachedClientToken?.takeIf { cachedClientTokenExpiresAtMs > now + 60_000L }?.let { return it }

        return runCatching {
            val payload = """{"client_data":{"client_version":"1.2.52.442.g3a726a8b","client_id":"$WEB_PLAYER_CLIENT_ID","js_sdk_data":{"device_brand":"unknown","device_model":"unknown","os":"windows","os_version":"NT 10.0","device_id":"00000000000000000000000000000000","device_type":"computer"}}}"""
            val response = ktorClient.post(CLIENT_TOKEN_URL) {
                setBody(TextContent(payload, ContentType.Application.Json))
            }
            if (response.status != HttpStatusCode.OK) return@runCatching null
            val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val granted = root.obj("granted_token") ?: return@runCatching null
            val token = granted.str("token") ?: return@runCatching null
            val expiresIn = granted.int("expires_after_seconds")?.toLong() ?: 3600L
            cachedClientToken = token
            cachedClientTokenExpiresAtMs = now + expiresIn * 1000L
            token
        }.getOrNull()
    }

    suspend fun fetchPlaylistTracks(
        accessToken: String,
        playlistId: String,
        offset: Int = 0,
        limit: Int = 100
    ): Result<List<SpotifyTrack>> = runCatching {
        val isLiked = playlistId == "collection" || playlistId == "liked" || playlistId == "tracks"
        val clientToken = getClientToken()
        val output = ArrayList<SpotifyTrack>()
        var currentOffset = offset
        val pageSize = limit.coerceIn(1, 100)

        while (true) {
            val (items, total) = if (isLiked) {
                fetchLibraryTracksGql(accessToken, clientToken, currentOffset, pageSize)
            } else {
                fetchPlaylistTracksGql(accessToken, clientToken, playlistId, currentOffset, pageSize)
            }
            output.addAll(items)
            currentOffset += pageSize
            if (items.isEmpty() || total <= 0 || output.size >= total) break
        }
        output
    }

    private suspend fun fetchPlaylistTracksGql(
        accessToken: String,
        clientToken: String?,
        playlistId: String,
        offset: Int,
        limit: Int
    ): Pair<List<SpotifyTrack>, Int> {
        val playlistUri = if (playlistId.startsWith("spotify:")) playlistId else "spotify:playlist:$playlistId"
        val playlistHash = SpotifyHashRegistry.getHash("fetchPlaylist")
        val variables = buildJsonObject {
            put("uri", playlistUri)
            put("offset", offset)
            put("limit", limit)
            put("enableWatchFeedEntrypoint", false)
        }
        val body = buildJsonObject {
            put("variables", variables)
            put("operationName", "fetchPlaylist")
            put("extensions", buildJsonObject {
                put("persistedQuery", buildJsonObject {
                    put("version", 1)
                    put("sha256Hash", playlistHash)
                })
            })
        }

        val response = ktorClient.post(GQL_URL) {
            header("Authorization", "Bearer $accessToken")
            if (!clientToken.isNullOrBlank()) header("client-token", clientToken)
            setBody(TextContent(body.toString(), ContentType.Application.Json))
        }
        if (response.status != HttpStatusCode.OK) throw Exception("GQL HTTP ${response.status.value}")

        val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
        val content = root.obj("data")?.obj("playlistV2")?.obj("content")
            ?: throw Exception("Unexpected fetchPlaylist response: ${root.toString().take(200)}")
        val total = content.int("totalCount") ?: 0
        val items = content.arr("items").orEmpty().mapNotNull { itemElem ->
            val obj = itemElem.jsonObject
            val wrapper = obj.obj("itemV2") ?: obj.obj("track") ?: obj
            val trackObj = wrapper.obj("data") ?: wrapper
            parseGqlTrack(trackObj, wrapper)
        }
        return items to total
    }

    private suspend fun fetchLibraryTracksGql(
        accessToken: String,
        clientToken: String?,
        offset: Int,
        limit: Int
    ): Pair<List<SpotifyTrack>, Int> {
        val libraryTracksHash = SpotifyHashRegistry.getHash("fetchLibraryTracks")
        val variables = buildJsonObject {
            put("offset", offset)
            put("limit", limit)
        }
        val body = buildJsonObject {
            put("variables", variables)
            put("operationName", "fetchLibraryTracks")
            put("extensions", buildJsonObject {
                put("persistedQuery", buildJsonObject {
                    put("version", 1)
                    put("sha256Hash", libraryTracksHash)
                })
            })
        }

        val response = ktorClient.post(GQL_URL) {
            header("Authorization", "Bearer $accessToken")
            if (!clientToken.isNullOrBlank()) header("client-token", clientToken)
            setBody(TextContent(body.toString(), ContentType.Application.Json))
        }
        if (response.status != HttpStatusCode.OK) throw Exception("GQL HTTP ${response.status.value}")

        val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
        val tracks = root.obj("data")?.obj("me")?.obj("library")?.obj("tracks")
            ?: throw Exception("Unexpected fetchLibraryTracks response: ${root.toString().take(200)}")
        val total = tracks.int("totalCount") ?: 0
        val items = tracks.arr("items").orEmpty().mapNotNull { itemElem ->
            val obj = itemElem.jsonObject
            val wrapper = obj.obj("itemV2") ?: obj.obj("track") ?: obj
            val trackObj = wrapper.obj("data") ?: wrapper
            parseGqlTrack(trackObj, wrapper)
        }
        return items to total
    }

    private fun parseGqlTrack(trackObj: JsonObject, wrapper: JsonObject): SpotifyTrack? {
        val uri = trackObj.str("uri") ?: wrapper.str("_uri") ?: wrapper.str("uri") ?: return null
        val id = uri.substringAfterLast(":")
        val name = trackObj.str("name") ?: return null
        val durationMs = trackObj.obj("duration")?.int("totalMilliseconds")
            ?: trackObj.obj("trackDuration")?.int("totalMilliseconds")
            ?: 0

        val artists = trackObj.obj("artists")?.arr("items")?.mapNotNull { artistElem ->
            val artistObj = artistElem.jsonObject
            val artistName = artistObj.obj("profile")?.str("name") ?: return@mapNotNull null
            val artistUri = artistObj.str("uri")
            dev.jigen.providers.spotify.models.SpotifySimpleArtist(
                id = artistUri?.substringAfterLast(":"),
                name = artistName,
                uri = artistUri
            )
        }.orEmpty()

        val albumObj = trackObj.obj("albumOfTrack")
        val album = albumObj?.let { alb ->
            val albumUri = alb.str("uri")
            val albumImages = alb.obj("coverArt")?.arr("sources")?.mapNotNull { srcElem ->
                val src = srcElem.jsonObject
                val imgUrl = src.str("url") ?: return@mapNotNull null
                dev.jigen.providers.spotify.models.SpotifyImage(
                    url = imgUrl,
                    width = src.int("width"),
                    height = src.int("height")
                )
            }.orEmpty()
            dev.jigen.providers.spotify.models.SpotifySimpleAlbum(
                id = albumUri?.substringAfterLast(":") ?: "",
                name = alb.str("name") ?: "",
                images = albumImages,
                uri = albumUri
            )
        }

        return SpotifyTrack(
            id = id,
            name = name,
            artists = artists,
            album = album,
            durationMs = durationMs,
            uri = uri
        )
    }
}

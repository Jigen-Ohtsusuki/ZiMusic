package dev.jigen.zimusic.spotify

import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebStorage
import dev.jigen.providers.spotify.SpotifyApi
import dev.jigen.providers.spotify.SpotifyAuth
import dev.jigen.providers.spotify.SpotifyCanvasApi
import dev.jigen.providers.spotify.models.SpotifyCanvas
import dev.jigen.providers.spotify.models.SpotifyPlaylist
import dev.jigen.providers.spotify.models.SpotifyTrack
import dev.jigen.providers.spotify.models.SpotifyUser
import dev.jigen.zimusic.preferences.SpotifyPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

object SpotifyManager {
    private const val TAG = "SpotifyManager"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tokenMutex = Mutex()

    private val _isLoggedIn = MutableStateFlow(SpotifyPreferences.spDc.isNotBlank())
    val isLoggedIn: StateFlow<Boolean> = _isLoggedIn.asStateFlow()

    private val _currentUser = MutableStateFlow<SpotifyUser?>(
        if (SpotifyPreferences.userId.isNotBlank()) {
            SpotifyUser(
                id = SpotifyPreferences.userId,
                displayName = SpotifyPreferences.userName.ifBlank { null },
                images = if (SpotifyPreferences.userAvatar.isNotBlank()) {
                    listOf(dev.jigen.providers.spotify.models.SpotifyImage(url = SpotifyPreferences.userAvatar))
                } else emptyList()
            )
        } else null
    )
    val currentUser: StateFlow<SpotifyUser?> = _currentUser.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    // Sentinel object representing a negative (null) cache result
    private val EMPTY_CANVAS = SpotifyCanvas(trackUri = "", url = "")
    private val canvasCache = ConcurrentHashMap<String, SpotifyCanvas>()

    init {
        // If sp_dc exists, make sure token is valid or refreshed in background
        if (SpotifyPreferences.spDc.isNotBlank()) {
            scope.launch {
                getValidAccessToken()
            }
        }
    }

    suspend fun getValidAccessToken(): String? = tokenMutex.withLock {
        val spDc = SpotifyPreferences.spDc
        if (spDc.isBlank()) return null

        val now = System.currentTimeMillis()
        val currentToken = SpotifyPreferences.accessToken
        val expiration = SpotifyPreferences.tokenExpiration

        // Reuse existing token if still valid for at least 5 minutes
        if (currentToken.isNotBlank() && expiration > now + 300_000L) {
            return currentToken
        }

        try {
            val tokenResult = SpotifyAuth.fetchAccessToken(spDc, SpotifyPreferences.spKey)
            val token = tokenResult.getOrThrow()

            SpotifyPreferences.accessToken = token.accessToken
            SpotifyPreferences.tokenExpiration = token.accessTokenExpirationTimestampMs

            _isLoggedIn.value = true

            // Fetch user info if missing
            if (_currentUser.value == null) {
                val userResult = SpotifyAuth.fetchCurrentUser(token.accessToken, spDc)
                userResult.getOrNull()?.let { user ->
                    SpotifyPreferences.userId = user.id
                    SpotifyPreferences.userName = user.displayName.orEmpty()
                    SpotifyPreferences.userAvatar = user.images.firstOrNull()?.url.orEmpty()
                    _currentUser.value = user
                }
            }

            return token.accessToken
        } catch (e: Exception) {
            Log.e(TAG, "Failed to refresh Spotify access token", e)
            if (e.message?.contains("expired", ignoreCase = true) == true ||
                e.message?.contains("401") == true
            ) {
                logout()
            }
            return null
        }
    }

    suspend fun loginWithSpDc(spDc: String, spKey: String = ""): Result<SpotifyUser> {
        _isLoading.value = true
        return try {
            val tokenResult = SpotifyAuth.fetchAccessToken(spDc, spKey)
            val token = tokenResult.getOrThrow()

            SpotifyPreferences.spDc = spDc
            SpotifyPreferences.spKey = spKey
            SpotifyPreferences.accessToken = token.accessToken
            SpotifyPreferences.tokenExpiration = token.accessTokenExpirationTimestampMs
            _isLoggedIn.value = true

            val userResult = SpotifyAuth.fetchCurrentUser(token.accessToken, spDc)
            val user = userResult.getOrNull() ?: SpotifyUser(
                id = "spotify_user",
                displayName = "Spotify User"
            )

            SpotifyPreferences.userId = user.id
            SpotifyPreferences.userName = user.displayName.orEmpty()
            SpotifyPreferences.userAvatar = user.images.firstOrNull()?.url.orEmpty()
            _currentUser.value = user

            Result.success(user)
        } catch (e: Throwable) {
            Log.e(TAG, "Spotify login failed", e)
            Result.failure(e)
        } finally {
            _isLoading.value = false
        }
    }

    fun logout() {
        SpotifyPreferences.spDc = ""
        SpotifyPreferences.spKey = ""
        SpotifyPreferences.accessToken = ""
        SpotifyPreferences.tokenExpiration = 0L
        SpotifyPreferences.userId = ""
        SpotifyPreferences.userName = ""
        SpotifyPreferences.userAvatar = ""
        _currentUser.value = null
        _isLoggedIn.value = false
        canvasCache.clear()

        runCatching {
            val cookieManager = CookieManager.getInstance()
            cookieManager.removeAllCookies(null)
            cookieManager.flush()
            WebStorage.getInstance().deleteAllData()
        }
    }

    suspend fun fetchPlaylists(): Result<List<SpotifyPlaylist>> {
        val token = getValidAccessToken() ?: return Result.failure(Exception("Not logged into Spotify"))
        val result = SpotifyApi.fetchPlaylists(token, limit = 50)
        return result.map { it.items }
    }

    suspend fun fetchPlaylistTracks(playlistId: String): Result<List<SpotifyTrack>> {
        val token = getValidAccessToken() ?: return Result.failure(Exception("Not logged into Spotify"))
        return SpotifyApi.fetchPlaylistTracks(token, playlistId, limit = 100)
    }

    suspend fun fetchCanvasForSong(title: String, artist: String): SpotifyCanvas? = withContext(Dispatchers.IO) {
        if (!SpotifyPreferences.enableCanvas) return@withContext null
        if (title.isBlank()) return@withContext null

        val cacheKey = "$title - $artist".lowercase().trim()
        val cached = canvasCache[cacheKey]
        if (cached != null) {
            return@withContext if (cached === EMPTY_CANVAS) null else cached
        }

        val token = getValidAccessToken() ?: return@withContext null

        try {
            val searchResult = SpotifyApi.searchTracksGql(token, title, artist)
            val tracks = searchResult.getOrNull().orEmpty()
            val bestTrack = tracks.firstOrNull()

            val canvas = if (bestTrack?.uri != null) {
                val canvasResult = SpotifyCanvasApi.fetchCanvas(token, bestTrack.uri!!)
                canvasResult.getOrNull()
            } else null

            canvasCache[cacheKey] = canvas ?: EMPTY_CANVAS
            canvas
        } catch (e: Exception) {
            Log.d(TAG, "Failed to resolve Canvas for $title - $artist: ${e.message}")
            canvasCache[cacheKey] = EMPTY_CANVAS
            null
        }
    }
}

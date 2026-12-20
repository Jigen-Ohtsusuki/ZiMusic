package dev.jigen.zimusic.ui.screens.settings

import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.jigen.core.ui.LocalAppearance
import dev.jigen.providers.spotify.models.SpotifyPlaylist
import dev.jigen.zimusic.R
import dev.jigen.zimusic.features.import.ImportStatus
import dev.jigen.zimusic.features.import.PlaylistImporter
import dev.jigen.zimusic.features.import.SongImportInfo
import dev.jigen.zimusic.preferences.SpotifyPreferences
import dev.jigen.zimusic.spotify.SpotifyManager
import dev.jigen.zimusic.ui.components.themed.DefaultDialog
import dev.jigen.zimusic.ui.components.themed.DialogTextButton
import dev.jigen.zimusic.ui.screens.spotifyLoginRoute
import dev.jigen.zimusic.utils.semiBold
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SpotifySettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val (colorPalette, typography) = LocalAppearance.current

    val isLoggedIn by SpotifyManager.isLoggedIn.collectAsState()
    val currentUser by SpotifyManager.currentUser.collectAsState()
    var enableCanvas by remember { mutableStateOf(SpotifyPreferences.enableCanvas) }

    // Playlist picker dialog state
    var showPlaylistDialog by remember { mutableStateOf(false) }
    var isLoadingPlaylists by remember { mutableStateOf(false) }
    var playlists by remember { mutableStateOf<List<SpotifyPlaylist>>(emptyList()) }

    // Import progress dialog state
    var showImportDialog by remember { mutableStateOf(false) }
    var importStatus by remember { mutableStateOf<ImportStatus>(ImportStatus.Idle) }

    // Playlist preview dialog state
    var previewPlaylist by remember { mutableStateOf<SpotifyPlaylist?>(null) }
    var previewTracks by remember { mutableStateOf<List<dev.jigen.providers.spotify.models.SpotifyTrack>>(emptyList()) }
    var isLoadingPreviewTracks by remember { mutableStateOf(false) }
    var previewError by remember { mutableStateOf<String?>(null) }

    val currentPreviewPlaylist = previewPlaylist
    if (currentPreviewPlaylist != null) {
        DefaultDialog(
            onDismiss = { previewPlaylist = null }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val playlistImageUrl = currentPreviewPlaylist.images.firstOrNull()?.url
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(colorPalette.background2),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(R.drawable.playlist),
                        contentDescription = null,
                        tint = colorPalette.textSecondary,
                        modifier = Modifier.size(22.dp)
                    )
                    if (!playlistImageUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = playlistImageUrl,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = currentPreviewPlaylist.name,
                        style = typography.m.semiBold,
                        color = colorPalette.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!isLoadingPreviewTracks && previewError == null) {
                        Text(
                            text = "${previewTracks.size} tracks",
                            style = typography.xs,
                            color = colorPalette.textSecondary
                        )
                    }
                }
            }

            when {
                isLoadingPreviewTracks -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(120.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                }
                previewError != null -> {
                    Text(
                        text = previewError ?: "",
                        style = typography.s,
                        color = colorPalette.textSecondary,
                        modifier = Modifier.padding(vertical = 16.dp)
                    )
                }
                previewTracks.isEmpty() -> {
                    Text(
                        text = "No tracks found in playlist",
                        style = typography.s,
                        color = colorPalette.textSecondary,
                        modifier = Modifier.padding(vertical = 16.dp)
                    )
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 350.dp)
                    ) {
                        items(previewTracks) { track ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val trackImageUrl = track.album?.images?.firstOrNull()?.url
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(colorPalette.background2),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.musical_notes),
                                        contentDescription = null,
                                        tint = colorPalette.textSecondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    if (!trackImageUrl.isNullOrBlank()) {
                                        AsyncImage(
                                            model = trackImageUrl,
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = track.name,
                                        style = typography.s.semiBold,
                                        color = colorPalette.text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val artistNames = track.artists.joinToString { it.name }
                                    if (artistNames.isNotBlank()) {
                                        Text(
                                            text = artistNames,
                                            style = typography.xs,
                                            color = colorPalette.textSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                horizontalArrangement = Arrangement.End
            ) {
                DialogTextButton(
                    text = "Back",
                    onClick = {
                        previewPlaylist = null
                        showPlaylistDialog = true
                    }
                )
                if (!isLoadingPreviewTracks && previewTracks.isNotEmpty()) {
                    DialogTextButton(
                        text = "Import",
                        onClick = {
                            val tracksToImport = previewTracks
                            val playlistName = currentPreviewPlaylist.name
                            previewPlaylist = null
                            showImportDialog = true
                            importStatus = ImportStatus.Idle

                            scope.launch {
                                val songImportList = tracksToImport.map { track ->
                                    SongImportInfo(
                                        title = track.name,
                                        artist = track.artists.joinToString { it.name },
                                        album = track.album?.name,
                                        artists = track.artists.map { it.name },
                                        durationMs = track.durationMs.takeIf { it > 0 }?.toLong(),
                                        explicit = track.explicit,
                                        isrc = track.isrc
                                    )
                                }

                                val importer = PlaylistImporter()
                                importer.import(
                                    songList = songImportList,
                                    playlistName = playlistName,
                                    unknownErrorMessage = "Unknown error importing playlist",
                                    onProgressUpdate = { status ->
                                        importStatus = status
                                    }
                                )
                            }
                        }
                    )
                }
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        SettingsEntry(
            title = if (isLoggedIn) "Disconnect Spotify" else "Connect Spotify",
            text = if (isLoggedIn) {
                "Connected as ${currentUser?.displayName ?: "User"}"
            } else {
                "Sign in to import playlists and enable Canvas"
            },
            onClick = {
                if (isLoggedIn) {
                    SpotifyManager.logout()
                    Toast.makeText(context, "Logged out of Spotify", Toast.LENGTH_SHORT).show()
                } else {
                    spotifyLoginRoute.global()
                }
            }
        )

        if (isLoggedIn) {
            SwitchSettingsEntry(
                title = "Spotify Canvas",
                text = "Show animated vertical video loops on the player screen",
                isChecked = enableCanvas,
                onCheckedChange = {
                    enableCanvas = it
                    SpotifyPreferences.enableCanvas = it
                }
            )

            SettingsEntry(
                title = "Import Spotify Playlists",
                text = "Import your playlists and liked songs to ZiMusic",
                onClick = {
                    showPlaylistDialog = true
                    isLoadingPlaylists = true
                    scope.launch {
                        val result = SpotifyManager.fetchPlaylists()
                        withContext(Dispatchers.Main) {
                            isLoadingPlaylists = false
                            if (result.isSuccess) {
                                playlists = result.getOrNull().orEmpty()
                            } else {
                                Toast.makeText(
                                    context,
                                    "Failed to load playlists: ${result.exceptionOrNull()?.message}",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }
            )
        }
    }

    // Dialog to select a playlist to import
    if (showPlaylistDialog) {
        DefaultDialog(
            onDismiss = { showPlaylistDialog = false }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp)
            ) {
                Text(
                    text = "Select Playlist to Import",
                    style = typography.m.semiBold,
                    color = colorPalette.text
                )

                Spacer(modifier = Modifier.height(16.dp))

                if (isLoadingPlaylists) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = colorPalette.accent)
                    }
                } else if (playlists.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(120.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "No playlists found",
                            style = typography.s,
                            color = colorPalette.textSecondary
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 350.dp)
                    ) {
                        items(playlists) { playlist ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        showPlaylistDialog = false
                                        previewPlaylist = playlist
                                        previewTracks = emptyList()
                                        previewError = null
                                        isLoadingPreviewTracks = true

                                        scope.launch {
                                            val tracksResult = SpotifyManager.fetchPlaylistTracks(playlist.id)
                                            withContext(Dispatchers.Main) {
                                                isLoadingPreviewTracks = false
                                                if (tracksResult.isFailure) {
                                                    val err = tracksResult.exceptionOrNull()?.message ?: "Unknown error"
                                                    previewError = "Failed to load tracks: $err"
                                                } else {
                                                    previewTracks = tracksResult.getOrNull().orEmpty()
                                                }
                                            }
                                        }
                                    }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val imageUrl = playlist.images.firstOrNull()?.url
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(colorPalette.background2),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.playlist),
                                        contentDescription = null,
                                        tint = colorPalette.textSecondary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                    if (!imageUrl.isNullOrBlank()) {
                                        AsyncImage(
                                            model = imageUrl,
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(12.dp))

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = playlist.name,
                                        style = typography.s.semiBold,
                                        color = colorPalette.text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val trackCount = playlist.tracks?.total ?: 0
                                    val subtitle = when {
                                        trackCount > 0 -> "$trackCount tracks"
                                        !playlist.owner?.displayName.isNullOrBlank() -> "by ${playlist.owner?.displayName}"
                                        else -> null
                                    }
                                    if (subtitle != null) {
                                        Text(
                                            text = subtitle,
                                            style = typography.xs,
                                            color = colorPalette.textSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                Box(modifier = Modifier.fillMaxWidth()) {
                    DialogTextButton(
                        text = "Cancel",
                        onClick = { showPlaylistDialog = false },
                        modifier = Modifier.align(Alignment.CenterEnd)
                    )
                }
            }
        }
    }

    // Import Progress Dialog
    if (showImportDialog) {
        DefaultDialog(
            onDismiss = {
                if (importStatus !is ImportStatus.InProgress) {
                    showImportDialog = false
                }
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp)
            ) {
                val title = when (importStatus) {
                    is ImportStatus.InProgress -> "Importing Playlist..."
                    is ImportStatus.Complete -> "Import Complete!"
                    is ImportStatus.Error -> "Import Failed"
                    is ImportStatus.Idle -> "Preparing Import..."
                }
                Text(text = title, style = typography.m.semiBold, color = colorPalette.text)
                Spacer(modifier = Modifier.height(16.dp))

                when (val status = importStatus) {
                    is ImportStatus.InProgress -> {
                        val progress by animateFloatAsState(
                            targetValue = if (status.total > 0) status.processed.toFloat() / status.total else 0f,
                            label = "SpotifyImportProgress"
                        )
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                            color = colorPalette.accent,
                            trackColor = colorPalette.accent.copy(alpha = 0.3f)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "${status.processed} of ${status.total} processed",
                            style = typography.s,
                            color = colorPalette.textSecondary
                        )
                    }
                    is ImportStatus.Complete -> {
                        Text(
                            text = "Imported ${status.imported} of ${status.total} tracks into ZiMusic.",
                            style = typography.s,
                            color = colorPalette.text
                        )
                    }
                    is ImportStatus.Error -> {
                        Text(text = status.message, color = colorPalette.red, style = typography.s)
                    }
                    is ImportStatus.Idle -> {
                        CircularProgressIndicator(color = colorPalette.accent)
                    }
                }

                if (importStatus !is ImportStatus.InProgress) {
                    Spacer(modifier = Modifier.height(24.dp))
                    Box(modifier = Modifier.fillMaxWidth()) {
                        DialogTextButton(
                            text = "Done",
                            onClick = { showImportDialog = false },
                            modifier = Modifier.align(Alignment.CenterEnd)
                        )
                    }
                }
            }
        }
    }
}

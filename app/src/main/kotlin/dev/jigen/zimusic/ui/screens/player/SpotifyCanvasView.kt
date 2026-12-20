package dev.jigen.zimusic.ui.screens.player

import android.graphics.Matrix
import android.view.TextureView
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer

@OptIn(UnstableApi::class)
@Composable
fun SpotifyCanvasView(
    canvasUrl: String,
    modifier: Modifier = Modifier,
    isPlaying: Boolean = true,
) {
    val context = LocalContext.current

    val exoPlayer = remember {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_ONE
            volume = 0f // Canvas video should always be muted
        }
    }

    LaunchedEffect(canvasUrl) {
        if (canvasUrl.isNotBlank()) {
            exoPlayer.setMediaItem(MediaItem.fromUri(canvasUrl))
            exoPlayer.prepare()
            if (isPlaying) {
                exoPlayer.play()
            }
        }
    }

    LaunchedEffect(isPlaying) {
        if (isPlaying) {
            exoPlayer.play()
        } else {
            exoPlayer.pause()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            exoPlayer.release()
        }
    }

    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                exoPlayer.setVideoTextureView(this)

                fun adjustAspectRatio(videoWidth: Int, videoHeight: Int) {
                    if (videoWidth <= 0 || videoHeight <= 0 || width <= 0 || height <= 0) return
                    val viewWidth = width.toFloat()
                    val viewHeight = height.toFloat()
                    val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
                    val viewAspect = viewWidth / viewHeight

                    val scaleX: Float
                    val scaleY: Float
                    if (viewAspect > videoAspect) {
                        scaleX = 1f
                        scaleY = (viewWidth / videoAspect) / viewHeight
                    } else {
                        scaleX = (viewHeight * videoAspect) / viewWidth
                        scaleY = 1f
                    }

                    val matrix = Matrix()
                    matrix.setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f)
                    setTransform(matrix)
                }

                addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    adjustAspectRatio(exoPlayer.videoSize.width, exoPlayer.videoSize.height)
                }

                exoPlayer.addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        adjustAspectRatio(videoSize.width, videoSize.height)
                    }
                })
            }
        },
        modifier = modifier
    )
}

package dev.jigen.providers.spotify.models

import kotlinx.serialization.Serializable

@Serializable
data class SpotifyCanvas(
    val trackUri: String,
    val url: String,
    val durationMs: Int = 0,
    val type: CanvasType = CanvasType.VIDEO,
)

enum class CanvasType { VIDEO, IMAGE, NONE }

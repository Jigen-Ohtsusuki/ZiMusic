package dev.jigen.zimusic.preferences

import dev.jigen.zimusic.GlobalPreferencesHolder

object SpotifyPreferences : GlobalPreferencesHolder() {
    val enableCanvasProperty = boolean(true)
    var enableCanvas by enableCanvasProperty

    val spDcProperty = string("")
    var spDc by spDcProperty

    val spKeyProperty = string("")
    var spKey by spKeyProperty

    val accessTokenProperty = string("")
    var accessToken by accessTokenProperty

    val tokenExpirationProperty = long(0L)
    var tokenExpiration by tokenExpirationProperty

    val userIdProperty = string("")
    var userId by userIdProperty

    val userNameProperty = string("")
    var userName by userNameProperty

    val userAvatarProperty = string("")
    var userAvatar by userAvatarProperty
}

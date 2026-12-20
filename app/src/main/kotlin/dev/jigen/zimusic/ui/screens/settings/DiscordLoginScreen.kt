package dev.jigen.zimusic.ui.screens.settings

import android.annotation.SuppressLint
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.jigen.compose.routing.LocalRouteHandler
import dev.jigen.core.ui.LocalAppearance
import dev.jigen.zimusic.LocalPlayerAwareWindowInsets
import dev.jigen.zimusic.R
import dev.jigen.zimusic.discord.DiscordLog
import dev.jigen.zimusic.discord.DiscordTokenStore
import dev.jigen.zimusic.ui.components.themed.HeaderIconButton
import dev.jigen.zimusic.ui.screens.Route
import dev.jigen.zimusic.utils.semiBold
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val JS_SNIPPET =
    "javascript:(function()%7Bvar%20i%3Ddocument.createElement('iframe')%3Bdocument.body.appendChild(i)%3Balert(i.contentWindow.localStorage.token.slice(1,-1))%7D)()"

private const val MOTOROLA = "motorola"
private const val SAMSUNG_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; SM-S921U; Build/UP1A.231005.007) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0.0.0 Mobile Safari/537.36"

@SuppressLint("SetJavaScriptEnabled")
@Route
@Composable
fun DiscordLoginScreen() {
    val scope = rememberCoroutineScope()
    val routeHandler = LocalRouteHandler.current
    val (colorPalette, typography) = LocalAppearance.current
    var loadProgress by remember { mutableIntStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colorPalette.background0)
            .windowInsetsPadding(LocalPlayerAwareWindowInsets.current)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HeaderIconButton(
                icon = R.drawable.chevron_back,
                color = colorPalette.text,
                onClick = { routeHandler?.pop?.invoke() }
            )
            Text(
                text = stringResource(R.string.discord_integration),
                style = typography.m.semiBold,
                color = colorPalette.text
            )
        }

        if (loadProgress in 1..99) {
            LinearProgressIndicator(
                progress = { loadProgress / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
                color = colorPalette.accent,
                trackColor = colorPalette.background2
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 8.dp)
                .padding(bottom = 8.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(colorPalette.background1)
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    WebView(context).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        setBackgroundColor(colorPalette.background0.toArgb())

                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true

                        // Fix for Motorola devices - UA parsing issue breaks Discord login
                        if (Build.MANUFACTURER.equals(MOTOROLA, ignoreCase = true)) {
                            settings.userAgentString = SAMSUNG_USER_AGENT
                        }

                        val bg0Hex = String.format("#%06X", 0xFFFFFF and colorPalette.background0.toArgb())
                        val bg1Hex = String.format("#%06X", 0xFFFFFF and colorPalette.background1.toArgb())
                        val bg2Hex = String.format("#%06X", 0xFFFFFF and colorPalette.background2.toArgb())
                        val accentHex = String.format("#%06X", 0xFFFFFF and colorPalette.accent.toArgb())
                        val onAccentHex = String.format("#%06X", 0xFFFFFF and colorPalette.onAccent.toArgb())
                        val textHex = String.format("#%06X", 0xFFFFFF and colorPalette.text.toArgb())

                        val themeCss = """
                            html, body, #app-mount {
                                background: $bg0Hex !important;
                                background-color: $bg0Hex !important;
                                color: $textHex !important;
                            }
                            [class*="authBox"] {
                                background-color: $bg1Hex !important;
                                border-radius: 20px !important;
                                box-shadow: none !important;
                            }
                            input {
                                background-color: $bg2Hex !important;
                                color: $textHex !important;
                                border-radius: 12px !important;
                            }
                            button[type="submit"] {
                                background-color: $accentHex !important;
                                color: $onAccentHex !important;
                                border-radius: 999px !important;
                            }
                        """.trimIndent()
                        val injectThemeJs = """
                            (function() {
                                var id = 'zimusic-theme';
                                var style = document.getElementById(id);
                                if (!style) {
                                    style = document.createElement('style');
                                    style.id = id;
                                    (document.head || document.documentElement).appendChild(style);
                                }
                                style.textContent = ${org.json.JSONObject.quote(themeCss)};
                            })();
                        """.trimIndent()

                        webViewClient = object : WebViewClient() {
                            override fun onPageCommitVisible(view: WebView, url: String) {
                                super.onPageCommitVisible(view, url)
                                if (url.contains("discord.com")) {
                                    view.evaluateJavascript(injectThemeJs, null)
                                }
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                super.onPageFinished(view, url)
                                if (url.contains("discord.com")) {
                                    view.evaluateJavascript(injectThemeJs, null)
                                }
                            }

                            @Deprecated("Deprecated in Java")
                            override fun shouldOverrideUrlLoading(
                                view: WebView,
                                url: String,
                            ): Boolean {
                                if (url.endsWith("/app")) {
                                    view.stopLoading()
                                    view.loadUrl(JS_SNIPPET)
                                    view.visibility = View.GONE
                                }
                                return false
                            }
                        }

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                loadProgress = newProgress
                            }

                            override fun onJsAlert(
                                view: WebView,
                                url: String,
                                message: String,
                                result: JsResult
                            ): Boolean {
                                DiscordLog.d("DiscordLogin", "Discord Token received")
                                if (message.isNotBlank() && message != "null" && message != "undefined") {
                                    DiscordTokenStore.storeAccessToken(message)
                                    dev.jigen.zimusic.discord.DiscordRpcManager.reconnectWithToken(message)
                                    scope.launch(Dispatchers.Main) {
                                        routeHandler?.pop?.invoke()
                                    }
                                }
                                view.visibility = View.GONE
                                result.confirm()
                                return true
                            }
                        }

                        loadUrl("https://discord.com/login")
                    }
                }
            )
        }
    }
}


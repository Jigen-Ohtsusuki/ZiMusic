package dev.jigen.zimusic.ui.screens.settings

import android.annotation.SuppressLint
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.jigen.compose.routing.LocalRouteHandler
import dev.jigen.core.ui.LocalAppearance
import dev.jigen.providers.spotify.SpotifyAuth
import dev.jigen.zimusic.LocalPlayerAwareWindowInsets
import dev.jigen.zimusic.R
import dev.jigen.zimusic.spotify.SpotifyManager
import dev.jigen.zimusic.ui.components.themed.HeaderIconButton
import dev.jigen.zimusic.ui.screens.Route
import dev.jigen.zimusic.utils.semiBold
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@SuppressLint("SetJavaScriptEnabled")
@Route
@Composable
fun SpotifyLoginScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val routeHandler = LocalRouteHandler.current
    val (colorPalette, typography) = LocalAppearance.current

    var isLoggingIn by remember { mutableStateOf(false) }
    var isAutoSubmitting by remember { mutableStateOf(false) }
    var loadProgress by remember { mutableIntStateOf(0) }
    val tempPasswordHolder = remember { arrayOfNulls<String>(1) }

    LaunchedEffect(isAutoSubmitting, isLoggingIn) {
        if (isAutoSubmitting && !isLoggingIn) {
            kotlinx.coroutines.delay(10_000L)
            isAutoSubmitting = false
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            tempPasswordHolder[0] = null
        }
    }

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
                text = "Connect Spotify",
                style = typography.m.semiBold,
                color = colorPalette.text
            )
        }

        if (loadProgress in 1..99 && !isLoggingIn && !isAutoSubmitting) {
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
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        setBackgroundColor(colorPalette.background0.toArgb())

                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.userAgentString =
                            "Mozilla/5.0 (Linux; Android 14; SM-S921U; Build/UP1A.231005.007) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0.0.0 Mobile Safari/537.36"

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                loadProgress = newProgress
                            }
                        }

                        val bg0Hex = String.format("#%06X", 0xFFFFFF and colorPalette.background0.toArgb())
                        val bg1Hex = String.format("#%06X", 0xFFFFFF and colorPalette.background1.toArgb())
                        val bg2Hex = String.format("#%06X", 0xFFFFFF and colorPalette.background2.toArgb())
                        val accentHex = String.format("#%06X", 0xFFFFFF and colorPalette.accent.toArgb())
                        val onAccentHex = String.format("#%06X", 0xFFFFFF and colorPalette.onAccent.toArgb())
                        val textHex = String.format("#%06X", 0xFFFFFF and colorPalette.text.toArgb())
                        val textSecHex = String.format("#%06X", 0xFFFFFF and colorPalette.textSecondary.toArgb())

                        val themeCss = """
                            :root, .encore-dark-theme, .encore-layout-themes {
                                --background-base: $bg0Hex !important;
                                --background-elevated-base: $bg1Hex !important;
                                --background-highlight: $bg2Hex !important;
                                --background-press: $bg2Hex !important;
                                --text-base: $textHex !important;
                                --text-subdued: $textSecHex !important;
                                --essential-bright-accent: $accentHex !important;
                                --background-bright-accent: $accentHex !important;
                            }
                            .encore-bright-accent-set {
                                --background-base: $accentHex !important;
                                --background-highlight: $accentHex !important;
                                --text-base: $onAccentHex !important;
                            }
                            html, body, #__next {
                                background: $bg0Hex !important;
                                background-color: $bg0Hex !important;
                                color: $textHex !important;
                            }
                            [data-testid="login-container"] {
                                background-color: $bg1Hex !important;
                                border-radius: 20px !important;
                            }
                            input, [data-testid="login-username"] {
                                background-color: $bg2Hex !important;
                                color: $textHex !important;
                                border-radius: 12px !important;
                                box-shadow: inset 0 0 0 1px rgba(255,255,255,0.12) !important;
                            }
                            button[data-testid="login-button"],
                            button[data-testid="login-button"] > span {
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

                                if (!window.__ziSpotifySmartLogin) {
                                    window.__ziSpotifySmartLogin = true;
                                    window.__ziDidAutofill = sessionStorage.getItem('__ziDidAutofill') === '1';
                                    window.__ziClickedContinue = false;
                                    window.__ziClickedPassword = false;
                                    window.__ziSubmittedPwd = false;

                                    var setAutofill = function() {
                                        window.__ziDidAutofill = true;
                                        try { sessionStorage.setItem('__ziDidAutofill', '1'); } catch (e) {}
                                    };

                                    var setReactInputValue = function(input, val) {
                                        var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                                        setter.call(input, val);
                                        input.dispatchEvent(new Event('input', { bubbles: true }));
                                        input.dispatchEvent(new Event('change', { bubbles: true }));
                                    };

                                    var injectHiddenPasswordForAutofill = function() {
                                        if (window.__ziDidAutofill) return;
                                        var emailEl = document.querySelector('input[data-testid="login-username"], input#login-username');
                                        if (!emailEl) return;
                                        var realPwd = document.querySelector('input[type="password"]:not(#zi-hidden-pwd)');
                                        if (realPwd) return;
                                        if (document.getElementById('zi-hidden-pwd')) return;

                                        var hiddenPwd = document.createElement('input');
                                        hiddenPwd.id = 'zi-hidden-pwd';
                                        hiddenPwd.type = 'password';
                                        hiddenPwd.name = 'password';
                                        hiddenPwd.autocomplete = 'current-password';
                                        hiddenPwd.tabIndex = -1;
                                        hiddenPwd.setAttribute('aria-hidden', 'true');
                                        hiddenPwd.style.cssText = 'position:fixed;left:-9999px;top:0;width:1px;height:1px;opacity:0.01;border:0;padding:0;pointer-events:none;';
                                        (emailEl.form || emailEl.parentElement || document.body).appendChild(hiddenPwd);
                                    };

                                    var captureHiddenPassword = function() {
                                        var hiddenPwd = document.getElementById('zi-hidden-pwd');
                                        if (hiddenPwd && hiddenPwd.value && hiddenPwd.value.length > 0) {
                                            if (window.ZiAutofill) {
                                                window.ZiAutofill.saveTempPassword(hiddenPwd.value);
                                                window.ZiAutofill.onAutoLoginStarted();
                                            }
                                            hiddenPwd.value = '';
                                            hiddenPwd.remove();
                                            setAutofill();
                                            return true;
                                        }
                                        return false;
                                    };

                                    var clickContinueIfReady = function() {
                                        captureHiddenPassword();
                                        if (!window.__ziDidAutofill) return;

                                        var pwdInput = document.querySelector('input[type="password"]:not(#zi-hidden-pwd)');
                                        if (pwdInput) {
                                            if (pwdInput.value && pwdInput.value.length > 0 && !window.__ziSubmittedPwd) {
                                                var loginBtn = document.querySelector('button[data-testid="login-button"]');
                                                if (loginBtn) {
                                                    window.__ziSubmittedPwd = true;
                                                    setTimeout(function() { loginBtn.click(); }, 50);
                                                }
                                            }
                                            return;
                                        }
                                        var emailEl = document.querySelector('input[data-testid="login-username"], input#login-username');
                                        if (emailEl && emailEl.value && emailEl.value.length > 3 && !window.__ziClickedContinue) {
                                            var contBtn = document.querySelector('button[data-testid="login-button"]');
                                            if (contBtn) {
                                                window.__ziClickedContinue = true;
                                                setTimeout(function() {
                                                    captureHiddenPassword();
                                                    contBtn.click();
                                                }, 50);
                                            }
                                        }
                                    };

                                    var markIfAutofill = function(el) {
                                        if (!el) return;
                                        try {
                                            if (el.matches(':-webkit-autofill') || el.matches(':autofill')) {
                                                setAutofill();
                                            }
                                        } catch (e) {}
                                    };

                                    document.addEventListener('input', function(e) {
                                        var target = e.target;
                                        if (!target || target.tagName !== 'INPUT') return;
                                        if (target.id === 'zi-hidden-pwd' && target.value.length > 0) {
                                            captureHiddenPassword();
                                        }
                                        if (target.type === 'password' && target.id !== 'zi-hidden-pwd' && target.value.length > 0) {
                                            if (!e.inputType || e.inputType === 'insertReplacementText') {
                                                setAutofill();
                                            }
                                        }
                                        if ((target.type === 'email' || target.type === 'text') && (!e.inputType || e.inputType === 'insertReplacementText')) {
                                            if (target.value.length > 3) setAutofill();
                                        }
                                        markIfAutofill(target);
                                        clickContinueIfReady();
                                    }, true);

                                    document.addEventListener('animationstart', function(e) {
                                        if (e.target && e.target.tagName === 'INPUT') {
                                            markIfAutofill(e.target);
                                            clickContinueIfReady();
                                        }
                                    }, true);

                                    var trySwitchToPassword = function() {
                                        injectHiddenPasswordForAutofill();
                                        if (!window.__ziDidAutofill) return;
                                        var emailEl = document.querySelector('input[data-testid="login-username"], input#login-username');
                                        markIfAutofill(emailEl);

                                        var pwdInput = document.querySelector('input[type="password"]:not(#zi-hidden-pwd)');
                                        if (pwdInput) {
                                            if (!window.__ziSubmittedPwd && window.ZiAutofill) {
                                                var savedPwd = window.ZiAutofill.consumeTempPassword();
                                                if (savedPwd && savedPwd.length > 0) {
                                                    window.__ziSubmittedPwd = true;
                                                    setReactInputValue(pwdInput, savedPwd);
                                                    savedPwd = null;
                                                    var loginBtn = document.querySelector('button[data-testid="login-button"]');
                                                    if (loginBtn) {
                                                        setTimeout(function() { loginBtn.click(); }, 50);
                                                    }
                                                    return;
                                                }
                                            }
                                            if (!window.__ziFocusedPwd) {
                                                window.__ziFocusedPwd = true;
                                                setTimeout(function() { pwdInput.focus(); }, 40);
                                            }
                                            return;
                                        }

                                        if (window.__ziClickedPassword) return;
                                        var buttons = document.querySelectorAll('button, a');
                                        for (var i = 0; i < buttons.length; i++) {
                                            var txt = (buttons[i].textContent || '').trim();
                                            var tid = buttons[i].getAttribute('data-testid') || '';
                                            if (/log in with a password|use password/i.test(txt) || /password/i.test(tid)) {
                                                window.__ziClickedPassword = true;
                                                buttons[i].click();
                                                break;
                                            }
                                        }
                                    };

                                    var observer = new MutationObserver(function() {
                                        trySwitchToPassword();
                                    });
                                    observer.observe(document.documentElement, { childList: true, subtree: true });
                                    trySwitchToPassword();
                                }
                            })();
                        """.trimIndent()

                        addJavascriptInterface(
                            object {
                                @JavascriptInterface
                                fun saveTempPassword(pwd: String) {
                                    tempPasswordHolder[0] = pwd
                                }

                                @JavascriptInterface
                                fun consumeTempPassword(): String {
                                    val pwd = tempPasswordHolder[0] ?: ""
                                    tempPasswordHolder[0] = null
                                    return pwd
                                }

                                @JavascriptInterface
                                fun onAutoLoginStarted() {
                                    scope.launch(Dispatchers.Main) {
                                        isAutoSubmitting = true
                                    }
                                }
                            },
                            "ZiAutofill"
                        )

                        webViewClient = object : WebViewClient() {
                            override fun onPageCommitVisible(view: WebView, url: String) {
                                super.onPageCommitVisible(view, url)
                                if (url.contains("spotify.com")) {
                                    view.evaluateJavascript(injectThemeJs, null)
                                }
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                super.onPageFinished(view, url)
                                if (url.contains("spotify.com")) {
                                    view.evaluateJavascript(injectThemeJs, null)
                                }
                                if (isLoggingIn) return

                                val cookies = CookieManager.getInstance().getCookie("https://open.spotify.com") ?: ""
                                val spDc = cookies.split(";")
                                    .map { it.trim() }
                                    .firstOrNull { it.startsWith("sp_dc=") }
                                    ?.substringAfter("sp_dc=")

                                val spKey = cookies.split(";")
                                    .map { it.trim() }
                                    .firstOrNull { it.startsWith("sp_key=") }
                                    ?.substringAfter("sp_key=")
                                    ?: ""

                                if (!spDc.isNullOrBlank()) {
                                    isLoggingIn = true
                                    view.visibility = View.GONE

                                    scope.launch {
                                        val result = SpotifyManager.loginWithSpDc(spDc, spKey)
                                        withContext(Dispatchers.Main) {
                                            if (result.isSuccess) {
                                                Toast.makeText(context, "Logged into Spotify!", Toast.LENGTH_SHORT).show()
                                                routeHandler?.pop?.invoke()
                                            } else {
                                                isLoggingIn = false
                                                view.visibility = View.VISIBLE
                                                Toast.makeText(
                                                    context,
                                                    "Spotify login error: ${result.exceptionOrNull()?.message}",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        loadUrl(SpotifyAuth.LOGIN_URL)
                    }
                }
            )

            if (isLoggingIn || isAutoSubmitting) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colorPalette.background0),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(40.dp),
                            color = colorPalette.accent
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "Connecting to Spotify...",
                            style = typography.s.semiBold,
                            color = colorPalette.text
                        )
                    }
                }
            }
        }
    }
}

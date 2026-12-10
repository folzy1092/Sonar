package com.folzy.sonar.features.settings

import android.net.Uri
import android.webkit.CookieManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.providers.Spotify
import kotlinx.coroutines.delay

// Вход в Spotify страницей accounts.spotify.com внутри Sonar — порт окна входа из `SpotifyServiceSection.swift`
// (`CookieLoginSheet`). Пароль вводит сам человек в окне; Sonar его не видит. Если страница не пустит или вход не получится,
// остаётся вставка `sp_dc` руками (раздел Spotify в «Сервисах»). Логика — `SpotifyLoginLogic`; шапка и WebView — `LoginWindow.kt`.

private const val COOKIE_POLL_MS = 1_000L

/** Cookie окна входа: общий `CookieManager` приложения, из него читаем и стираем только spotify.com. */
internal object SpotifyWeb {
    /** `sp_dc`, если вход завершён: окно на open.spotify.com и среди cookie spotify.com есть подходящий ключ. */
    fun spDc(): String? {
        val cookies = CookieManager.getInstance()
        return SpotifyLoginLogic.spDc(SpotifyLoginLogic.COOKIE_URLS.map { cookies.getCookie(it) })
    }

    /** Стереть вход Spotify из окна (на iPhone хранилище окна временное и уходит вместе с ним). */
    fun forget() = LoginWeb.forget(SpotifyLoginLogic.FORGET_URLS)
}

/**
 * Полноэкранное окно входа в Spotify. Ключ отдаём один раз ([onSpDc]); закрытие окна — отмена. И при открытии, и при закрытии
 * стираем вход Spotify из окна: следующий вход («Другой аккаунт») начинается с чистого листа.
 */
@Composable
fun SpotifyLoginDialog(onSpDc: (String) -> Unit, onDismiss: () -> Unit) {
    LoginWindowFrame(title = t("Вход в Spotify"), onDismiss = onDismiss) {
        SpotifyLoginWebView(onSpDc = onSpDc, modifier = Modifier.weight(1f).fillMaxWidth())
    }
}

/** Раз в секунду смотрим, вернулось ли окно на open.spotify.com с `sp_dc`; отдаём его один раз. */
@Composable
private fun SpotifyLoginWebView(onSpDc: (String) -> Unit, modifier: Modifier = Modifier) {
    val latest by rememberUpdatedState(onSpDc)
    var host by remember { mutableStateOf<LoginPageHost?>(null) }
    var canGoBack by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    // после окна стираем вход Spotify; до окна — в `factory`, раньше первого запроса страницы
    DisposableEffect(Unit) { onDispose { SpotifyWeb.forget() } }
    LaunchedEffect(host) {
        val web = host ?: return@LaunchedEffect
        while (true) {
            delay(COOKIE_POLL_MS)
            if (!SpotifyLoginLogic.isWebPage(web.view.url?.let(Uri::parse)?.host)) continue
            val spDc = SpotifyWeb.spDc() ?: continue
            latest(spDc)
            return@LaunchedEffect
        }
    }
    // «Назад» ходит по страницам входа; некуда — не перехватываем, и окно закрывается как обычно
    BackHandler(enabled = canGoBack) { host?.view?.goBack() }
    Column(modifier) {
        if (failed) {
            LoginFailedBar(onRetry = {
                failed = false
                host?.view?.loadUrl(Spotify.LOGIN_URL)
            })
        }
        AndroidView(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            factory = { context ->
                // процесс могли убить посреди прошлого входа — его cookie не должны попасть в этот
                SpotifyWeb.forget()
                LoginPageHost(context).also { created ->
                    created.onNavigationChanged = { canGoBack = created.view.canGoBack() }
                    created.onMainFrameError = { failed = true }
                    created.view.loadUrl(Spotify.LOGIN_URL)
                    host = created
                }
            },
            onRelease = {
                host = null
                it.release()
            },
        )
    }
}

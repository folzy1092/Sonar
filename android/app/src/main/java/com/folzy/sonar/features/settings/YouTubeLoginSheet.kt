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
import com.folzy.sonar.core.providers.YouTubeAuth
import kotlinx.coroutines.delay

// Вход в YouTube Music страницей Google внутри Sonar — порт `YouTubeLoginSheet.swift` (на ПК — `login.rs`). Пароль вводит сам
// человек в окне; Sonar его не видит. Если Google не пустит во встроенный браузер, остаётся вставка cookie руками
// (раздел YouTube Music в «Сервисах»). Логика — `YouTubeLoginLogic`.

private const val COOKIE_POLL_MS = 1_000L

/** Cookie окна входа: общий `CookieManager` приложения, из него читаем и стираем только Google и YouTube. */
internal object YouTubeWeb {
    /** Заголовок для `connectYouTube`, если вход завершён: окно на music.youtube.com и среди cookie youtube.com есть `SAPISID`. */
    fun cookieHeader(): String? {
        val cookies = CookieManager.getInstance()
        return YouTubeLoginLogic.cookieHeader(YouTubeLoginLogic.COOKIE_URLS.map { cookies.getCookie(it) })
    }

    /**
     * Стереть вход в Google и YouTube из окна (на iPhone хранилище окна временное и уходит вместе с ним). `removeAllCookies`
     * здесь нельзя: тот же `CookieManager` держит вход SoundCloud, на нём держится тихий перелогин.
     */
    fun forget() = LoginWeb.forget(YouTubeLoginLogic.FORGET_URLS)
}

/**
 * Полноэкранное окно входа в YouTube Music. Cookie отдаём один раз ([onCookie]); закрытие окна — отмена. И при открытии, и при
 * закрытии стираем вход Google и YouTube из окна: следующий вход начинается с чистого листа.
 */
@Composable
fun YouTubeLoginDialog(onCookie: (String) -> Unit, onDismiss: () -> Unit) {
    LoginWindowFrame(title = t("Вход в YouTube Music"), onDismiss = onDismiss) {
        YouTubeLoginWebView(onCookie = onCookie, modifier = Modifier.weight(1f).fillMaxWidth())
    }
}

/** Раз в секунду смотрим, вернулось ли окно на music.youtube.com с cookie входа; отдаём её один раз. */
@Composable
private fun YouTubeLoginWebView(onCookie: (String) -> Unit, modifier: Modifier = Modifier) {
    val latest by rememberUpdatedState(onCookie)
    var host by remember { mutableStateOf<LoginPageHost?>(null) }
    var canGoBack by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    // после окна стираем вход Google и YouTube; до окна — в `factory`, раньше первого запроса страницы
    DisposableEffect(Unit) { onDispose { YouTubeWeb.forget() } }
    LaunchedEffect(host) {
        val web = host ?: return@LaunchedEffect
        while (true) {
            delay(COOKIE_POLL_MS)
            if (!YouTubeLoginLogic.isMusicPage(web.view.url?.let(Uri::parse)?.host)) continue
            val header = YouTubeWeb.cookieHeader() ?: continue
            latest(header)
            return@LaunchedEffect
        }
    }
    // «Назад» ходит по страницам входа; некуда — не перехватываем, и окно закрывается как обычно
    BackHandler(enabled = canGoBack) { host?.view?.goBack() }
    Column(modifier) {
        if (failed) {
            LoginFailedBar(onRetry = {
                failed = false
                host?.view?.loadUrl(YouTubeAuth.LOGIN_URL)
            })
        }
        AndroidView(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            factory = { context ->
                // процесс могли убить посреди прошлого входа — его cookie не должны попасть в этот
                YouTubeWeb.forget()
                LoginPageHost(context).also { created ->
                    created.onNavigationChanged = { canGoBack = created.view.canGoBack() }
                    created.onMainFrameError = { failed = true }
                    created.view.loadUrl(YouTubeAuth.LOGIN_URL)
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

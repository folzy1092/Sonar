package com.folzy.sonar.features.settings

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Общая вёрстка и WebView окон входа: SoundCloud, YouTube Music, Spotify. Окно — на весь экран, сверху название и «Отмена»;
// при сбое страницы — плашка с «Повторить». Что за сайт и какую cookie ждать, знает каждое окно само.

/** Полноэкранное окно входа: шапка с [title] и «Отмена», под ней [content]. Тап снаружи окно не закрывает. */
@Composable
internal fun LoginWindowFrame(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Theme.background)
                .safeDrawingPadding(),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .padding(horizontal = Sp.s4),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(title, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
                Text(
                    t("Отмена"),
                    style = TypeScale.body.style(),
                    color = Theme.accent,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = Sp.s3, vertical = Sp.s3),
                )
            }
            content()
        }
    }
}

/** Плашка «страница входа не открылась» и «Повторить». */
@Composable
internal fun LoginFailedBar(onRetry: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Text(
            t("Не удалось открыть страницу входа. Проверь интернет и попробуй ещё раз"),
            style = TypeScale.small.style(),
            color = Theme.text,
            modifier = Modifier.weight(1f),
        )
        Text(
            t("Повторить"),
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = Theme.accent,
            modifier = Modifier
                .clip(CircleShape)
                .clickable(onClick = onRetry)
                .padding(horizontal = Sp.s2, vertical = Sp.s3),
        )
    }
}

/** Cookie окон YouTube Music и Spotify: общий `CookieManager` приложения (в нём живёт и вход SoundCloud). */
internal object LoginWeb {
    /**
     * Погасить cookie хостов [urls]: имена берём из того, что `CookieManager` отдаёт по каждому адресу. `removeAllCookies`
     * здесь нельзя: он стёр бы и вход SoundCloud, на нём держится тихий перелогин.
     */
    fun forget(urls: List<String>) {
        val cookies = CookieManager.getInstance()
        for (url in urls) {
            val host = LoginCookies.hostOf(url)
            for (name in LoginCookies.names(listOf(cookies.getCookie(url)))) {
                for (line in LoginCookies.expiries(name, host)) cookies.setCookie(url, line)
            }
        }
        cookies.flush()
    }

    /** Скрипты и хранилище нужны странице входа; файлы и контент-провайдеры — нет. */
    @SuppressLint("SetJavaScriptEnabled")
    fun configure(view: WebView) {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            // обычный мобильный Chrome: агент WebView с «; wv» Google встроенным браузером не пускает
            userAgentString = Http.BROWSER_AGENT
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, true)
        }
    }
}

/** Страница входа одним окном (без всплывающих) и «Назад» по ней. */
internal class LoginPageHost(context: Context) : FrameLayout(context) {
    /** Главная страница не загрузилась (нет сети, сертификат). */
    var onMainFrameError: () -> Unit = {}

    /** История изменилась: «Назад» может стать доступной или недоступной. */
    var onNavigationChanged: () -> Unit = {}

    val view: WebView = WebView(context).also { web ->
        LoginWeb.configure(web)
        web.webViewClient = object : WebViewClient() {
            // только сайты: intent://, market://, file:// и магазин с app-link воронками не открываем
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                SoundCloudLoginRules.blocked(request.url.scheme, request.url.host)

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) onMainFrameError()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                CookieManager.getInstance().flush()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                onNavigationChanged()
            }
        }
        addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun release() {
        onNavigationChanged = {}
        onMainFrameError = {}
        view.stopLoading()
        removeView(view)
        view.destroy()
    }
}

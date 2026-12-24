package com.folzy.sonar.features.settings

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.ServiceAccount
import com.folzy.sonar.core.providers.ServiceErrorText
import com.folzy.sonar.core.providers.SoundCloudRepair
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.lang.ref.WeakReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Вход в SoundCloud страницей сайта внутри Sonar и тихий перелогин. Порт `CookieLoginSheet.swift` (окно входа) и
// `SoundCloudRelogin.swift` (плашка «Войди заново» + скрытое окно). Своего OAuth-приложения с адресом возврата у SoundCloud
// нет, поэтому входим обычной страницей: после входа сайт ставит cookie `oauth_token`, забираем её и закрываем окно.
// WebView — один на приложение хранилище cookie (на iPhone — постоянное хранилище `SoundCloudWebStore`): так при 401 скрытое
// окно тихо берёт свежий `oauth_token`. Значение cookie не пишется в журнал и не уходит никуда, кроме подключения.

/** Хранилище входа SoundCloud на сайте: cookie WebView (в приложении других окон сайтов нет). */
internal object SoundCloudWeb {
    /** Свежая cookie входа, если она не `ignore`. */
    fun token(ignore: String?): String? {
        val cookies = CookieManager.getInstance()
        return SoundCloudCookie.token(SoundCloudCookie.URLS.map { cookies.getCookie(it) }, ignore)
    }

    /** «Отключить» SoundCloud — забываем и вход на сайте, иначе следующее окно входа сразу возьмёт его. */
    fun forget() {
        val cookies = CookieManager.getInstance()
        cookies.removeAllCookies(null)
        cookies.flush()
        WebStorage.getInstance().deleteAllData()
    }

    /** Общие настройки окон soundcloud.com: окно входа и скрытое. Скрипты нужны сайту; файлы и контент-провайдеры — нет. */
    @SuppressLint("SetJavaScriptEnabled")
    fun configure(view: WebView) {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            // десктопный агент: с мобильным soundcloud.com/signin уводит на m.soundcloud.com и в воронку «скачай приложение»
            userAgentString = Http.DESKTOP_AGENT
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, true)
        }
    }
}

/** Окно входа: страница soundcloud.com/signin и ее всплывающие окна; Google Accounts сюда не загружаем. */
private class LoginWebHost(context: Context, private val onGoogleUnavailable: () -> Unit) : FrameLayout(context) {
    /** Главный фрейм любого окна не загрузился (нет сети, сертификат). Только повод показать плашку: вход решает cookie. */
    var onMainFrameError: () -> Unit = {}

    /** История активного окна (основное или всплывающее) изменилась: «Назад» может стать доступной или недоступной. */
    var onNavigationChanged: () -> Unit = {}
    private var popup: WebView? = null
    val main: WebView = newWebView()

    /** Окно, которое сейчас сверху: всплывающее окно сайта, иначе основное. */
    private val active: WebView get() = popup ?: main

    fun canGoBack(): Boolean = active.canGoBack()

    fun goBack() = active.goBack()

    init {
        addView(main, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun newWebView(): WebView = WebView(context).also { view ->
        SoundCloudWeb.configure(view)
        view.settings.javaScriptCanOpenWindowsAutomatically = true
        view.settings.setSupportMultipleWindows(true)
        view.webViewClient = object : WebViewClient() {
            // только сайты: intent://, market://, file:// и магазин с app-link воронками не открываем
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                when (SoundCloudSignInNavigation.decide(request.url.scheme, request.url.host, request.isForMainFrame)) {
                    SignInNavigation.GoogleUnavailable -> {
                        onGoogleUnavailable()
                        true
                    }
                    SignInNavigation.Block -> true
                    SignInNavigation.Allow -> false
                }

            // WebView не передает некоторые переходы (в частности POST) в shouldOverrideUrlLoading.
            // Это уведомление только для главной страницы каждого окна. Не читаем путь, параметры или тело.
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                val uri = url?.let(Uri::parse) ?: return
                if (SoundCloudSignInNavigation.decide(uri.scheme, uri.host, mainFrame = true) == SignInNavigation.GoogleUnavailable) {
                    view.stopLoading()
                    onGoogleUnavailable()
                }
            }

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
        view.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                val child = newWebView()
                closePopup()
                popup = child
                addView(child, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                (resultMsg.obj as WebView.WebViewTransport).webView = child
                resultMsg.sendToTarget()
                onNavigationChanged()
                return true
            }

            override fun onCloseWindow(window: WebView) {
                if (window === popup) closePopup()
            }
        }
    }

    /** «Повторить»: закрыть всплывающее окно входа и открыть страницу входа в основном заново. */
    fun restart() {
        closePopup()
        main.loadUrl(SoundCloudCookie.SIGN_IN_URL)
    }

    private fun closePopup() {
        popup?.let(::discard)
        popup = null
        onNavigationChanged()
    }

    private fun discard(view: WebView) {
        view.stopLoading()
        removeView(view)
        view.destroy()
    }

    fun release() {
        onNavigationChanged = {}
        onMainFrameError = {}
        closePopup()
        discard(main)
    }
}

/** Полноэкранное окно входа в SoundCloud. `ignore` — устаревший токен: его cookie не принимаем, ждём новую. */
@Composable
fun SoundCloudLoginDialog(ignore: String?, onToken: (String) -> Unit, onDismiss: () -> Unit) {
    var googleUnavailable by rememberSaveable { mutableStateOf(false) }
    LoginWindowFrame(title = t("Вход в SoundCloud"), onDismiss = onDismiss) {
        if (googleUnavailable) {
            // Убираем само окно (в том числе всплывающее); штатный возврат не считается входом.
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(Sp.s4),
                verticalArrangement = Arrangement.spacedBy(Sp.s3),
            ) {
                Text(t("Вход через Google недоступен"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
                Text(
                    t("Google не разрешает вход во встроенном браузере Sonar. Если у тебя есть пароль SoundCloud, вернись и войди по почте. Если уже есть свои client_id и OAuth-токен, введи их в «Сервисы → SoundCloud»."),
                    style = TypeScale.body.style(), color = Theme.textSecondary,
                )
                TextButton(onClick = { googleUnavailable = false }) { Text(t("Вернуться в SoundCloud"), color = Theme.accent) }
            }
        } else {
            Text(
                t("Можно войти по почте и паролю SoundCloud. Вход через Google в этом окне недоступен."),
                modifier = Modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s2),
                style = TypeScale.small.style(), color = Theme.textSecondary,
            )
            LoginWebView(
                ignore = ignore, onToken = onToken, onGoogleUnavailable = { googleUnavailable = true },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

private const val COOKIE_POLL_MS = 1_000L

/**
 * Cookie проверяем раз в секунду: она общая для всех окон, ждать конца загрузки страницы не нужно. Токен выходит наружу
 * только через [SoundCloudLoginAttempt.accept] — один раз. Закрытие окна отменяет попытку; страница не загрузилась —
 * плашка и «Повторить», опрос cookie при этом не останавливается (ошибку шлют и всплывающие окна сайта).
 */
@Composable
private fun LoginWebView(ignore: String?, onToken: (String) -> Unit, onGoogleUnavailable: () -> Unit, modifier: Modifier = Modifier) {
    val latestToken by rememberUpdatedState(onToken)
    // значение, а не состояние: onDispose и опрос работают именно с этой попыткой
    val attempt = remember(ignore) { SoundCloudLoginAttempt(stale = ignore) }
    var failed by remember(ignore) { mutableStateOf(false) }
    DisposableEffect(attempt) { onDispose { attempt.cancel() } }
    LaunchedEffect(attempt) {
        while (attempt.isWaiting) {
            delay(COOKIE_POLL_MS)
            val token = SoundCloudWeb.token(attempt.stale) ?: continue
            if (attempt.accept(token)) latestToken(token)
            return@LaunchedEffect
        }
    }
    var host by remember { mutableStateOf<LoginWebHost?>(null) }
    var canGoBack by remember { mutableStateOf(false) }
    // «Назад» ходит по страницам входа; некуда — не перехватываем, и окно закрывается как обычно
    BackHandler(enabled = canGoBack) { host?.goBack() }
    Column(modifier) {
        if (failed) {
            LoginFailedBar(onRetry = {
                failed = false
                host?.restart()
            })
        }
        AndroidView(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            factory = { context ->
                LoginWebHost(context, onGoogleUnavailable).also { created ->
                    created.onNavigationChanged = { canGoBack = created.canGoBack() }
                    created.onMainFrameError = { failed = true }
                    created.main.loadUrl(SoundCloudCookie.SIGN_IN_URL)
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

/** Тихий вход: скрытое окно soundcloud.com. Если SoundCloud ещё помнит сессию, сайт сам ставит свежую cookie. */
internal object SoundCloudSilentLogin {
    suspend fun run(activity: Activity?, ignore: String?): SoundCloudRepair.Silent = withContext(Dispatchers.Main) {
        // WebView ходит в сеть мимо сторожа OkHttp — в офлайне не открываем вовсе
        if (OfflineFlag.isOn) return@withContext SoundCloudRepair.Silent.WindowFailed
        // вне окна приложения WebView придерживает скрипты страницы — без окна вход не выйдет
        val content = activity?.takeUnless { it.isFinishing }?.findViewById<ViewGroup>(android.R.id.content)
            ?: return@withContext SoundCloudRepair.Silent.WindowFailed
        val view = try {
            WebView(activity)
        } catch (_: RuntimeException) {
            return@withContext SoundCloudRepair.Silent.WindowFailed // WebView на телефоне недоступен (обновляется)
        }
        SoundCloudWeb.configure(view)
        // под содержимым, на весь экран и почти прозрачное: окно 1×1 или alpha 0 WebView считает невидимым и придерживает скрипты
        view.alpha = INVISIBLE_ALPHA
        view.isClickable = false
        view.isFocusable = false
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        content.addView(view, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        try {
            view.loadUrl(SoundCloudCookie.SITE_URL)
            SoundCloudSilent.poll(
                ignore = ignore,
                readToken = SoundCloudWeb::token,
                deviceCheck = { deviceCheckShown(view) },
            )
        } finally {
            view.stopLoading()
            content.removeView(view)
            view.destroy()
        }
    }

    private const val INVISIBLE_ALPHA = 0.01f
    private const val SCRIPT_TIMEOUT_MS = 1_000L

    /** Висит ли на странице «Проверка устройства». Скрипт не ответил — нет. */
    private suspend fun deviceCheckShown(view: WebView): Boolean = withTimeoutOrNull(SCRIPT_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            view.evaluateJavascript(SoundCloudSilent.DEVICE_CHECK_JS) { continuation.resume(it == "true") }
        }
    } ?: false
}

/**
 * Подписка, активная сразу после вызова (`UNDISPATCHED`): для потоков без replay (`SharedFlow`) — сигнал, пришедший
 * сразу за вызовом, ещё до первого прохода цикла сообщений, не теряется.
 */
internal fun <T> CoroutineScope.collectNow(flow: Flow<T>, action: suspend (T) -> Unit): Job =
    launch(start = CoroutineStart.UNDISPATCHED) { flow.collect(action) }

/**
 * Устарел ли вход SoundCloud уже не так: сервис отключён или подключён с другим токеном, чем тот, что SoundCloud отверг.
 * Тот же токен — плашка остаётся.
 */
internal fun reloginResolved(account: ServiceAccount?, currentToken: String?, staleToken: String?): Boolean =
    account == null || currentToken != staleToken

/**
 * Плашка «Войди в SoundCloud заново» (docs/POLISH_PROMPT.md п. 8): ядро не смогло починить ключи (`MusicCore.reloginNeeded`) —
 * одна плашка сверху, по кнопке — окно входа. Тихий вход ставится ядру при запуске (`install`).
 */
object SoundCloudRelogin {
    /** Плашка видна. */
    var needed by mutableStateOf(false)
        private set

    /** Окно входа открыто. */
    var signingIn by mutableStateOf(false)
        private set

    /** Токен, который SoundCloud больше не принимает, — окно входа его не возьмёт. */
    var staleToken: String? by mutableStateOf(null)
        private set

    /** Короткое сообщение после входа заново (или причина, почему не вышло). */
    var notice: String? by mutableStateOf(null)
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var installed = false
    private var foreground: WeakReference<Activity>? = null
    private lateinit var backend: ServicesBackend
    private lateinit var musicCore: MusicCore

    /** Ядру — тихий вход, приложению — плашка. Зовётся при создании активити; повторный вызов ничего не делает. */
    fun install(music: MusicCore) {
        if (installed) return
        installed = true
        backend = MusicServices(music)
        musicCore = music
        music.setSoundCloudRelogin(
            hook = { old -> SoundCloudSilentLogin.run(foreground?.get(), old) },
            ready = { foreground?.get() != null },
        )
        // подписка активна сразу: `reloginNeeded` без replay, ранний сигнал иначе потерялся бы до первого прохода цикла
        scope.collectNow(music.reloginNeeded) {
            staleToken = music.soundCloudToken()
            needed = true
        }
        // вошли заново через «Сервисы» («Войти заново», «Другой аккаунт») или отключили — плашка гаснет
        scope.collectNow(music.status) { status ->
            if (needed || staleToken != null) {
                if (reloginResolved(status.soundCloud, music.soundCloudToken(), staleToken)) resolve()
            }
        }
    }

    /** Плашка и устаревший токен больше не нужны. Окно входа открыто — его `ignore` не меняем, иначе оно возьмёт старую cookie. */
    private fun resolve() {
        needed = false
        if (!signingIn) staleToken = null
    }

    /** Sonar на экране: `SonarActivity.onStart`. */
    fun attach(activity: Activity) {
        foreground = WeakReference(activity)
        if (installed && !OfflineFlag.isOn) scope.launch { musicCore.checkSoundCloudOnForeground() }
    }

    /** Sonar ушёл с экрана: `SonarActivity.onStop`. */
    fun detach(activity: Activity) {
        if (foreground?.get() === activity) foreground = null
    }

    fun dismiss() {
        needed = false
    }

    fun dismissNotice() {
        notice = null
    }

    fun signIn() {
        dismiss()
        if (OfflineFlag.isOn) return
        signingIn = true
    }

    fun cancelSignIn() {
        signingIn = false
    }

    /** Окно входа отдало новый `oauth_token`: свежий публичный client_id + токен → подключение. */
    fun connect(token: String) {
        signingIn = false
        scope.launch {
            notice = try {
                backend.connectSoundCloudWithToken(token)
                // аккаунт тот же — `status` не изменился и не сообщит, поэтому гасим сами
                resolve()
                t("SoundCloud снова подключён")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ServiceErrorText.text(error, Service.Soundcloud)
            }
        }
    }
}

private const val NOTICE_MS = 3_500L

/** Плашка сверху (поверх всего приложения) и окно входа по ней. Кладётся рядом с корнем в `SonarActivity`. */
@Composable
fun SoundCloudReloginHost(modifier: Modifier = Modifier) {
    val notice = SoundCloudRelogin.notice
    LaunchedEffect(notice) {
        if (notice == null) return@LaunchedEffect
        delay(NOTICE_MS)
        SoundCloudRelogin.dismissNotice()
    }
    Box(modifier = modifier.fillMaxSize().statusBarsPadding(), contentAlignment = Alignment.TopCenter) {
        AnimatedVisibility(
            visible = SoundCloudRelogin.needed || notice != null,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it },
        ) {
            // текст не пустеет, пока плашка уезжает
            val current = if (SoundCloudRelogin.needed) t("SoundCloud: обновление библиотеки приостановлено") else notice.orEmpty()
            var lastText by remember { mutableStateOf("") }
            LaunchedEffect(current) { if (current.isNotEmpty()) lastText = current }
            ReloginBanner(text = current.ifEmpty { lastText }, showSignIn = SoundCloudRelogin.needed)
        }
    }
    if (SoundCloudRelogin.signingIn) {
        SoundCloudLoginDialog(
            ignore = SoundCloudRelogin.staleToken,
            onToken = SoundCloudRelogin::connect,
            onDismiss = SoundCloudRelogin::cancelSignIn,
        )
    }
}

@Composable
private fun ReloginBanner(text: String, showSignIn: Boolean) {
    val shape = CircleShape
    Row(
        modifier = Modifier
            .padding(top = Sp.s2, start = Sp.s4, end = Sp.s4)
            .clip(shape)
            .background(Theme.raised, shape)
            .padding(start = Sp.s4, end = Sp.s2)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Text(
            text,
            style = TypeScale.small.style(FontWeight.Medium),
            color = Theme.text,
            maxLines = 2,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (showSignIn) {
            Text(
                t("Войти заново"),
                style = TypeScale.small.style(FontWeight.SemiBold),
                color = Theme.accent,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = SoundCloudRelogin::signIn)
                    .padding(horizontal = Sp.s2, vertical = Sp.s3),
            )
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable(onClick = SoundCloudRelogin::dismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = t("Закрыть"), tint = Theme.textSecondary, modifier = Modifier.size(16.dp))
            }
        }
    }
}

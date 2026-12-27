package com.folzy.sonar

import android.Manifest
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import com.folzy.sonar.core.update.PendingSessionAction
import com.folzy.sonar.features.account.InstalledBuildGateHost
import androidx.lifecycle.lifecycleScope
import com.folzy.sonar.app.RemoteGraph
import com.folzy.sonar.app.root.RootScreen
import com.folzy.sonar.core.home.ReleaseLinkInbox
import com.folzy.sonar.core.home.ReleaseNotices
import com.folzy.sonar.core.home.ReleaseNotifier
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.remote.RemotePairLink
import com.folzy.sonar.core.share.SharedList
import com.folzy.sonar.core.share.SharedListInbox
import com.folzy.sonar.features.account.ApproveLoginHost
import com.folzy.sonar.features.account.ApproveLoginLogic
import com.folzy.sonar.features.settings.SoundCloudRelogin
import com.folzy.sonar.features.shortcuts.AppShortcuts
import com.folzy.sonar.features.shortcuts.PlayLinkInbox
import com.folzy.sonar.features.widget.WidgetLaunch
import com.folzy.sonar.features.shortcuts.PlayTarget
import com.folzy.sonar.features.widget.WidgetUpdater
import com.folzy.sonar.playback.rememberPlayer
import com.folzy.sonar.features.settings.SoundCloudReloginHost
import com.folzy.sonar.ui.theme.SonarTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class SonarActivity : ComponentActivity() {
    // разрешение на уведомления (Android 13+) для «Новинок исполнителей»: просит `ReleaseNotifier`, один раз
    private val notificationsPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        ReleaseNotifier.onPermissionResult(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Стартовая подложка; после загрузки вида контраст системных значков следует фактической теме.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        // смена языка системы пересоздаёт активити (locale не в configChanges), значит, достаточно onCreate
        I18n.install(this)
        // ядру — тихий вход SoundCloud (скрытый WebView), приложению — плашка «Войди заново»
        SoundCloudRelogin.install(SonarApp.music)
        // ярлыки значка (долгое нажатие) и виджет «Домой» следит за плеером
        // ярлыки рисуют плитки и ходят в PackageManager — не на главном потоке
        lifecycleScope.launch(Dispatchers.IO) { AppShortcuts.publish(this@SonarActivity) }
        WidgetUpdater.connect(this)
        setContent {
            com.folzy.sonar.features.settings.AppFeedback {
              SonarTheme {
                val light = com.folzy.sonar.ui.theme.Theme.tokens.light
                androidx.compose.runtime.SideEffect {
                    androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = light
                        isAppearanceLightNavigationBars = light
                    }
                }
                InstalledBuildGateHost(application as SonarApp) {
                  Box(Modifier.fillMaxSize()) {
                    RootScreen(rememberPlayer())
                    SoundCloudReloginHost()
                    ApproveLoginHost()
                    com.folzy.sonar.features.settings.SettingsProfileHost()
                    com.folzy.sonar.features.settings.PreviousCrash()
                  }
                }
              }
            }
        }
        // ссылка, которой открыли приложение; при пересоздании (язык системы) то же намерение второй раз не разбираем
        if (BuildConfig.SONAR_INSTALLED_BUILD_GATE) lifecycleScope.launch {
            (application as SonarApp).installedBuild.state.collect { state ->
                if (SonarApp.buildPlaybackAllowed()) pendingBuildLink?.let { pending ->
                    pendingBuildLink = null
                    pending.forSession((application as SonarApp).accountEpoch.get())?.let(::handleLink)
                }
                else if (state !is com.folzy.sonar.core.update.BuildAccessState.Checking) pendingBuildLink = null
            }
        }
        if (savedInstanceState == null) offerLink(intent)
    }

    // приложение уже открыто, ссылку открыли поверх (`launchMode="singleTask"`)
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        offerLink(intent)
    }

    private var pendingBuildLink: PendingSessionAction<Intent>? = null
    private fun offerLink(link: Intent?) {
        if (SonarApp.buildPlaybackAllowed()) handleLink(link)
        // Keep a cold-start intent only while determining initial release eligibility. Never replay a denied intent.
        else if ((application as SonarApp).installedBuild.state.value is com.folzy.sonar.core.update.BuildAccessState.Checking)
            pendingBuildLink = link?.let { PendingSessionAction((application as SonarApp).accountEpoch.get(), it) }
    }

    /**
     * Ссылки, которыми открыли приложение (как `DeepLink.handle` iPhone): `sonar://remote/pair?…` — QR с экрана ПК
     * («Система → Пульт»): привязка к ПК и подключение пульта (`RemoteController.pair`), разбираем первой; `sonar://auth/<код>` — окно подтверждения входа
     * (не вошли — подсказка); `sonar://playlist/<код>` и `try-sonar.ru[/язык]/p/<код>` — экран «Плейлист по ссылке»
     * (`SharedListInbox` → корень, пока не вошли — ждёт ворот входа); `sonar://play/<liked|wave|capsule>` — ярлыки значка и
     * кнопки виджета — явный intent без внешнего фильтра (`PlayLinkInbox` → `PlayLinkHost`); `sonar://album|track/<ref>` — тап по
     * уведомлению «Новинки исполнителей», тоже явный intent (`ReleaseLinkInbox` → `RootScreen`). Чужое и битое — молча.
     */
    private fun handleLink(intent: Intent?) {
        // открыли из «Недавних»: намерение старое, ссылка уже использована
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val uri = intent.data ?: return
        if (intent.action == Intent.ACTION_VIEW && uri.scheme == "sonar" && uri.host == "settings") {
            com.folzy.sonar.features.settings.offerSettingsLink(this, uri.toString())
            return
        }
        // привязка к ПК: битая ссылка — молча
        RemotePairLink.parse(uri.toString())?.let { RemoteGraph.controller.pair(it); return }
        val code = ApproveLoginLogic.codeFromLink(uri.scheme, uri.host, uri.path)
        if (code == null) {
            PlayTarget.fromLink(uri.scheme, uri.host, uri.path)?.let { target ->
                val ticket = uri.getQueryParameter(WidgetLaunch.PARAMETER)
                if (ticket == null || WidgetLaunch.generation(applicationContext).value == ticket) {
                    PlayLinkInbox.offer(target, ticket)
                }
                return
            }
            // тап по уведомлению о новинке: `sonar://album/<ref>` открывает альбом, `sonar://track/<ref>` играет трек
            ReleaseNotices.parseLink(uri.toString())?.let { ReleaseLinkInbox.offer(it); return }
            SharedList.codeFromLink(uri.toString())?.let(SharedListInbox::offer)
            return
        }
        // сервер выключен — как на iPhone, молчим (ни окна, ни подсказки)
        if (!SonarApp.account.handleAuthLink(code) && SonarApp.account.serverEnabled) {
            Toast.makeText(this, t("Войди в Sonar, чтобы подтвердить вход"), Toast.LENGTH_LONG).show()
        }
    }

    // «Sonar на экране» для тихого входа: скрытое окно можно открыть, только пока активити видно
    override fun onStart() {
        super.onStart()
        (application as SonarApp).checkInstalledBuild()
        Actions.note(Action.FOREGROUND)
        SoundCloudRelogin.attach(this)
        ReleaseNotifier.requestPermission = { notificationsPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    override fun onStop() {
        SoundCloudRelogin.detach(this)
        ReleaseNotifier.requestPermission = null
        Actions.note(Action.BACKGROUND)
        super.onStop()
    }
}

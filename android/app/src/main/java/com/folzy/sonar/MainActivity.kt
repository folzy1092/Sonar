package com.folzy.sonar

import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import com.folzy.sonar.app.root.RootScreen
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.features.settings.SoundCloudRelogin
import com.folzy.sonar.playback.rememberPlayer
import com.folzy.sonar.features.settings.SoundCloudReloginHost
import com.folzy.sonar.ui.theme.SonarTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // тема только тёмная (светлая и «как в системе» — вместе с настройкой Вида): светлые значки панелей не нужны
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        // смена языка системы пересоздаёт активити (locale не в configChanges), значит, достаточно onCreate
        I18n.install(assets)
        // ядру — тихий вход SoundCloud (скрытый WebView), приложению — плашка «Войди заново»
        SoundCloudRelogin.install(SonarApp.music)
        setContent {
            SonarTheme {
                Box(Modifier.fillMaxSize()) {
                    RootScreen(rememberPlayer())
                    SoundCloudReloginHost()
                }
            }
        }
    }

    // «Sonar на экране» для тихого входа: скрытое окно можно открыть, только пока активити видно
    override fun onStart() {
        super.onStart()
        SoundCloudRelogin.attach(this)
    }

    override fun onStop() {
        SoundCloudRelogin.detach(this)
        super.onStop()
    }
}

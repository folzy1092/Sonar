package com.folzy.sonar

import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.folzy.sonar.app.root.RootScreen
import com.folzy.sonar.core.i18n.I18n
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
        setContent {
            SonarTheme {
                RootScreen()
            }
        }
    }
}

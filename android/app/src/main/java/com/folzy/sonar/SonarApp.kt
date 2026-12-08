package com.folzy.sonar

import android.app.Application
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.storage.KeystoreSecretStore

// Словари и язык ставит MainActivity при создании (`I18n.install`): язык системы мог смениться с прошлого запуска.
// Ядро сервисов — одно на приложение (на iPhone — `MusicCore.shared`). `lazy` — оно создаётся при первом обращении
// (`MainActivity.onCreate` обращается сразу, так что фактически — при открытии окна), а не в `Application.onCreate`.
// Ключи лежат в Android Keystore: само создание его не трогает, вход читается с диска на `Dispatchers.IO` внутри `MusicCore`.
class SonarApp : Application() {
    val musicCore: MusicCore by lazy { MusicCore(KeystoreSecretStore(this)) }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        private lateinit var instance: SonarApp

        /** Общее ядро сервисов: экраны и плеер ходят в сервисы только через него. */
        val music: MusicCore get() = instance.musicCore
    }
}

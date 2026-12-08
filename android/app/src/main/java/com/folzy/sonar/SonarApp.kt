package com.folzy.sonar

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.folzy.sonar.core.account.NowPush
import com.folzy.sonar.core.account.NowPushGate
import com.folzy.sonar.core.account.NowPushTrigger
import com.folzy.sonar.core.account.NowPusher
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.LikeStore
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.FallbackAnnouncer
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.playable
import com.folzy.sonar.core.storage.KeystoreSecretStore
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.PlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

// Словари и язык ставит MainActivity при создании (`I18n.install`): язык системы мог смениться с прошлого запуска.
// Ядро сервисов — одно на приложение (на iPhone — `MusicCore.shared`). `lazy` — оно создаётся при первом обращении
// (`MainActivity.onCreate` обращается сразу, так что фактически — при открытии окна), а не в `Application.onCreate`.
// Ключи лежат в Android Keystore: само создание его не трогает, вход читается с диска на `Dispatchers.IO` внутри `MusicCore`.
// Здесь же плеер связывается с приложением (`connectPlayer`): резерв с тостом, Любимые и «сейчас играет» на сервер.
class SonarApp : Application() {
    val musicCore: MusicCore by lazy { MusicCore(KeystoreSecretStore(this)) }

    /** Любимые до A3 (потом — Room): `SharedPreferences` читается при первом обращении. */
    val likeStore: LikeStore by lazy { LikeStore(getSharedPreferences(LikeStore.PREFS_NAME, Context.MODE_PRIVATE)) }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val announcer = FallbackAnnouncer { key, params -> t(key, params) }
    private val nowPushTrigger = NowPushTrigger()
    private val nowPusher = NowPusher(scope = appScope, log = { Log.w(TAG, it) })

    override fun onCreate() {
        super.onCreate()
        instance = this
        connectPlayer()
    }

    /**
     * Хуки `PlaybackService` (см. KDoc сервиса, п. 4). Резерв включён с порядком по умолчанию — `MusicCore.configure` не
     * нужен, пока нет настроек (A7). Сервис может подняться раньше окна, поэтому хуки ставятся в `Application.onCreate`.
     */
    private fun connectPlayer() {
        PlaybackService.resolve = { track, fresh, safe, broken ->
            val playable = musicCore.playable(track, fresh = fresh, safe = safe, broken = broken)
            announcer.resolved(track.ref, playable.via)?.let(::showToast)
            playable.source
        }
        // хук `isLiked` зовут с главного потока: список Любимых читаем заранее, а не по первому вызову оттуда
        appScope.launch(Dispatchers.IO) { likeStore.liked.value }
        PlaybackService.isLiked = { likeStore.isLiked(it.ref) }
        PlaybackService.toggleLike = { likeStore.toggle(it) }
        // читается не на главном потоке: список Любимых разбирается при первом обращении
        appScope.launch(Dispatchers.Default) {
            // сердце в приложении поменяло лайк — перерисовать ♥ в уведомлении (первое значение — просто начальное)
            likeStore.liked.drop(1).collect { PlaybackService.commands.refreshLike() }
        }
        appScope.launch {
            PlaybackService.state.collect { state ->
                announcer.currentChanged(state.current?.ref)?.let(::showToast)
                pushNowPlaying(state)
            }
        }
    }

    /** «Сейчас играет» на сервер — только когда вошли в аккаунт Sonar (A4) и не в офлайне. */
    private fun pushNowPlaying(state: PlaybackState) {
        val send = NowPushGate.sender ?: return
        val deviceId = NowPushGate.deviceId ?: return
        if (OfflineFlag.isOn) return
        val now = System.currentTimeMillis()
        if (!nowPushTrigger.shouldPush(state, now)) return
        val body = NowPush.state(state, deviceId, now)
        // отправка не держит сбор состояний: пока идёт запрос, `NowPusher` копит и шлёт только последнее
        appScope.launch { nowPusher.submit(body, send) }
    }

    private fun showToast(text: String) {
        mainHandler.post { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
    }

    companion object {
        private const val TAG = "SonarApp"
        private lateinit var instance: SonarApp

        /** Общее ядро сервисов: экраны и плеер ходят в сервисы только через него. */
        val music: MusicCore get() = instance.musicCore

        /** Любимые (временное хранилище до A3). */
        val likes: LikeStore get() = instance.likeStore
    }
}

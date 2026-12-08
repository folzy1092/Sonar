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
import com.folzy.sonar.core.library.RemovedTracks
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.FallbackAnnouncer
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.playable
import com.folzy.sonar.core.storage.FileLibraryBackup
import com.folzy.sonar.core.storage.KeystoreSecretStore
import com.folzy.sonar.core.storage.LibraryDB
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.PrefsLegacyLikes
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.PlaybackState
import java.io.File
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

    /**
     * Медиатека (`library.sqlite`): базу открывает и читает первое обращение — `connectPlayer` греет его на IO. Любимые из
     * прежних `SharedPreferences` "likes" при первом запуске переезжают в неё.
     */
    val library: LibraryStore by lazy {
        val log: (String) -> Unit = { Log.w(TAG, it) }
        LibraryStore(
            persistence = LibraryDB.open(this, log),
            legacy = PrefsLegacyLikes(getSharedPreferences(PrefsLegacyLikes.PREFS_NAME, Context.MODE_PRIVATE)),
            backup = FileLibraryBackup(File(filesDir, LibraryDB.BACKUP_FILE_NAME)),
            log = log,
        )
    }

    /**
     * Свои плейлисты, сохранённые альбомы и подписки (`collections.json`). Файл читает первое обращение: `connectPlayer`
     * греет его на IO, чтобы экран не ждал диск.
     */
    val playlists: PlaylistStore by lazy { PlaylistStore(File(filesDir, COLLECTIONS_FILE)) }

    /**
     * Треки, которые SoundCloud удалил (метка ✕ в строке). Помнятся в `SharedPreferences` — как iOS `UserDefaults` в
     * `RemovedTracks.swift`: пишем на каждое изменение (метки редкие), читаем при первом обращении.
     */
    val removedTracks: RemovedTracks by lazy {
        val prefs = getSharedPreferences(REMOVED_PREFS, Context.MODE_PRIVATE)
        RemovedTracks(RemovedTracks.load(prefs.getString(RemovedTracks.PREFS_KEY, null))) { order ->
            prefs.edit().putString(RemovedTracks.PREFS_KEY, RemovedTracks.save(order)).apply()
        }
    }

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
            val playable = musicCore.playable(track, fresh = fresh, safe = safe, broken = broken, pin = library.source(track.ref))
            announcer.resolved(track.ref, playable.via)?.let(::showToast)
            playable.source
        }
        // хуки `isLiked` и `resolve` зовут не с IO, а `removedTracks` читает TrackRow на главном потоке: открываем и читаем
        // заранее, а не по первому вызову оттуда
        appScope.launch(Dispatchers.IO) {
            library.liked.value
            playlists.playlists.value
            removedTracks.refs.value
        }
        PlaybackService.isLiked = { library.isLiked(it.ref) }
        PlaybackService.toggleLike = { library.toggleLike(it) }
        // читается не на главном потоке: база открывается при первом обращении
        appScope.launch(Dispatchers.Default) {
            // сердце в приложении поменяло лайк — перерисовать ♥ в уведомлении (первое значение — просто начальное)
            library.likedRefs.drop(1).collect { PlaybackService.commands.refreshLike() }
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
        private const val COLLECTIONS_FILE = "collections.json"
        private const val REMOVED_PREFS = "removed_tracks"
        private lateinit var instance: SonarApp

        /** Общее ядро сервисов: экраны и плеер ходят в сервисы только через него. */
        val music: MusicCore get() = instance.musicCore

        /** Медиатека: Любимые, 👎, «Играть из», звук и настроение треков. */
        val library: LibraryStore get() = instance.library

        /** Свои плейлисты, сохранённые альбомы и подписки. */
        val playlists: PlaylistStore get() = instance.playlists

        /** Удалённые на SoundCloud треки: ✕ в строке трека. */
        val removedTracks: RemovedTracks get() = instance.removedTracks
    }
}

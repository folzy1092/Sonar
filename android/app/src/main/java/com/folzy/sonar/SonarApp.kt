package com.folzy.sonar

import com.folzy.sonar.core.model.ServiceID

import com.folzy.sonar.playback.privateListening
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.core.share.LocalSettings

import com.folzy.sonar.core.onboarding.starterWire
import com.folzy.sonar.core.onboarding.PersistentStarterEvents
import com.folzy.sonar.app.RemoteGraph
import com.folzy.sonar.app.SocialGraph
import com.folzy.sonar.core.home.CapsuleStore
import com.folzy.sonar.core.home.HomeFeed
import com.folzy.sonar.core.home.HomeServer
import com.folzy.sonar.core.home.ReleaseNotifier
import com.folzy.sonar.core.home.capsuleStore
import com.folzy.sonar.core.home.homeSource
import com.folzy.sonar.core.library.ArtistPrefs
import com.folzy.sonar.core.library.ArtistPrefsStore
import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.folzy.sonar.core.account.AccountAPI
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.AccountStore
import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.account.CredentialSwitch
import com.folzy.sonar.core.account.CredentialSyncer
import com.folzy.sonar.core.account.DeviceInfo
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.core.account.NowPush
import com.folzy.sonar.core.account.NowPushGate
import com.folzy.sonar.core.account.NowPushTrigger
import com.folzy.sonar.core.account.NowPusher
import com.folzy.sonar.core.account.ServerAddress
import com.folzy.sonar.core.community.CommunityEqApi
import com.folzy.sonar.core.community.CommunityEqShelf
import com.folzy.sonar.core.account.ApiHttp
import com.folzy.sonar.core.account.SessionHooks
import com.folzy.sonar.core.account.PrefsPrivacyPersistence
import com.folzy.sonar.playback.wave.WaveSources
import com.folzy.sonar.core.account.PrivacyKey
import com.folzy.sonar.core.account.PrivacyStore
import com.folzy.sonar.core.account.SyncSwitch
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.account.MusicCoreCredentialHost
import com.folzy.sonar.core.community.CommunityStore
import com.folzy.sonar.core.community.GroupsStore
import com.folzy.sonar.core.dm.DMLive
import com.folzy.sonar.core.downloads.CoreDownloadFetcher
import com.folzy.sonar.core.downloads.DownloadSettings
import com.folzy.sonar.core.downloads.DownloadStore
import com.folzy.sonar.core.downloads.LikedAutoDownload
import com.folzy.sonar.core.downloads.NetworkStatus
import com.folzy.sonar.core.downloads.PrefsDownloadSettings
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.update.ApiUpdateSource
import com.folzy.sonar.core.update.ApkDownloader
import com.folzy.sonar.core.update.ApkInstaller
import com.folzy.sonar.core.update.PackageSessionInstaller
import com.folzy.sonar.core.update.PrefsUpdatePopupMemory
import com.folzy.sonar.core.update.PrefsUpdateSettings
import com.folzy.sonar.core.update.SignedUpdateReplayStore
import com.folzy.sonar.core.update.BetaRights
import com.folzy.sonar.core.update.PackageSignerCheck
import com.folzy.sonar.core.update.PrefsBuildChannels
import com.folzy.sonar.core.update.SignedUpdateVerifier
import com.folzy.sonar.core.flags.FeatureFlags
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.flags.FileFlagsStorage
import com.folzy.sonar.core.flags.RemoteFlags
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import com.folzy.sonar.core.update.ApkFiles
import com.folzy.sonar.core.update.UpdateChannels
import com.folzy.sonar.core.update.UpdateChecker
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.history.PlayHistory
import com.folzy.sonar.core.history.PlayLog
import com.folzy.sonar.core.library.RemovedTracks
import com.folzy.sonar.core.lyrics.LyricsOffsets
import com.folzy.sonar.core.lyrics.LyricsStore
import com.folzy.sonar.core.lyrics.LyricsStoreFactory
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.offline.OfflineAvailability
import com.folzy.sonar.core.onboarding.FirstSyncSignal
import com.folzy.sonar.core.onboarding.LiveOnboardingSources
import com.folzy.sonar.core.onboarding.OnboardingStore
import com.folzy.sonar.core.onboarding.PrefsOnboardingSettings
import com.folzy.sonar.core.offline.OfflineMode
import com.folzy.sonar.core.offline.PrefsOfflineFlagStore
import com.folzy.sonar.core.providers.FallbackAnnouncer
import com.folzy.sonar.core.providers.Journal
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.playable
import com.folzy.sonar.core.rooms.RoomLive
import com.folzy.sonar.core.rooms.RoomSelection
import com.folzy.sonar.core.rooms.RoomSelectionOwner
import com.folzy.sonar.core.rooms.RoomPlayback
import com.folzy.sonar.core.rooms.RoomToast
import com.folzy.sonar.core.storage.FileLibraryBackup
import com.folzy.sonar.core.storage.TrackCache
import com.folzy.sonar.core.storage.TrackCachePolicy
import com.folzy.sonar.core.storage.KeystoreSecretStore
import com.folzy.sonar.core.storage.LibraryDB
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.core.smart.SmartPlaylistStore
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.PrefsLegacyLikes
import com.folzy.sonar.core.social.CollabClient
import com.folzy.sonar.core.social.FriendsStore
import com.folzy.sonar.core.social.InboxStore
import com.folzy.sonar.core.sync.DislikesSyncAdapter
import com.folzy.sonar.core.sync.HttpSyncTransport
import com.folzy.sonar.core.sync.LikesSyncAdapter
import com.folzy.sonar.core.sync.PlaylistSyncAdapter
import com.folzy.sonar.core.sync.PrivacySyncAdapter
import com.folzy.sonar.core.sync.WaveOptionsSyncAdapter
import com.folzy.sonar.playback.wave.WaveOptionsStore
import com.folzy.sonar.core.sync.ProfileLookSyncAdapter
import com.folzy.sonar.core.account.ProfileLookStore
import com.folzy.sonar.core.sync.SyncAdapter
import com.folzy.sonar.core.sync.FolderStore
import com.folzy.sonar.core.sync.FolderSync
import com.folzy.sonar.core.sync.SyncEngine
import com.folzy.sonar.core.sync.SyncService
import com.folzy.sonar.core.sync.SyncTransport
import com.folzy.sonar.core.sync.TrackPrefsSyncAdapter
import com.folzy.sonar.core.telemetry.LaunchPlatform
import com.folzy.sonar.core.telemetry.LaunchTelemetry
import com.folzy.sonar.core.telemetry.LaunchTelemetryLive
import com.folzy.sonar.core.telemetry.ReliabilityConsent
import com.folzy.sonar.core.telemetry.TelemetryLive
import com.folzy.sonar.features.player.blend.BlendDeepLock
import com.folzy.sonar.features.widget.WidgetUpdater
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.PlaybackSnapshotStore
import com.folzy.sonar.playback.RestoreMode
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.ServiceRoomPlayer
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.WaveCache
import com.folzy.sonar.core.blend.BlendCoroutineTimer
import com.folzy.sonar.core.blend.BlendKeyNames
import com.folzy.sonar.core.blend.BlendRatings
import com.folzy.sonar.playback.blend.BlendAnalysisHub
import com.folzy.sonar.playback.blend.BlendPartyStore
import com.folzy.sonar.playback.blend.BlendPlayerBridge
import com.folzy.sonar.playback.blend.BlendRatingsFile
import com.folzy.sonar.playback.blend.BlendSetStore
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.folzy.sonar.core.update.BuildAccessState
import com.folzy.sonar.core.update.InstalledBuildGate
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// Словари и язык ставит SonarActivity при создании (`I18n.install`): язык системы мог смениться с прошлого запуска.
// Ядро сервисов — одно на приложение (на iPhone — `MusicCore.shared`). `lazy` — оно создаётся при первом обращении
// (`SonarActivity.onCreate` обращается сразу, так что фактически — при открытии окна), а не в `Application.onCreate`.
// Ключи лежат в Android Keystore: само создание его не трогает, вход читается с диска на `Dispatchers.IO` внутри `MusicCore`.
// Здесь же плеер связывается с приложением (`connectPlayer`): резерв с тостом, Любимые и «сейчас играет» на сервер.
class SonarApp : Application() {
    private val musicCoreDelegate = lazy {
        MusicCore(KeystoreSecretStore(this)).also { core ->
            configureSources(core)
            downloadScope.launch(Dispatchers.IO) {
                // Предварительная пустая запись до чтения входов с диска не является выходом.
                core.ready()
                core.status.map { status ->
                    status.soundCloud?.let { it.uid.orEmpty() } to status.yandex?.let { it.uid.orEmpty() to it.premium }
                }.distinctUntilChanged().drop(1).collect { invalidateTrackCache() }
            }
        }
    }

    val musicCore: MusicCore by musicCoreDelegate

    private fun configureSources(core: MusicCore) {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val plan = com.folzy.sonar.core.providers.FallbackPlan
        core.configure(
            soundCloudViaYandex = prefs.getBoolean("audio.sc_via_yandex", false),
            fallback = com.folzy.sonar.core.providers.FallbackSettings.parse(
                prefs.getBoolean(plan.ENABLED_KEY, true), prefs.getString(plan.ORDER_KEY, null)),
        )
    }

    internal fun refreshSourceRouting() {
        if (musicCoreDelegate.isInitialized()) configureSources(musicCore)
    }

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
        ).also {
            it.testingFree = { FreeTestMode.activeFor((accountStore.state.value as? AccountState.SignedIn)?.user?.id) }
            it.likesFull = { showToast(t("Тест Free ограничивает Любимые 500 треками. Освободи место или выключи тест.")) }
        }
    }

    /**
     * Свои плейлисты, сохранённые альбомы и подписки (`collections.json`). Файл читает первое обращение: `connectPlayer`
     * греет его на IO, чтобы экран не ждал диск.
     */
    val playlists: PlaylistStore by lazy {
        PlaylistStore(File(filesDir, COLLECTIONS_FILE)).also {
            it.roomFor = { count -> FreeTestMode.roomForPlaylist(count, accountStore.user) }
            it.importProfile = { (accountStore.state.value as? AccountState.SignedIn)?.user?.id }
            it.ownerGeneration = { accountStore.ownerGeneration.value }
            it.limited = { FreeTestMode.quotasOn((accountStore.state.value as? AccountState.SignedIn)?.user) }
        }
    }

    /** Умные плейлисты (`smart.json`): правила, не треки; в синк не ходят — как на iPhone. */
    val smartPlaylists: SmartPlaylistStore by lazy { SmartPlaylistStore(File(filesDir, SmartPlaylistStore.FILE_NAME)) }

    /** Настройки `privacy.*` (Аккаунт → Приватность): в `SharedPreferences` "settings", с сервером едут синком (`PrivacySyncAdapter`). */
    val privacy: PrivacyStore by lazy { PrivacyStore(PrefsPrivacyPersistence(getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE))) }
    @Volatile private var folderChange: (() -> Unit)? = null
    private val folderStores = mutableMapOf<String, FolderStore>()

    /** Папки относятся к медиатеке. Сброс внешнего вида и локальных настроек их не удаляет. */
    internal fun foldersFor(server: String?, user: String?): FolderStore {
        val owner = com.folzy.sonar.playback.eqLocalId(server.orEmpty() + "\u0000" + (user?.let { "u:$it" } ?: "guest"))
        return synchronized(folderStores) {
            folderStores.getOrPut(owner) {
                val prefs = getSharedPreferences("library-folders-v1.$owner", Context.MODE_PRIVATE)
                val rows = prefs.all.mapNotNull { (key, value) -> (value as? String)?.let { key to it } }.toMap()
                FolderStore(rows, { changes ->
                    val edit = prefs.edit()
                    for ((key, value) in changes) edit.putString(key, value)
                    edit.commit()
                }, { folderChange?.invoke() })
            }
        }
    }

    private val waveOptions: WaveOptionsStore by lazy { WaveOptionsStore(getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)) }

    /** Оформление профиля синхронизируется через ProfileLookSyncAdapter. */
    val profileLook: ProfileLookStore by lazy { ProfileLookStore(File(filesDir, "profile_look.json")) }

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

    /** Снимки очереди плеера для восстановления после аварии (`filesDir/player/<аккаунт>/`): файлы читает и пишет только фоновый поток. */
    val playbackSnapshots: PlaybackSnapshotStore by lazy {
        PlaybackSnapshotStore(File(filesDir, PLAYER_SNAPSHOT_DIR)) { Log.w(TAG, it) }
    }

    /** Сессия Sonar (токен, профиль, id устройства) — в Android Keystore, отдельно от токенов сервисов. */
    val sessionVault: SessionVault by lazy { SessionVault.forDevice(this) }

    /**
     * Клиент сервера Sonar. 401 и бан стирают сессию и приходят в `accountStore.sessionEnded` — обращение к нему внутри
     * лямбды происходит уже при запросе, когда оба `lazy` созданы.
     */
    val apiClient: ApiClient by lazy {
        ApiClient(sessionVault, baseUrl = ::serverBaseUrl, noActiveNetwork = { networkStatus.hasNoActiveNetwork() }, onSessionEnded = { accountStore.sessionEnded(it) })
    }

    private val publicPlaylistPrefs by lazy { getSharedPreferences("public_playlists", Context.MODE_PRIVATE) }
    internal val playlistLinks by lazy {
        com.folzy.sonar.core.share.PlaylistLinks.create(apiClient, playlists, accountStore, publicPlaylistPrefs)
    }

    private val communityEqApi by lazy { CommunityEqApi(apiClient) }

    private val communityEqShelf by lazy {
        val prefs = getSharedPreferences("community_eq_presets_v1", Context.MODE_PRIVATE)
        CommunityEqShelf(
            read = { prefs.getString(it, null) },
            write = { key, value -> prefs.edit().putString(key, value).apply() },
        )
    }

    /**
     * Аккаунт Sonar: состояние входа, ворота, события входа / выхода (`events`). Сам по себе ничего не запрашивает:
     * `start()` зовёт `connectAccount` при запуске. На события подписан `sessionHooks` (`NowPush`, `CredentialSync`).
     */
    internal val accountEpoch = java.util.concurrent.atomic.AtomicLong()

    private fun selectLocalSettings(id: String?) {
        LocalSettings.select(this, id)
        com.folzy.sonar.playback.SoundPrefs.of(this).profiles.owner(serverBaseUrl(), id)
        refreshLocalSettings()
    }

    internal fun refreshLocalSettings() {
        waveOptions.reloadProfile()
        com.folzy.sonar.playback.SoundPrefs.of(this).reloadProfile()
        com.folzy.sonar.playback.wave.WaveStore.loadMode(this)
    }

    val accountStore: AccountStore by lazy {
        AccountStore(
            vault = sessionVault,
            api = AccountAPI(apiClient),
            device = { DeviceInfo.current(this, it) },
            enabled = ::serverEnabled,
            detailedCheck = { connectivityCheck.run() },
            onboarding = { onboardingStore },
            onProfile = { user -> if (user == null) buildChannels.clear() else buildChannels.save(user.buildChannels) },
            selectLocalSettings = ::selectLocalSettings,
            onSessionBoundary = {
                accountEpoch.incrementAndGet()
                invalidateTrackCache()
                com.folzy.sonar.features.widget.WidgetLaunch.invalidate(this)
                publicPlaylistPrefs.edit().clear().apply()
                if (updateCheckerDelegate.isInitialized()) updateChecker.invalidateSource()
                com.folzy.sonar.core.share.SettingsProfileInbox.invalidate()
                if (BuildConfig.SONAR_INSTALLED_BUILD_GATE) installedBuild.invalidate()
            },
        ).also { selectLocalSettings(it.user?.id) }
    }

    /**
     * Первый запуск (docs/ONBOARDING.md): на каком шаге человек, создан ли аккаунт в потоке, ждём ли первый обмен входами.
     * `onboarding.done` и `onboarding.tips` — в `SharedPreferences` "settings", с сервером не едут (`SyncPolicy.localPrefixes`).
     */
    val starterArtistsStore by lazy {
        com.folzy.sonar.core.onboarding.StarterArtists(apiClient.starterWire(), PersistentStarterEvents(getSharedPreferences("starter_artist_events", Context.MODE_PRIVATE)),
            appScope, identity = {
                val uid = accountStore.user?.id
                val token = uid?.let(sessionVault::tokenFor)
                if (uid != null && token != null) com.folzy.sonar.core.onboarding.StarterSession(uid, token) else null
            }, online = { !OfflineFlag.isOn && accountStore.reachable.value })
    }

    val onboardingStore: OnboardingStore by lazy {
        OnboardingStore(
            sources = LiveOnboardingSources(
                account = accountStore,
                music = musicCore,
                firstSyncJob = { firstSyncSignal.job },
                firstSyncBegin = firstSyncSignal::begin,
                offlineState = OfflineFlag.state,
            ),
            settings = PrefsOnboardingSettings(getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)),
        )
    }

    /** Первый круг обмена входами после нового входа: его ждёт поток первого запуска (`OnboardingStore.refresh`). */
    private val firstSyncSignal = FirstSyncSignal()

    /** Тексты песен (A5): кэш в `cacheDir/lyrics`, сдвиги в `SharedPreferences` "lyrics"; сеть — общие клиенты. */
    val lyricsStore: LyricsStore by lazy {
        LyricsStoreFactory.create(
            cacheDir = File(cacheDir, "lyrics"),
            prefs = getSharedPreferences(LyricsOffsets.PREFS_NAME, Context.MODE_PRIVATE),
            api = apiClient,
            signedIn = { accountStore.sessionToken != null },
            isLiked = { library.isLiked(it) },
            journal = appJournal,
            pinnedDir = File(downloadsDir, "lyrics"),
            editionsDir = File(filesDir, "lyric-editions"),
            accountID = { accountStore.user?.id },
        )
    }

    private val downloadsDir: File by lazy { File(filesDir, DOWNLOADS_DIR) }

    /** Настройки «Скачать» и офлайна, пока нет общего хранилища настроек (A7 шаг 3), — `SharedPreferences` "settings". */
    val downloadSettings: DownloadSettings by lazy {
        PrefsDownloadSettings(getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE))
    }

    /** Сеть телефона: есть ли связь, безлимитная ли. Следит с `connectDownloads`. */
    val networkStatus: NetworkStatus by lazy { NetworkStatus(this) }

    private val connectivityCheck by lazy {
        com.folzy.sonar.core.net.SonarNetworkCheck(
            base = ::serverBaseUrl, offline = { OfflineFlag.isOn },
            noNetwork = { networkStatus.hasNoActiveNetwork() }, route = { networkStatus.activeRouteKey() },
        )
    }

    /**
     * Скачанные треки (A7): очередь «Скачать», `Downloads/downloads.json`, файлы, обложки. Начинать — только в безлимитной
     * сети при `storage.download_wifi_only`; в офлайн-режиме очередь держит. Текст песни кладётся в пакет к треку.
     */
    val downloads: DownloadStore by lazy {
        DownloadStore(
            fetcher = CoreDownloadFetcher(musicCore),
            directory = downloadsDir,
            scope = downloadScope,
            limitedSlot = limitedDownloadSlot,
            mayStart = { networkStatus.state.value.allowsDownloads(downloadSettings.wifiOnly) },
            owner = { accountStore.ownerGeneration.value },
        ).also { store ->
            store.onSaved = { track -> downloadScope.launch { lyricsStore.pin(track) } }
            store.onRemoved = { ref -> lyricsStore.unpin(ref) }
        }
    }

    // При смене пользователя ключ старых файлов сразу перестаёт действовать, удаление идёт на IO.
    private val cacheIdentity by lazy { getSharedPreferences("track_cache_scope", Context.MODE_PRIVATE) }
    private fun invalidateTrackCache() {
        cacheIdentity.edit().putString("session", java.util.UUID.randomUUID().toString()).apply()
        if (trackCacheDelegate.isInitialized()) trackCache.maintain()
    }

    private val trackCacheDelegate = lazy {
        val prefs = getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        TrackCache(File(cacheDir, "TrackCache"), downloadScope,
            session = { cacheIdentity.getString("session", "local").orEmpty() },
            enabled = {
                prefs.getBoolean(TrackCachePolicy.ENABLED, false) && !OfflineFlag.isOn &&
                    networkStatus.state.value.let { it.wifi && it.isUnmetered } && !com.folzy.sonar.playback.privateListening.active
            },
            limit = { TrackCachePolicy.bytes(prefs.getInt(TrackCachePolicy.LIMIT, TrackCachePolicy.DEFAULT_MB)) },
            excluded = { ref ->
                downloads.isDownloaded(ref) || waveCache.has(ref) || library.source(ref) != null || removedTracks.isMarked(ref)
            },
            busy = {
                val player = PlaybackService.state.value
                val blend = PlaybackService.blendState.value
                setOfNotNull(player.current?.ref, player.nextTrackPreview?.ref, player.queue.getOrNull(player.pos + 1)?.ref,
                    blend.current?.from, blend.current?.to, blend.next?.from, blend.next?.to)
            },
        )
    }
    internal val trackCache: TrackCache by trackCacheDelegate

    /**
     * Кэш волны без сети (A7): следующие треки волны в `filesDir/WaveCache` (не «Скачанные»), качает на безлимитной сети тем
     * же `DownloadStore`. Включён настройкой `storage.wave_offline` (по умолчанию да, как iPhone).
     */
    val waveCache: WaveCache by lazy {
        val store = DownloadStore(
            fetcher = CoreDownloadFetcher(musicCore),
            directory = File(filesDir, WAVE_CACHE_DIR),
            scope = downloadScope,
            limitedSlot = limitedDownloadSlot,
            mayStart = { networkStatus.isUnmetered },
        ).also { downloadScope.launch(Dispatchers.IO) { it.load() } }
        WaveCache(
            store = store,
            network = networkStatus.state,
            downloadedRefs = { downloads.downloaded.value.mapTo(HashSet()) { it.ref } },
            enabled = { getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE).getBoolean(WaveCache.SETTING_KEY, true) },
            scope = downloadScope,
        )
    }

    /**
     * Анализ сведения (`BlendAnalysisHub`): один на приложение, создаётся при первом обращении и сам ничего не считает —
     * только по запросу. Своего файла нет — анализ берёт скачанный / кэшированный файл трека (`downloads`, `waveCache`).
     */
    val blendHub: BlendAnalysisHub by lazy {
        val power = getSystemService(android.os.PowerManager::class.java)
        val smallHeap = Runtime.getRuntime().maxMemory() < 256L * 1024 * 1024
        BlendAnalysisHub.create(
            filesDir, cacheDir, musicCore,
            localFile = { ref -> downloads.localFile(ref) ?: waveCache.localFile(ref) },
            mayDownload = { !downloadSettings.wifiOnly || networkStatus.isUnmetered },
            limited = { smallHeap || power?.isPowerSaveMode == true },
        ).also { hub ->
            getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(blendNetworkListener)
            downloadScope.launch {
                combine(networkStatus.state, OfflineFlag.state) { network, offline -> network to offline }
                    .collect { hub.networkChanged() }
            }
            // трек для анализа: очередь плеера (снимок сервиса), потом пул «Свести в сет» и сет-билдер; сервис не держим
            hub.trackOf = BlendAnalysisHub.lookup(
                queue = { PlaybackService.queueSnapshot },
                party = { ref -> blendParty.track(ref) },
                sets = { ref -> blendSets.track(ref) },
            )
        }
    }

    // SharedPreferences хранит слабую ссылку. Слушатель живёт вместе с хабом приложения.
    private val blendNetworkListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == DownloadSettings.WIFI_ONLY_KEY || key == null) blendHub.networkChanged()
    }

    /** Оценки переходов 👍/👎 (`filesDir/blend/ratings.json`): баланс видов для планировщика, вопрос после перехода. */
    val blendRatings: BlendRatings by lazy {
        val file = BlendRatingsFile.inside(filesDir)
        BlendRatings(saved = file.load(), after = { sec, run -> BlendCoroutineTimer(appScope, sec, run) }, write = file::write).also { ratings ->
            // оценка 👍/👎 дописывается в запись перехода в суточной сводке для обучения
            ratings.onRated = { done, score -> telemetry.blendRated(done, score) }
        }
    }

    /**
     * Обезличенная суточная сводка Sonar Mix и сведения (RELEASE_1.0 §Д, `core/telemetry/`): копится в `filesDir/telemetry/daily.json`,
     * раз в сутки уходит `POST /telemetry/daily`. Копим и шлём, только пока вошли в аккаунт и включено `privacy.improve_mix`;
     * офлайн — копим, не шлём. Запускает `connectTelemetry`; хуки — волна, сведение, оценки переходов.
     */
    val telemetry: TelemetryLive by lazy {
        TelemetryLive(
            file = TelemetryLive.fileInside(filesDir),
            scope = telemetryScope,
            enabled = { privacy.improveMix() },
            signedIn = { accountStore.signedIn && !privateListening.active },
            offline = { OfflineFlag.isOn },
            version = BuildConfig.VERSION_NAME,
            send = { body -> apiClient.call("POST", "telemetry/daily", body.toJson()) },
            enabledChanges = improveMixChanges(),
            readyChanges = combine(improveMixChanges(), accountStore.state, OfflineFlag.state) { on, account, offline ->
                on && account is AccountState.SignedIn && !offline
            }.distinctUntilChanged(),
            log = { Log.w(TAG, it) },
        )
    }

    /** `system.reliability_consent` («Статистика запусков и сбоев»): по умолчанию выключено, хранится на этом устройстве. */
    val reliabilityConsent: ReliabilityConsent by lazy {
        ReliabilityConsent(getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE))
    }

    /**
     * Добровольная статистика запусков и сбоев (API.md §5ж, `core/telemetry/LaunchTelemetryLive.kt`): наблюдение запуска
     * и исход прошлого, очередь в `filesDir/telemetry/launches.json`, `POST /telemetry/launches` после старта и раз в час.
     * Только при согласии; шлём при входе и вне офлайна. Запускает `onCreate` (`start()` ставит и обработчик сбоев).
     */
    internal val launchTelemetry: LaunchTelemetryLive by lazy {
        LaunchTelemetryLive(
            queueFile = LaunchTelemetryLive.queueInside(filesDir),
            markerFile = LaunchTelemetryLive.markerInside(filesDir),
            scope = telemetryScope,
            consent = { reliabilityConsent.enabled },
            signedIn = { accountStore.signedIn },
            offline = { OfflineFlag.isOn },
            metadata = {
                LaunchTelemetry.metadata(
                    versionName = BuildConfig.VERSION_NAME,
                    versionCode = BuildConfig.VERSION_CODE,
                    channel = UpdateChannels.channel(updateSettings.channel, knownBuildChannels()),
                    release = android.os.Build.VERSION.RELEASE,
                    smallestWidthDp = LaunchPlatform.smallestWidthDp(this),
                )
            },
            exits = { LaunchPlatform.exitRecords(this) },
            sdk = android.os.Build.VERSION.SDK_INT,
            send = { batch -> apiClient.call("POST", "telemetry/launches", LaunchTelemetry.batchJson(batch)) },
            consentChanges = reliabilityConsent.state,
            readyChanges = combine(reliabilityConsent.state, accountStore.state, OfflineFlag.state) { on, account, offline ->
                on && account is AccountState.SignedIn && !offline
            }.distinctUntilChanged(),
            log = { Log.w(TAG, it) },
        )
    }

    /**
     * Дистанционное отключение функций (RELIABILITY_7 п. 6, `core/flags/RemoteFlags.kt`): подписанный документ из
     * `GET /config`, ключи решений — те же, что у обновлений; нет ключей — флаги не действуют. Запрос при запуске, после
     * выхода из офлайна и не чаще раза в 30 минут; в офлайне запросов нет. Запускает `onCreate`.
     */
    val remoteFlags: RemoteFlags by lazy {
        RemoteFlags(
            storage = FileFlagsStorage.inside(filesDir),
            verify = {
                SignedUpdateVerifier.configuration()?.let { verifier ->
                    { token: String, purpose: String -> verifier.verifiedDecisionBody(token, purpose) }
                }
            },
            fetch = {
                val field = apiClient.send("GET", "config", JsonObject.serializer())["feature_flags"] as? JsonPrimitive
                field?.takeIf { it.isString }?.content
            },
            offline = { OfflineFlag.isOn },
            log = { Log.w(TAG, it) },
        )
    }

    /** Мост сета и «Свести в сет» к плееру: очередь, позиция, настройки сведения. */
    internal val blendBridge: BlendPlayerBridge by lazy { BlendPlayerBridge(this) { blendRatings } }

    /** Сет-билдер (кривая энергии): живёт, пока открыт лист; «Играть со сведением» включает `audio.blend`. */
    val blendSets: BlendSetStore by lazy {
        BlendSetStore(
            hub = blendHub,
            enableBlend = {
                getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE).edit().putBoolean(BlendKeyNames.ENABLED, true).apply()
            },
            blendOff = { remoteFlags.isOff(FeatureFlags.BLEND) },
            deepRefused = { BlendDeepLock.refused(accountStore.user) },
        )
    }

    /** «Свести в сет» из очереди: следующий трек выбирается по плану перехода; тик зовёт `PlaybackService`. */
    val blendParty: BlendPartyStore by lazy {
        BlendPartyStore(
            engine = blendBridge,
            hub = blendHub,
            isOffline = { offlineMode.isOn },
            availableOffline = { offlineAvailability.isAvailableOffline(it) },
        )
    }

    /** Что играет без сети: скачанное и кэш волны. */
    val offlineAvailability: OfflineAvailability by lazy {
        OfflineAvailability(isDownloaded = downloads::isDownloaded, downloaded = { downloads.downloaded.value }).also {
            it.addSource(has = waveCache::has, tracks = { waveCache.tracks })
            it.addSource(has = trackCache::has, tracks = trackCache::tracks)
        }
    }

    /**
     * Офлайн-режим (`general.offline`). Флаг уже поднят `OfflineMode.restore` в `onCreate`; здесь — переключение: синк и
     * очередь «Скачать» подхватывают смену (`onChanged`).
     */
    val offlineMode: OfflineMode by lazy {
        OfflineMode(
            store = PrefsOfflineFlagStore(getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)),
            availability = offlineAvailability,
            suggestEnabled = { downloadSettings.offlineSuggest },
            onChanged = ::offlineChanged,
        )
    }

    /**
     * Журнал прослушиваний для «Статистики» (`plays.json`) и история с сигналами вкуса (`history.json`) — A6. Файлы читает
     * первое обращение: `connectPlayer` греет их на IO. Пишет плеер (`PlaybackService`, `ListeningRecorder`).
     */
    val playLog: PlayLog by lazy {
        PlayLog(File(filesDir, PlayLog.FILE_NAME), owner = {
            PlayLog.profileKey(serverBaseUrl(), (accountStore.state.value as? AccountState.SignedIn)?.user?.id)
        })
    }
    val playHistory: PlayHistory by lazy {
        PlayHistory(File(filesDir, PlayHistory.FILE_NAME), log = playLog, generation = { accountStore.ownerGeneration.value })
            .also { history ->
                syncScope.launch {
                    combine(accountStore.state, playLog.editVersion) { _, _ -> suggestionSource() }
                        .distinctUntilChanged().collect {
                            history.refreshOwner()
                            invalidateSuggestions()
                        }
                }
            }
    }

    /** Уровни артистов «Чаще / Реже / Никогда» (`wave.artist_prefs`); синка настроек на Android пока нет — только локально. */
    val artistPrefs: ArtistPrefsStore by lazy {
        val prefs = getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        ArtistPrefsStore(prefs.getString(ArtistPrefs.KEY, null)) { prefs.edit().putString(ArtistPrefs.KEY, it).apply() }
    }

    /** Серверные блоки Главной: чарты Sonar и «Продолжить с другого устройства». */
    val homeServer: HomeServer by lazy { HomeServer(apiClient, signedIn = { sessionVault.token != null }) }

    /** Один активный профиль и отдельные файлы его подборок. Старые общие кэши не имеют владельца. */
    private class Suggestions(
        val platform: com.folzy.sonar.core.model.ServiceID?, val source: PlayLog.Source, val scope: CoroutineScope, val feed: HomeFeed, val capsule: CapsuleStore,
    )

    private val suggestionsLock = Any()
    private var suggestions: Suggestions? = null

    private fun suggestionSource() = playLog.source(accountStore.ownerGeneration.value)

    private fun invalidateSuggestions() = synchronized(suggestionsLock) {
        val old = suggestions ?: return@synchronized
        if (old.source == suggestionSource() && old.platform == WaveSources.platform.value) return@synchronized
        old.feed.invalidate()
        old.capsule.invalidate()
        old.scope.cancel()
        suggestions = null
    }

    private fun activeSuggestions(): Suggestions = synchronized(suggestionsLock) {
        invalidateSuggestions()
        suggestions?.let { return it }
        val source = suggestionSource()
        val platform = WaveSources.platform.value
        val current = { source == suggestionSource() && platform == WaveSources.platform.value }
        val key = com.folzy.sonar.playback.eqLocalId(requireNotNull(source.profile)) + (platform?.let { "." + it.raw } ?: "")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val feed = HomeFeed(
            source = musicCore.homeSource(), platform = platform,
            liked = { library.liked.value },
            recent = { playHistory.recommendationRecent() },
            disliked = library.disliked,
            taste = { playHistory.taste(it) },
            scope = scope,
            file = File(filesDir, "home.$key.json"), edits = source.edits, current = current,
        )
        val capsule = capsuleStore(
            File(filesDir, "capsule.$key.json"), library, feed, playHistory, playLog, artistPrefs, source.edits, current,
        )
        Suggestions(platform, source, scope, feed, capsule).also { suggestions = it }
    }

    val homeFeed: HomeFeed get() = activeSuggestions().feed
    val capsule: CapsuleStore get() = activeSuggestions().capsule

    /**
     * Обновления (A8): настройки `update.*`, проверка ленты сервера и установка APK. Проверку запускает `connectAccount`:
     * канал берётся из `build_channels` аккаунта, поэтому к ленте идём, когда аккаунт уже прочитан.
     */
    val updateSettings: PrefsUpdateSettings by lazy { PrefsUpdateSettings(getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)) }

    /**
     * `build_channels` последнего успешного `/me` (docs/UPDATE_CHANNELS.md): «Только мне» виден, даже когда сервер лежит;
     * выход стирает. Списка ещё нет (первый запуск после обновления) — профиль с диска.
     */
    val buildChannels: PrefsBuildChannels by lazy { PrefsBuildChannels(getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)) }
    private fun knownBuildChannels(): List<String>? = buildChannels.channels.value ?: accountStore.user?.buildChannels

    /** Бета: права заново с сервера (`/me`) перед каждой проверкой; не ответил — проверка беты не удалась. */
    private suspend fun betaRights(): BetaRights {
        val store = accountStore
        if (!store.signedIn) return BetaRights.Known(null)
        return try {
            store.refreshMe()
            BetaRights.Known(store.user?.buildChannels)
        } catch (_: ApiError) {
            // 401 или бан уже закрыли сессию: прав нет; иначе сервер не ответил
            if (store.user == null) BetaRights.Known(null) else BetaRights.Unreachable
        }
    }
    private val signedUpdateReplay by lazy { SignedUpdateReplayStore(this) }
    private val signedUpdateApi by lazy {
        ApiClient(
            sessionVault,
            baseUrl = ::serverBaseUrl,
            client = ApiHttp.client.newBuilder().followRedirects(false).followSslRedirects(false).build(),
            noActiveNetwork = { networkStatus.hasNoActiveNetwork() },
            onSessionEnded = { accountStore.sessionEnded(it) },
        )
    }
    private val signedUpdatesRequired: Boolean
        get() = BuildConfig.SONAR_UPDATE_CI_PUBLIC_KEYS.isNotBlank() || BuildConfig.SONAR_UPDATE_DECISION_PUBLIC_KEYS.isNotBlank()

    private val updateCheckerDelegate = lazy {
        UpdateChecker(
            source = ApiUpdateSource({ apiClient }, { signedUpdateApi }, { installedAccessApi }),
            settings = updateSettings,
            memory = PrefsUpdatePopupMemory(getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)),
            installedBuild = BuildConfig.VERSION_CODE,
            allowedChannels = ::knownBuildChannels,
            lang = { I18n.lang.code },
            verifier = SignedUpdateVerifier::configuration,
            accountId = { accountStore.user?.id },
            acceptDecision = signedUpdateReplay::accept,
            sessionToken = { sessionVault.token },
            betaRights = ::betaRights,
            diagnoseConnection = { connectivityCheck.run() },
            diagnosisScope = appScope,
            sessionEpoch = accountEpoch::get,
        )
    }

    val updateChecker: UpdateChecker by updateCheckerDelegate

    /** Скачивание APK без общего лимита на вызов (файл в десятки МБ на медленной сети) и передача установщику. */
    val apkInstaller: ApkInstaller by lazy {
        val client = Http.client.newBuilder().callTimeout(0, java.util.concurrent.TimeUnit.SECONDS).build()
        ApkInstaller(
            downloader = ApkDownloader(client, File(cacheDir, ApkFiles.DIRECTORY), signedUpdatesRequired),
            system = PackageSessionInstaller(this),
            scope = appScope,
            installedBuild = BuildConfig.VERSION_CODE,
            refreshRelease = updateChecker::freshRelease,
            signedOnly = signedUpdatesRequired,
            acceptDecision = { verified ->
                signedUpdateReplay.accept(verified, accountStore.user?.id, updateChecker.channel(), BuildConfig.VERSION_CODE)
            },
            sessionToken = { sessionVault.token },
            currentOrigin = updateChecker::origin,
            refreshBound = updateChecker::freshBoundRelease,
            signerCheck = PackageSignerCheck(this),
        )
    }

    private fun restrictedUpdateApi(callTimeoutSeconds: Long? = null): ApiClient {
        val client = ApiHttp.client.newBuilder().followRedirects(false).followSslRedirects(false)
        if (callTimeoutSeconds != null) client.callTimeout(callTimeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
        return ApiClient(sessionVault, baseUrl = { InstalledBuildGate.trustedApi(serverBaseUrl()) },
            client = client.build(), noActiveNetwork = { networkStatus.hasNoActiveNetwork() }, onSessionEnded = { accountStore.sessionEnded(it) })
    }

    private val installedAccessApi by lazy { restrictedUpdateApi() }
    private val installedGateApi by lazy { restrictedUpdateApi(callTimeoutSeconds = 12) }

    internal val installedBuild by lazy {
        // Not included in settings sync/backup. Single app installation, official API origin and exact build only.
        val prefs = getSharedPreferences("installed_public_release", Context.MODE_PRIVATE)
        val key = "${InstalledBuildGate.OFFICIAL_API}:android-build-${BuildConfig.VERSION_CODE}"
        InstalledBuildGate(BuildConfig.SONAR_INSTALLED_BUILD_GATE, BuildConfig.VERSION_CODE, prefs.getBoolean(key, false),
            { yes -> prefs.edit().putBoolean(key, yes).apply() }, android.os.SystemClock::elapsedRealtime, System::currentTimeMillis)
    }

    internal fun checkInstalledBuild() {
        if (!BuildConfig.SONAR_INSTALLED_BUILD_GATE) return
        val gate = installedBuild
        if (gate.state.value is BuildAccessState.Public) return
        (gate.state.value as? BuildAccessState.Private)?.let(gate::expire)
        val req = gate.begin()
        appScope.launch(Dispatchers.IO) {
            if (InstalledBuildGate.trustedApi(serverBaseUrl()) == null) { gate.reject(req); return@launch }
            val user = accountStore.user?.id
            val token = user?.let(sessionVault::tokenFor)
            if (OfflineFlag.isOn) { gate.fail(req); return@launch }
            try {
                val reply = installedGateApi.installedBuildAccess(BuildConfig.VERSION_CODE, token)
                if (user == accountStore.user?.id && token == user?.let(sessionVault::tokenFor))
                    gate.accept(req, token != null, reply)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: ApiError) {
                if (error.kind == ApiError.Kind.NETWORK && error.detail in setOf(
                        "офлайн-режим", "DNS", "нет соединения с узлом", "таймаут", "связь оборвалась"))
                    gate.fail(req)
                else gate.reject(req)
            } catch (_: Exception) { gate.reject(req) }
        }
    }

    private fun connectBuildGate() {
        if (!BuildConfig.SONAR_INSTALLED_BUILD_GATE) return
        checkInstalledBuild()
        appScope.launch {
            installedBuild.state.collectLatest { value ->
                if (value is BuildAccessState.Private) {
                    // Independent of the request or changing device clock.
                    while (isActive) {
                        val remaining = minOf(value.deadline - android.os.SystemClock.elapsedRealtime(),
                            value.wallDeadline - System.currentTimeMillis())
                        if (remaining <= 0) break
                        delay(remaining)
                    }
                    installedBuild.expire(value)
                }
            }
        }
        appScope.launch { OfflineFlag.state.drop(1).collect { checkInstalledBuild() } }
        appScope.launch {
            while (isActive) {
                delay(InstalledBuildGate.RECHECK_MS)
                if (installedBuild.state.value !is BuildAccessState.Public) checkInstalledBuild()
            }
        }
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val limitedDownloadSlot = com.folzy.sonar.core.downloads.DownloadSlots()
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val telemetryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // обмен входами читает ключи из Keystore каждый цикл — не на главном потоке
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val announcer = FallbackAnnouncer { key, params -> t(key, params) }
    private val nowPushTrigger = NowPushTrigger()
    private val nowPusher = NowPusher(scope = appScope, log = { Log.w(TAG, it) })

    /** Журнал приложения (logcat): обмен входами и синк. */
    private val appJournal = object : Journal {
        override fun note(text: String) {
            Log.i(TAG, text)
        }

        override fun warn(text: String) {
            Log.w(TAG, text)
        }
    }

    /** Входы в сервисы на всех устройствах: ключи `MusicCore` ↔ сервер. Создаётся при первом входе. */
    private val credentialSyncer: CredentialSyncer by lazy {
        CredentialSyncer(MusicCoreCredentialHost(musicCore), apiClient, sessionVault, appJournal, onRoundDone = firstSyncSignal::finish)
    }

    /**
     * Синк медиатеки с сервером (`SyncService`): Любимые, 👎, настройки треков, плейлисты, альбомы и подписки. Создаётся при
     * первом входе (на IO: открывает базу и читает журнал); журнал — `filesDir/sync.json`. Транспорт есть, только пока есть
     * сессия и не офлайн-режим: без них синк не стартует и не делает запросов.
     */
    private val syncServiceDelegate = lazy {
        SyncService(
            scope = syncScope,
            makeEngine = ::makeSyncEngine,
            transport = ::syncTransport,
            attach = { onChange ->
                library.onChange = onChange
                playlists.onChange = onChange
                privacy.onChange = onChange
                profileLook.onChange = onChange
                waveOptions.onChange = onChange
                folderChange = onChange
            },
            detach = {
                library.onChange = null
                playlists.onChange = null
                privacy.onChange = null
                profileLook.onChange = null
                waveOptions.onChange = null
                folderChange = null
            },
            log = appJournal,
        )
    }
    private val syncService: SyncService by syncServiceDelegate

    private val syncSwitch = object : SyncSwitch {
        override fun start() = syncService.start()

        // выход создаёт службу, даже если синк не поднимался: журнал и очередь прошлого аккаунта сбрасываются в любом случае
        override fun stopAndForget() {
            syncService.stopAndForget()
            // `privacy.*` — копия настроек аккаунта: движок уже отцеплен (onChange снят), стираем без отправки; после входа pull вернёт настоящие
            privacy.clear()
            waveOptions.clear()
            profileLook.clear()
        }
    }

    private fun makeSyncEngine(): SyncEngine {
        val now = System::currentTimeMillis
        // артист для 👎 берём из лайков и плейлистов (истории прослушиваний на Android ещё нет)
        val artist: (String) -> String? = { ref ->
            library.liked.value.firstOrNull { it.ref == ref }?.artist
                ?: playlists.playlists.value.asSequence().flatMap { it.tracks }.firstOrNull { it.ref == ref }?.artist
        }
        val adapters: List<SyncAdapter> = listOf(
            LikesSyncAdapter(library, playlists, now),
            DislikesSyncAdapter(library, artist, now),
            TrackPrefsSyncAdapter(library),
            PlaylistSyncAdapter(playlists, now),
            FolderSync(foldersFor(apiClient.currentBase(), accountStore.user?.id),
                ProfileLookSyncAdapter(profileLook, WaveOptionsSyncAdapter(waveOptions, PrivacySyncAdapter(privacy)))),
        )
        return SyncEngine(
            deviceId = sessionVault.deviceId,
            adapters = adapters,
            file = File(filesDir, SYNC_FILE),
            blobDir = File(filesDir, SYNC_BLOBS),
            now = now,
            log = appJournal,
        )
    }

    /** Сервер Sonar главнее; без него — ПК, привязанный пультом, по Wi‑Fi (`app/RemoteGraph`); иначе никого. */
    private fun syncTransport(): SyncTransport? {
        val serverReady = serverEnabled() && accountStore.sessionToken != null
        RemoteGraph.syncTransportOrNull(serverReady)?.let { return it }
        return if (OfflineFlag.isOn || !serverReady) null else HttpSyncTransport(apiClient)
    }

    private val credentialSwitch = object : CredentialSwitch {
        override fun start() = credentialSyncer.start(syncScope)

        override fun signedIn() = credentialSyncer.onSignedIn()

        override fun signedOut() {
            firstSyncSignal.clear()
            credentialSyncer.onSignedOut()
            credentialSyncer.stop()
        }
    }

    /** Подборка доступна после обмена с сервером в том же открытом профиле. */
    private fun roomAccessOwner(): RoomSelectionOwner? {
        val user = (accountStore.state.value as? AccountState.SignedIn)?.user ?: return null
        val sync = syncService.status.value
        if (OfflineFlag.isOn || !accountStore.reachable.value || sync.target != "server" ||
            sync.lastSyncAt == null || sync.lastError != null) return null
        return RoomSelectionOwner(user.username, accountStore.ownerGeneration.value, privacy.roomMark() ?: return null,
            privateListening.mark() ?: return null, serverBaseUrl() ?: return null)
    }

    /** Друзья, входящие, ЛС, «Сообщество», группы — в одном месте (`app/SocialGraph`). */
    private val social: SocialGraph by lazy {
        SocialGraph(
            notifyReactions = { PrivacyKey.notificationEnabled(privacy.values.value[PrivacyKey.NOTIFY_REACTIONS]) },
            api = { apiClient },
            scope = syncScope,
            filesDir = filesDir,
            hasSession = { accountStore.sessionToken != null },
            sessionToken = { accountStore.sessionToken },
            ownerGeneration = { accountStore.ownerGeneration.value },
            username = { accountStore.user?.username },
            baseUrl = ::serverBaseUrl,
            syncNow = { syncService.syncNow() },
            startsInForeground = { ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
            log = { Log.w(TAG, it) },
            music = { musicCore },
            library = { library },
            roomFollower = { live ->
                live.selection = RoomSelection(
                    access = ::roomAccessOwner,
                    removed = { removedTracks.refs.value },
                    cached = { library.liked.value + downloads.downloaded.value },
                    save = { owner, title, tracks ->
                        accountStore.withCurrentOwner(owner.generation) {
                            roomAccessOwner() == owner && tracks.none { it.ref in removedTracks.refs.value } &&
                                playlists.createPrivate(title, tracks, privacy::toggleHiddenPlaylist) != null
                        } == true
                    },
                )
                live.hostBlendAllowed = { !remoteFlags.isOff(FeatureFlags.BLEND) && SonarDeep.mine(account.user).deep }
                RoomPlayback(
                    blendReady = live::blendReady,
                    player = ServiceRoomPlayer(ensureService = PlayerController::ensureService),
                    resolve = live::track,
                    serverNow = live::now,
                    scope = appScope,
                )
            },
        )
    }

    /** Что включать при входе и выключать при выходе: «сейчас играет», обмен входами, музыка при блокировке. */
    private val sessionHooks: SessionHooks by lazy {
        SessionHooks(
            deviceId = { sessionVault.deviceId },
            send = SessionHooks.nowPushSender(apiClient),
            credentials = credentialSwitch,
            stopPlayback = ::pausePlayback,
            sync = syncSwitch,
            resetLyrics = { lyricsStore.reset() },
            resetSocial = social::resetSocial,
            dm = social.dm,
            resetCommunity = social::resetCommunity,
            resetPlayback = ::forgetPlayback,
            adoptPlayback = ::adoptPlayback,
        )
    }

    override fun onCreate() {
        super.onCreate()
        Actions.start(noBackupFilesDir, BuildConfig.VERSION_CODE, android.os.Process.myPid()) { pid, started ->
            if (android.os.Build.VERSION.SDK_INT < 30) return@start null
            val manager = getSystemService(android.app.ActivityManager::class.java) ?: return@start null
            val last = manager.getHistoricalProcessExitReasons(packageName, pid, 1).firstOrNull()
                ?: return@start null
            if (last.pid != pid || last.timestamp < started) return@start null
            when (last.reason) {
                android.app.ApplicationExitInfo.REASON_CRASH -> ExitCause.CRASH
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> ExitCause.NATIVE_CRASH
                android.app.ApplicationExitInfo.REASON_ANR -> ExitCause.ANR
                else -> null
            }
        }
        instance = this
        WaveSources.configure(getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE).getString(WaveSources.PLATFORM_KEY, null))
        // офлайн-флаг — самым первым делом, до любого сетевого запроса (docs/OFFLINE.md §4.1)
        OfflineMode.restore(PrefsOfflineFlagStore(getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)))
        // аккаунт — первым: его чтение Keystore идёт на IO и должно начаться раньше, чем окно дойдёт до `SonarApp.account`
        connectAccount()
        connectBuildGate()
        // загрузки — сразу следом: `DownloadStore.load()` читает индекс и проверяет файлы на IO, пока окно и плеер
        // доходят до `SonarApp.downloads`
        connectDownloads()
        connectPlayer()
        connectTelemetry()
        startLaunchTelemetry()
        startRemoteFlags()
        RemoteGraph.init(this, notice = ::showToast)
        FreeTestMode.notice = ::showToast
        connectLifecycle()
        // новинки исполнителей: проверка при открытии (раз в 3 ч) и фоновая задача WorkManager
        ReleaseNotifier.start(this)
        appScope.launch(Dispatchers.IO) { lyricsStore.prune() }
    }

    /**
     * Скачанное и офлайн (A7): очередь «Скачать» продолжается с запуска; смена сети будит её и автоскачивание Любимых;
     * пропажа сети — плашка «включить офлайн» (`OfflineMode.networkChanged`). Всё на IO: читает `downloads.json` и базу.
     * Диск читает `DownloadStore.load()` на IO (не конструктор): пока он не кончил, экраны видят пустой список и «не скачан».
     */
    private fun connectDownloads() {
        appScope.launch(Dispatchers.IO) {
            try {
                // первым делом — оба хранилища: `load()` читает диск (индекс, `exists` по записям, чистка `.part`)
                val store = downloads
                store.schedule(networkStatus.state.value.limited, null)
                store.load()
                waveCache
                runCatching { trackCache.load() }
                launch {
                    PlaybackService.state.map { it.current?.ref to it.nextTrackPreview?.ref }.distinctUntilChanged().drop(1)
                        .collect { trackCache.maintainIfNeeded() }
                }
                launch { library.sources.drop(1).collect { trackCache.maintain() } }
                launch { downloads.downloaded.drop(1).collect { trackCache.maintain() } }
                launch { com.folzy.sonar.playback.privateListening.state.drop(1).collect { trackCache.maintain() } }
                launch { OfflineFlag.state.drop(1).collect { trackCache.maintain() } }
                launch { networkStatus.state.map { it.wifi && it.isUnmetered }.distinctUntilChanged().drop(1).collect { trackCache.maintain() } }
                val offline = offlineMode
                val network = networkStatus
                network.start()
                launch {
                    network.state.map { it.isOnline }.distinctUntilChanged().collect { offline.networkChanged(it) }
                }
                val heldForAudio = kotlinx.coroutines.flow.MutableStateFlow(false)
                launch {
                    PlaybackService.state.map { it.isLoading || it.waitingForAudio }.distinctUntilChanged().collectLatest { waiting ->
                        if (waiting) delay(750)
                        store.audioWaiting(waiting)
                        heldForAudio.value = waiting
                    }
                }
                launch {
                    combine(heldForAudio, store.paused) { audio, paused -> audio || paused }
                        .distinctUntilChanged().collect { waveCache.audioWaiting(it) }
                }
                launch {
                    val playback = PlaybackService.state.map {
                        (it.isLoading || it.waitingForAudio) to it.nextTrackPreview?.ref.takeIf { _ -> it.lyricsLoop == null }
                    }.distinctUntilChanged()
                    combine(network.state, playback) { route, player ->
                        (route.limited || player.first) to player.second
                    }.distinctUntilChanged().collect { (limited, next) ->
                        store.schedule(limited, next)
                    }
                }
                launch {
                    // мобильная сеть вернулась — `isUnmetered` не меняется, поэтому следим и за самой связью
                    network.state.map { it.isOnline to it.isUnmetered }.distinctUntilChanged().collect {
                        store.resume()
                        fillLikedDownloads()
                    }
                }
                launch { accountStore.ownerGeneration.collect { store.accountChanged() } }
                launch { library.liked.collect { fillLikedDownloads() } }
                store.resume()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.w(TAG, "запуск загрузок не прошёл: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun fillLikedDownloads() {
        LikedAutoDownload.fill(library.liked.value, downloads, downloadSettings, networkStatus.isUnmetered)
    }

    /**
     * Офлайн включили / выключили (флаг уже записан). Включили — синк стоп, начатые загрузки обрываются и ждут в очереди;
     * выключили — синк снова (если вошли), очередь и автоскачивание продолжаются.
     */
    private fun offlineChanged(isOn: Boolean) {
        social.syncInboxPolling()
        if (isOn) {
            if (syncServiceDelegate.isInitialized()) syncService.stop()
            downloads.interruptAll()
            return
        }
        // без сервера и ПК транспорта нет — `start` сам остановит цикл (как iOS `OfflineMode`); выбор ПК читает Keystore — не на главном
        syncScope.launch(Dispatchers.IO) { syncService.start() }
        downloads.resume()
        fillLikedDownloads()
    }

    /**
     * Приложение на переднем плане или нет — по процессу, а не по окну (поворот экрана «возвратом» не считается). Вернулись:
     * синк меняется сразу, не ждёт круга цикла (до 2 минут), и заново спрашиваем сервер (ворота входа). Ушли — досылаем своё.
     * Первый вход на передний план (запуск) сервер уже спрашивает `accountStore.start()`.
     */
    private fun connectLifecycle() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            private var launched = false

            override fun onStart(owner: LifecycleOwner) {
                val recheckServer = launched
                launched = true
                social.appForeground(true)
                RemoteGraph.appForeground()
                // синхронно, как и `setForeground(false)` в onStop: запоздавшая IO-корутина не включит ЛС в фоне
                social.dmForeground(true)
                appScope.launch(Dispatchers.IO) {
                    try {
                        syncService.appBecameActive()
                        if (recheckServer) {
                            accountStore.checkServer()
                            updateChecker.checkIfStale()
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        Log.w(TAG, "возврат в приложение: ${error.javaClass.simpleName}")
                    }
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                social.appForeground(false)
                // ушли в фон — процесс могут убить: снимок очереди на диск сейчас
                PlaybackService.commands.flushSnapshot()
                if (syncServiceDelegate.isInitialized()) syncService.appWillLeave()
                // в фоне сокет ЛС закрыт и опроса нет; вернулись — `onStart` поднимет заново
                social.dmForeground(false)
            }
        })
    }

    /**
     * Аккаунт Sonar на старте (в фоне, на IO: хранилище сессии — Keystore): подписка на вход / выход и `start()`. Подписка —
     * раньше `start()`: событие восстановленной сессии уходит только тем, кто уже подписан. Сбой запуска не роняет
     * приложение — строка в журнал; без сети `start()` и так не бросает.
     * Конструктор `AccountStore` читает токен и профиль из Keystore (сессия видна сразу, без мигания ворот), а `deviceId` —
     * из него же: оба прогреваются здесь. Окно, дошедшее до `SonarApp.account` раньше, ждёт тот же `lazy`, а не создаёт второй.
     */
    private fun connectAccount() {
        appScope.launch(Dispatchers.IO) {
            try {
                val store = accountStore
                store.deviceId
                val hooks = sessionHooks
                launch(start = CoroutineStart.UNDISPATCHED) {
                    store.events.collect { event ->
                        checkInstalledBuild()
                        try {
                            hooks.handle(event)
                        } catch (error: Exception) {
                            Log.w(TAG, "событие аккаунта не обработано: ${error.javaClass.simpleName}")
                        }
                    }
                }
                appScope.launch(Dispatchers.IO) { playlistLinks.observe(playlists, store) }
                store.start()
                // профиль свежий (`build_channels`) — можно спрашивать ленту обновлений
                updateChecker.startAutomatic(appScope)
                apkInstaller.cleanUp()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.w(TAG, "запуск аккаунта Sonar не прошёл: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun improveMixChanges() = privacy.values.map { PrivacyKey.improveMix(it[PrivacyKey.IMPROVE_MIX]) }.distinctUntilChanged()

    /** Сводка для обучения Sonar Mix и сведения: первая отправка через ~30 с после каждого перехода в «можно слать», дальше раз в час; слежение за `privacy.improve_mix`. */
    private fun connectTelemetry() {
        appScope.launch(Dispatchers.IO) {
            try {
                telemetry.start()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.w(TAG, "запуск сводки для обучения не прошёл: ${error.javaClass.simpleName}")
            }
        }
    }

    /** Единственная точка запуска статистики запусков: обработчик сбоев ставится сразу, остальное — на IO. */
    private fun startLaunchTelemetry() {
        try {
            launchTelemetry.start()
        } catch (error: Exception) {
            Log.w(TAG, "запуск статистики запусков не прошёл: ${error.javaClass.simpleName}")
        }
    }

    /** Единственная точка запуска флагов функций: сохранённое читается сразу, запросы — на IO после выхода из офлайна. */
    private fun startRemoteFlags() {
        try {
            remoteFlags.start(telemetryScope, OfflineFlag.state.map { !it }.distinctUntilChanged())
        } catch (error: Exception) {
            Log.w(TAG, "запуск флагов функций не прошёл: ${error.javaClass.simpleName}")
        }
    }

    /** Блокировка аккаунта: музыку останавливаем — играет, грузится или нет (команды плееру идут на главный поток сами). */
    private fun pausePlayback() {
        PlaybackService.commands.pause()
    }

    /** Если сервис уже закрыт, перенос идёт за его последней записью и до следующего чтения. */
    private fun adoptPlayback() {
        val id = accountStore.user?.id
        PlaybackService.commands.adoptAccount {
            playbackSnapshots.enqueue {
                if (id != null && PlaybackService.restoreMode(this) != RestoreMode.NONE) {
                    playbackSnapshots.adoptLocal(id)
                } else playbackSnapshots.clear(PlaybackService.LOCAL_ACCOUNT)
            }
        }
    }

    /** Не запускаем вторую очистку параллельно с записью очереди следующего слушателя. */
    private fun forgetPlayback() {
        PlaybackService.commands.forgetQueue { playbackSnapshots.enqueue { playbackSnapshots.clearAll() } }
    }

    /**
     * Хуки `PlaybackService` (см. KDoc сервиса, п. 4). Резерв включён с порядком по умолчанию — `MusicCore.configure` не
     * нужен, пока нет настроек (A7). Сервис может подняться раньше окна, поэтому хуки ставятся в `Application.onCreate`.
     */
    private fun connectPlayer() {
        val playbackPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        PlaybackService.resolve = { track, fresh, safe, broken ->
            val owner = accountStore.ownerGeneration.value
            val pin = library.source(track.ref)
            val edition = playbackPrefs.getBoolean("service.yandex.censor_tracks", false)
            fun current() = owner == accountStore.ownerGeneration.value && pin == library.source(track.ref) && !OfflineFlag.isOn &&
                (!track.ref.startsWith("ym:") || edition == playbackPrefs.getBoolean("service.yandex.censor_tracks", false))
            val playable = musicCore.playable(track, fresh = fresh, safe = safe, broken = broken, pin = pin,
                censorYandex = { playbackPrefs.getBoolean("service.yandex.censor_tracks", false) }, routeCurrent = ::current)
            currentCoroutineContext().ensureActive()
            if (current()) {
                // Provider IDs only, never URL, credentials, title or audio.
                fun yandexId(ref: String?): String? = ref?.takeIf { it.startsWith("ym:") }?.drop(3)
                    ?.takeIf { it.length in 1..20 && it.all { c -> c in '0'..'9' } }
                yandexId(track.ref)?.let { selected ->
                    val alternate = playable.via?.takeIf { it.from == ServiceID.Ym && it.service == ServiceID.Ym }
                    val actual = if (playable.via == null) selected else yandexId(alternate?.ref) ?: "other"
                    val reason = if (alternate != null) "verified_alternate" else if (playable.via != null) "other_service" else "selected_recording"
                    Log.i(TAG, "ym edition selected=$selected actual=$actual reason=$reason censor=$edition")
                }
                announcer.resolved(track.ref, playable.via)?.let(::showToast)
            }
            playable.playbackSource
        }
        // хуки `isLiked` и `resolve` зовут не с IO, а `removedTracks` читает TrackRow на главном потоке: открываем и читаем
        // заранее, а не по первому вызову оттуда
        appScope.launch(Dispatchers.IO) {
            library.liked.value
            playlists.playlists.value
            removedTracks.refs.value
            playHistory.recent.value
        }
        PlaybackService.isLiked = { library.isLiked(it.ref) }
        PlaybackService.toggleLike = { library.toggleLike(it) }
        // читается не на главном потоке: база открывается при первом обращении
        appScope.launch(Dispatchers.Default) {
            // сердце в приложении поменяло лайк — перерисовать ♥ в уведомлении (первое значение — просто начальное)
            library.likedRefs.drop(1).collect { PlaybackService.commands.refreshLike() }
        }
        // виджет «Домой» следит за плеером с запуска процесса, а не только пока открыто окно (музыка идёт и в фоне)
        WidgetUpdater.connect(this)
        appScope.launch {
            PlaybackService.state.collect { state ->
                // трек итогов — не «сейчас играет»: ни тоста, ни сервера (как iOS)
                if (state.isRecap) return@collect
                announcer.currentChanged(state.current?.ref)?.let(::showToast)
                pushNowPlaying(state)
            }
        }
    }

    /** «Сейчас играет» на сервер — только когда вошли в аккаунт Sonar (A4) и не в офлайне. */
    private fun pushNowPlaying(state: PlaybackState) {
        fun valid() = privateListening.publicSince(state.visibilityMark) &&
            state.accountGeneration == PlaybackCommands.accountGeneration && !OfflineFlag.isOn
        if (!valid()) return
        val send = NowPushGate.sender ?: return
        val deviceId = NowPushGate.deviceId ?: return
        if (OfflineFlag.isOn) return
        val now = System.currentTimeMillis()
        if (!nowPushTrigger.shouldPush(state, now)) return
        // звук идёт с другого сервиса (резерв) — сервер узнает, с какого (`played`, docs/API.md, PlayerState)
        val ref = state.current?.ref
        val played = NowPush.played(ref, ref?.let { musicCore.fallbackState.route(it) })
        val body = NowPush.state(state, deviceId, now, played)
        // отправка не держит сбор состояний: пока идёт запрос, `NowPusher` копит и шлёт только последнее
        appScope.launch {
            if (valid()) nowPusher.submit(body) {
                if (valid() && NowPushGate.sender === send && deviceId == NowPushGate.deviceId) send(it)
            }
        }
    }

    // Настроек сервера на Android ещё нет (A7: `server.enabled`, `server.url`) — пока сервер включён, адрес по умолчанию.
    private fun serverEnabled(): Boolean = true

    private fun serverBaseUrl(): String? = if (serverEnabled()) ServerAddress.resolve(null) else null

    private fun showToast(text: String) {
        mainHandler.post { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
    }

    companion object {
        internal fun announceShared(ref: String, via: com.folzy.sonar.core.providers.FallbackVia?) {
            instance.announcer.resolved(ref, via)?.let(instance::showToast)
        }

        private const val TAG = "SonarApp"
        private const val COLLECTIONS_FILE = "collections.json"
        private const val PLAYER_SNAPSHOT_DIR = "player"
        private const val SYNC_FILE = "sync.json"
        private const val SYNC_BLOBS = "sync-blobs"
        private const val REMOVED_PREFS = "removed_tracks"
        private const val DOWNLOADS_DIR = "Downloads"
        private const val WAVE_CACHE_DIR = "WaveCache"
        private lateinit var instance: SonarApp
        private const val SETTINGS_PREFS = "settings"

        /** Общее ядро сервисов: экраны и плеер ходят в сервисы только через него. */
        internal fun buildPlaybackAllowed() = !BuildConfig.SONAR_INSTALLED_BUILD_GATE || instance.installedBuild.permits()

        val music: MusicCore get() = instance.musicCore

        internal fun censorYandex(): Boolean =
            instance.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
                .getBoolean("service.yandex.censor_tracks", false)

        /** Account-scoped metadata import; callers receive neither credentials nor a network client. */
        internal fun playlistImportBackend(ownerId: String?) =
            com.folzy.sonar.core.importer.CoreImportBackend(music) { link ->
                com.folzy.sonar.core.importer.importAppleCatalog(link, instance.apiClient) {
                    ownerId?.let(instance.sessionVault::tokenFor)
                }
            }

        /** Медиатека: Любимые, 👎, «Играть из», звук и настроение треков. */
        val library: LibraryStore get() = instance.library

        /** Свои плейлисты, сохранённые альбомы и подписки. */
        val playlists: PlaylistStore get() = instance.playlists

        /** Умные плейлисты: правила и их пересчёт. */
        val smart: SmartPlaylistStore get() = instance.smartPlaylists

        /** Настройки приватности `privacy.*`. */
        val privacy: PrivacyStore get() = instance.privacy

        val waveMixOptions: WaveOptionsStore get() = instance.waveOptions

        /** Оформление профиля с ПК: фон и цвет. */
        val profileLook: ProfileLookStore get() = instance.profileLook

        /** Суточная сводка Sonar Mix и сведения: хуки волны, сведения и оценок переходов. */
        val telemetry: TelemetryLive get() = instance.telemetry

        /** Согласие на статистику запусков и сбоев (`system.reliability_consent`). */
        val reliabilityConsent: ReliabilityConsent get() = instance.reliabilityConsent

        /** Удалённые на SoundCloud треки: ✕ в строке трека. */
        val removedTracks: RemovedTracks get() = instance.removedTracks

        /** Снимки очереди плеера (восстановление после аварии). */
        val playbackSnapshots: PlaybackSnapshotStore get() = instance.playbackSnapshots

        /** Аккаунт Sonar: вход, ворота, события входа / выхода. */
        val account: AccountStore get() = instance.accountStore
        internal val networkCheck get() = instance.connectivityCheck

        internal val communityEq: CommunityEqApi get() = instance.communityEqApi
        internal val communityEqCopies: CommunityEqShelf get() = instance.communityEqShelf
        internal val communityEqServer: String get() = instance.serverBaseUrl() ?: ServerAddress.DEFAULT

        /** Тексты песен: состояние, загрузка, предзагрузка, сдвиг синхронизации. */
        val lyrics: LyricsStore get() = instance.lyricsStore

        /** История прослушиваний: «Недавнее», сигналы вкуса для волны и «Для вас». */
        val history: PlayHistory get() = instance.playHistory

        /** Журнал прослушиваний для «Статистики». */
        val playLog: PlayLog get() = instance.playLog

        /** Уровни артистов для волны, Главной и «Вкуса». */
        val artistPrefs: ArtistPrefsStore get() = instance.artistPrefs

        /** Серверные блоки Главной. */
        val homeServer: HomeServer get() = instance.homeServer

        /** Подборки Главной. */
        val homeFeed: HomeFeed get() = instance.homeFeed

        /** Капсула дня. */
        val capsule: CapsuleStore get() = instance.capsule

        /** Скачанные треки и очередь «Скачать». */
        val downloads: DownloadStore get() = instance.downloads

        /** Кэш волны без сети: файлы следующих треков волны. */
        val waveCache: WaveCache get() = instance.waveCache
        internal val trackCache: TrackCache get() = instance.trackCache

        /** Анализ сведения: очередь, готовые анализы, склеенные файлы SoundCloud. */
        val blend: BlendAnalysisHub get() = instance.blendHub

        /** Оценки переходов: вопрос после перехода, баланс видов. */
        val blendRatings: BlendRatings get() = instance.blendRatings

        /** Сет-билдер: анализ списка, порядок под кривую энергии. */
        val blendSets: BlendSetStore get() = instance.blendSets

        /** Дистанционное отключение функций (сведение): `isOff(FeatureFlags.BLEND)`. */
        val remoteFlags: RemoteFlags get() = instance.remoteFlags

        /** «Свести в сет» из очереди. */
        val blendParty: BlendPartyStore get() = instance.blendParty

        /** Мост сета к плееру (для `BlendSetStore.play`). */
        internal val blendBridge: BlendPlayerBridge get() = instance.blendBridge

        /** Офлайн-режим: флаг, плашка «Сеть пропала», что доступно без сети. */
        val offline: OfflineMode get() = instance.offlineMode

        /** Обновления: проверка ленты сервера, всплывашка, «Что нового». */
        val updates: UpdateChecker get() = instance.updateChecker

        /** Установка APK: скачивание, системный установщик, стадии для экрана «Обновление». */
        val installer: ApkInstaller get() = instance.apkInstaller

        /** Настройки `update.*` (автопроверка, канал). */
        val updatePrefs: PrefsUpdateSettings get() = instance.updateSettings

        /** Последний известный `build_channels` аккаунта (видимость каналов обновлений без сервера). */
        val buildChannels: PrefsBuildChannels get() = instance.buildChannels

        /** Первый запуск: шаг потока, метка «создан здесь», подсказки. */
        val onboarding: OnboardingStore get() = instance.onboardingStore
        val starterArtists get() = instance.starterArtistsStore

        /** Друзья: список, заявки, «Сейчас слушают друзья», отношение, профиль и «Схожесть» друга. */
        val friends: FriendsStore get() = instance.social.friends

        /** Входящие от друзей: реакции, предложения в очередь. */
        val inbox: InboxStore get() = instance.social.inbox

        /** Совместные плейлисты: позвать друга, выйти. */
        val collaboration: CollabClient get() = instance.social.collab

        /** Личные сообщения: треды, ленты, непрочитанные, отправка; живые события и опрос идут сами, пока вошли. */
        val dm: DMLive get() = instance.social.dm

        /** «Сообщество»: таблица «Слушатели», популярные плейлисты. */
        val community: CommunityStore get() = instance.social.community

        /** Групповые чаты «Общий», «Deep». */
        val groups: GroupsStore get() = instance.social.groups

        /** Комнаты — совместное прослушивание: создаётся лениво, при первом обращении (экран или приглашение). */
        val rooms: RoomLive get() = instance.social.rooms
        internal val existingRooms: RoomLive? get() = if (instance.social.roomsCreated) instance.social.rooms else null

        /** Последний тост комнат («зовёт тебя в комнату» с «Войти», ошибки); корень показывает и закрывает его. */
        val roomToasts: StateFlow<RoomToast?> get() = instance.social.roomToasts

        fun dismissRoomToast(id: Long) = instance.social.dismissRoomToast(id)

        /** Корень ставит «открыть экран комнат» (после «Войти» в тосте); комнаты при этом не создаются. */
        fun setRoomOpenHook(hook: (() -> Unit)?) {
            instance.social.roomOpenHook = hook
        }

        /** Корень снимает свой хук при уходе; хук, поставленный другим корнем после него, остаётся. */
        fun clearRoomOpenHook(hook: () -> Unit) = instance.social.clearRoomOpenHook(hook)

        /** Синк медиатеки: «Синхронизировать», «Отправить / Получить целиком», защита от массового удаления. */
        val sync: SyncService get() = instance.syncService
    }
}

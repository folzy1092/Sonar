package com.folzy.sonar.core.home

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.folzy.sonar.R
import com.folzy.sonar.SonarActivity
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.dm.DMCore
import com.folzy.sonar.core.dm.SonarLink
import com.folzy.sonar.core.history.PlayRow
import com.folzy.sonar.core.history.PlaySignal
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.ArtistLevel
import com.folzy.sonar.core.library.ArtistPref
import com.folzy.sonar.core.library.SavedArtist
import com.folzy.sonar.core.library.TasteShades
import com.folzy.sonar.core.library.TasteSources
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.playback.shouldRequestNotifications
import com.folzy.sonar.playback.wave.WaveMath
import com.folzy.sonar.ui.format.tracksCount
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

// Android — core/home/ReleaseNotifier.kt, менять в обоих местах: порт `ios/Sonar/App/ReleaseNotifier.swift` (правила: ключ
// `notify.releases`, интервал 3 ч, не больше 3 уведомлений за проверку, свежие за неделю, уже знакомые не повторяем, тап —
// `sonar://album|track/<ref>`, лента — файл `releases.json`). На ПК — `windows/src/lib/new-releases.svelte.ts` (тост вместо
// уведомления). **Правила менять во всех местах: ПК, iPhone, Android.**
// Отличия от iPhone: вместо `BGAppRefreshTask` — WorkManager (`ReleasesWorker`, раз в 3 ч, только с сетью); у Android нет
// «тихого» разрешения (`provisional`), поэтому разрешение на уведомления спрашиваем один раз — в тот момент, когда есть о чём
// сказать, или при включении выключателя, — и тем же флагом, что и плеер (`asked_notifications`), так что окно системы
// покажется не больше раза. Память «увидел / уведомили» (`notify.releases_seen` / `_toasted`) лежит локально в
// `SharedPreferences` "settings" JSON-строкой, как на iPhone: синка настроек на Android пока нет (A7).

/** Чистые правила уведомлений о новинках: без Android и сети — тесты гоняют на JVM. */
object ReleaseNotices {
    /** Старые отметки остаются в гостевом профиле. В имени файла нет адреса и идентификатора пользователя. */
    internal fun suffix(server: String, user: String?): String {
        if (user.isNullOrBlank()) return ""
        val input = server.trimEnd('/') + "\u0000" + user
        return "." + java.security.MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** Выключатель — Профиль → «Уведомления» → «Новинки исполнителей»; общий ключ с ПК и iPhone, по умолчанию включён. */
    const val KEY = "notify.releases"
    const val SEEN_KEY = "notify.releases_seen"
    const val TOASTED_KEY = "notify.releases_toasted"
    const val CHECKED_KEY = "sonar.releases.checked_at"

    /** Как ПК `SEEN_MAX` и iPhone `ReleaseMemory.limit`. */
    const val MEMORY_LIMIT = 300

    /** Больше записей (альбом — одна) за одну проверку не шлём: остальное и так в «Релизах» на Главной. */
    const val MAX_NOTICES = 3

    /** Проверяем не чаще раза в 3 часа: и при открытии приложения, и в фоне. */
    val INTERVAL: Duration = Duration.ofHours(3)

    /** Пора ли проверять: с прошлой удачной проверки ([lastMs], 0 — не было) прошло не меньше [INTERVAL]. */
    fun isDue(lastMs: Long, nowMs: Long): Boolean = nowMs - lastMs >= INTERVAL.toMillis()

    /**
     * О чём скажем в этой проверке: свежие за неделю записи, которых нет ни в «увидел» (ПК открыл колокольчик), ни в
     * «уведомили»; альбом — одна запись; не больше [MAX_NOTICES], порядок ленты.
     */
    fun pending(
        feed: List<ReleaseItem>,
        seen: List<String>,
        toasted: List<String>,
        now: Instant,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<ReleaseGroup> = ReleaseMath.groupsToNotify(feed, seen, toasted, now, MAX_NOTICES, zone)

    /** Слово при числе, как ПК `tracksText`: «8 треков». */
    private fun tracksText(n: Int): String = tracksCount(n)

    /**
     * Текст уведомления, как ПК `releaseText` и iPhone `ReleaseNotifier.text`: альбом — «вышел альбом · N треков», пачка
     * за день — «выложил N треков», один релиз — «вышел «…»».
     */
    fun text(group: ReleaseGroup): String {
        val artist = group.artist
        if (group.kind == ReleaseGroup.Kind.Album && group.count > 1) {
            return t(
                "У {artist} вышел альбом «{title}» · {n}",
                mapOf("artist" to artist, "title" to group.title, "n" to tracksText(group.count)),
            )
        }
        if (group.kind == ReleaseGroup.Kind.Tracks) {
            return t("{artist} выложил {n}", mapOf("artist" to artist, "n" to tracksText(group.count)))
        }
        return t("У {artist} вышел «{title}»", mapOf("artist" to artist, "title" to group.title))
    }

    /** Ссылка уведомления: альбом — страница, иначе (`ref` — первый трек) трек играет. */
    fun link(group: ReleaseGroup): String =
        DMCore.link(if (group.kind == ReleaseGroup.Kind.Album) SonarLink.Kind.ALBUM else SonarLink.Kind.TRACK, group.ref)

    /**
     * `sonar://album/<ref>` или `sonar://track/<ref>` из тапа — ссылка целиком, без хвоста и без приставки: она должна
     * совпасть с той, что делает [link] (`DMCore.link`). Другая схема, другой раздел, пустое, битое и `sonar://auth/x/sonar://album/1` — `null`.
     */
    fun parseLink(raw: String): ReleaseLink? {
        val first = DMCore.parseLinks(raw).firstOrNull() ?: return null
        if (DMCore.link(first.kind, first.value) != raw) return null
        return when (first.kind) {
            SonarLink.Kind.ALBUM -> ReleaseLink(ReleaseLink.Kind.Album, first.value)
            SonarLink.Kind.TRACK -> if (com.folzy.sonar.core.share.ShareLinkCodec.validId(
                first.value.substringBefore(':'), first.value.substringAfter(':', "")
            )) ReleaseLink(ReleaseLink.Kind.Track, first.value) else null
            else -> null
        }
    }

    /** Память «увидел / уведомили»: JSON-массив строк (как ПК); мусор и не строки — пусто, повторы убираются. */
    fun decodeMemory(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            ReleaseMath.remember(SonarJson.decodeFromString(ListSerializer(String.serializer()), raw), emptyList(), MEMORY_LIMIT)
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    fun encodeMemory(list: List<String>): String = SonarJson.encodeToString(ListSerializer(String.serializer()), list)
}

/** Куда ведёт уведомление. */
data class ReleaseLink(val kind: Kind, val ref: String) {
    enum class Kind { Album, Track }
}

/**
 * Тап по уведомлению ждёт здесь, пока корень не покажет экран (ворота входа, первый запуск); корень забирает ссылку и
 * открывает альбом или играет трек (как `SharedListInbox` и `PlayLinkInbox`).
 */
object ReleaseLinkInbox {
    private val waiting = MutableStateFlow<ReleaseLink?>(null)

    val pending: StateFlow<ReleaseLink?> = waiting.asStateFlow()

    fun offer(link: ReleaseLink) {
        waiting.value = link
    }

    /** Забрать [link], который видел забирающий, чтобы не стереть более свежий. */
    fun take(link: ReleaseLink) {
        waiting.compareAndSet(link, null)
    }
}

/** Лента «Новинок» в файле (`releases.json`): по тапу на уведомление трек берётся отсюда. Битый или чужой файл — пустая лента. */
class ReleaseFeedFile(private val file: File) {
    private val serializer = ListSerializer(ReleaseItem.serializer())

    fun load(): List<ReleaseItem> = try {
        if (file.exists()) SonarJson.decodeFromString(serializer, file.readText(Charsets.UTF_8)) else emptyList()
    } catch (_: IOException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }

    /** Записать целиком, атомарно; `false` — не вышло (диск полон). */
    fun save(items: List<ReleaseItem>): Boolean = try {
        val dir = file.absoluteFile.parentFile
        dir?.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeText(SonarJson.encodeToString(serializer, items), Charsets.UTF_8)
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        true
    } catch (_: IOException) {
        false
    }
}

/** Чьи новинки смотрим: чистая часть `ReleaseNotifier.artistRefs` iPhone — без `SonarApp`, чтобы её проверял тест. */
object ReleaseArtists {
    /**
     * Исполнители, как ПК `release_artist_refs_for` (TASTE_AUTO §2.5): подписки + артисты оттенков с долей ≥ 2 % + «Чаще»;
     * «Реже» и «Никогда» — никогда. Истории почти нет — как раньше: подписки и артисты Любимых.
     */
    fun refs(
        rows: List<PlayRow>,
        logTracks: Map<String, Track>,
        liked: List<Track>,
        signals: List<PlaySignal>,
        saved: List<SavedArtist>,
        prefs: Map<String, ArtistPref>,
        nowMs: Long,
        limit: Int = RELEASE_ARTIST_LIMIT,
    ): List<String> {
        val source = TasteSources.build(rows, logTracks, liked, signals, nowMs)
        val view = TasteShades.view(source.artists, source.edges, prefs)
        if (view.total >= TasteShades.MIN_PLAYS) {
            val allow = TasteShades.releaseKeys(view, prefs, emptyList())
            val block = prefs.filterValues { it.level == ArtistLevel.Less || it.level == ArtistLevel.Never }.keys
            val counts = HashMap<String, Int>()
            for (row in rows) counts[row.ref] = (counts[row.ref] ?: 0) + 1
            val heard = logTracks.values.sortedByDescending { counts[it.ref] ?: 0 }
            return TasteShades.releaseRefs(saved, heard + liked, allow, block, limit)
        }
        val refs = saved.map { it.ref }.toMutableList()
        for (ref in WaveMath.favoriteArtistRefs(liked, emptyList(), limit)) if (ref !in refs) refs.add(ref)
        return refs
    }
}

/**
 * «Новинки исполнителей» на Android — как iPhone `ReleaseNotifier`, но фоновые проверки — WorkManager. Открыли Sonar и с прошлой
 * проверки прошло 3 ч, либо сработал фоновый запуск (`ReleasesWorker`, раз в 3 ч, только с сетью): ядро собирает ленту
 * (`MusicCore.releaseFeed`), про свежие за неделю, которых ещё не знали, — уведомление «У … вышел «…»» (не больше 3 за раз).
 * Офлайн-режим — в сеть не ходим. Тап — `sonar://album/<ref>` (страница альбома) или `sonar://track/<ref>` (трек играет;
 * берётся из сохранённой ленты).
 */
object ReleaseNotifier {
    private const val TAG = "ReleaseNotifier"
    private const val SETTINGS_PREFS = "settings"
    private const val FEED_FILE = "releases.json"
    private const val WORK_NAME = "sonar.releases"
    private const val CHANNEL_ID = "releases"

    // флаг «уже спрашивали» — тот же, что у плеера (`PlayerController`): окно системы показываем не больше раза
    private const val PLAYER_PREFS = "sonar_player"
    private const val ASKED_NOTIFICATIONS_KEY = "asked_notifications"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val checking = Mutex()

    @Volatile
    private var appContext: Context? = null

    private fun profile() = ReleaseNotices.suffix(
        com.folzy.sonar.core.account.ServerAddress.resolve(null).orEmpty(), SonarApp.account.user?.id,
    )

    /** Окно приложения ставит, пока видно: запускает системный запрос разрешения (`SonarActivity`). Окна нет — не спрашиваем. */
    @Volatile
    var requestPermission: (() -> Unit)? = null

    /** Из `SonarApp.onCreate`: фоновая задача и проверка при каждом выходе приложения на передний план. */
    fun start(app: Application) {
        if (appContext != null) return
        appContext = app.applicationContext
        schedule(app)
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                scope.launch { checkIfStale() }
            }
        })
    }

    /** Для `ReleasesWorker`: процесс могли поднять ради задачи — `Application.onCreate` уже отработал, но на всякий случай. */
    internal fun attach(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    private fun app(): Context? = appContext

    private fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)

    /** `notify.releases`, по умолчанию включено. */
    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(ReleaseNotices.KEY, true)

    /** Выключатель в настройках: включили — спросить разрешение (один раз), запланировать фон и проверить сразу. */
    fun setEnabled(context: Context, on: Boolean) {
        val app = context.applicationContext
        attach(app)
        prefs(app).edit().putBoolean(ReleaseNotices.KEY, on).apply()
        if (!on) {
            WorkManager.getInstance(app).cancelUniqueWork(WORK_NAME)
            return
        }
        // разрешения нет и системное окно уже показывали (или это не Android 13) — отправить в настройки уведомлений приложения
        if (!canPost(NotificationManagerCompat.from(app)) && !askOnce(app)) openNotificationSettings(app)
        schedule(app)
        scope.launch { runCheck(foreground = true) }
    }

    /** Ответ на системный запрос разрешения (`SonarActivity`): разрешили — проверить сразу, пока в руках свежая лента. */
    fun onPermissionResult(granted: Boolean) {
        if (granted) scope.launch { runCheck(foreground = true) }
    }

    /** Системные настройки уведомлений Sonar: человек включил новинки, а уведомления выключены или в разрешении отказано. */
    private fun openNotificationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (error: RuntimeException) {
            Log.w(TAG, "настройки уведомлений не открылись: ${error.javaClass.simpleName}")
        }
    }

    /** Фоновая проверка раз в 3 часа, когда есть сеть; выключено — задача снимается. */
    private fun schedule(context: Context) {
        val manager = WorkManager.getInstance(context)
        if (!isEnabled(context)) {
            manager.cancelUniqueWork(WORK_NAME)
            return
        }
        val request = PeriodicWorkRequestBuilder<ReleasesWorker>(ReleaseNotices.INTERVAL.toHours(), TimeUnit.HOURS)
            .setInitialDelay(ReleaseNotices.INTERVAL.toHours(), TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        manager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /** Sonar на экране: проверить, если с прошлого раза прошло 3 ч. */
    suspend fun checkIfStale(now: Instant = Instant.now()) {
        val context = app() ?: return
        if (!isEnabled(context)) return
        val last = prefs(context).getLong(ReleaseNotices.CHECKED_KEY + profile(), 0L)
        if (!ReleaseNotices.isDue(last, now.toEpochMilli())) return
        runCheck(now, foreground = true)
    }

    /** Фоновый запуск WorkManager: проверка без вопросов про разрешение (окна может не быть). */
    suspend fun runInBackground() {
        runCheck(foreground = false)
    }

    /**
     * Собрать ленту, про новые свежие — уведомить, отправленные запомнить как «уведомили». Выключено, офлайн-режим или
     * проверка уже идёт — ничего. Сеть не ответила — проверка не считается сделанной (в следующий раз попробуем снова).
     */
    private suspend fun runCheck(now: Instant = Instant.now(), foreground: Boolean) {
        val context = app() ?: return
        if (!isEnabled(context) || OfflineFlag.isOn) return
        if (!checking.tryLock()) return
        try {
            val owner = SonarApp.account.ownerGeneration.value
            val suffix = profile()
            val artists = artistRefs()
            fun current() = owner == SonarApp.account.ownerGeneration.value && suffix == profile() &&
                !OfflineFlag.isOn && isEnabled(context)
            if (artists.isEmpty() || !current()) return
            val fresh = SonarApp.music.releaseFeed(artists)
            // сеть не ответила (или Keystore заперт в фоне) — проверка не считается сделанной
            if (fresh.isEmpty() || !current() || artists.toSet() != artistRefs().toSet()) return
            // в фоне процесс могут убить сразу после проверки — пишем синхронно (`commit`), чтобы «уведомили» не пропало
            write(prefs(context).edit().putLong(ReleaseNotices.CHECKED_KEY + suffix, now.toEpochMilli()), foreground)
            withContext(Dispatchers.IO) { ReleaseFeedFile(File(context.filesDir, FEED_FILE + suffix)).save(fresh) }
            if (!current()) return
            val seen = memory(context, ReleaseNotices.SEEN_KEY + suffix)
            val toasted = memory(context, ReleaseNotices.TOASTED_KEY + suffix)
            val pending = ReleaseNotices.pending(fresh, seen, toasted, now)
            if (pending.isEmpty()) return
            // «увидел» меняется только в ленте, «уведомили» — только то, что реально отправлено: без
            // разрешения или при сбое запись остаётся новой, и ПК не теряет свой колокольчик и тост
            val sent = post(context, pending, foreground, owner, ::current)
            if (sent.isEmpty()) return
            val updated = ReleaseMath.toastedAfter(sent, memory(context, ReleaseNotices.TOASTED_KEY + suffix), ReleaseNotices.MEMORY_LIMIT)
            write(prefs(context).edit().putString(ReleaseNotices.TOASTED_KEY + suffix, ReleaseNotices.encodeMemory(updated)), foreground)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            // сбой одной проверки (ядро, диск, уведомление) не роняет ни приложение, ни задачу: попробуем в следующий раз
            Log.w(TAG, "проверка новинок не прошла: ${error.javaClass.simpleName}")
        } finally {
            checking.unlock()
        }
    }

    private fun write(editor: SharedPreferences.Editor, async: Boolean) {
        if (async) editor.apply() else editor.commit()
    }

    private fun memory(context: Context, key: String): List<String> = ReleaseNotices.decodeMemory(prefs(context).getString(key, null))

    /** Открытие ленты не включает уведомления и не меняет таймер фоновых проверок. */
    suspend fun missed(owner: Long): List<ReleaseGroup> {
        if (OfflineFlag.isOn || owner != SonarApp.account.ownerGeneration.value) return emptyList()
        val artists = artistRefs()
        if (artists.isEmpty()) return emptyList()
        val rows = SonarApp.music.releaseFeed(artists)
        if (OfflineFlag.isOn || owner != SonarApp.account.ownerGeneration.value || artists.toSet() != artistRefs().toSet()) return emptyList()
        val now = Instant.now()
        return ReleaseMath.group(rows.filter { ReleaseMath.isFresh(it.released, now) })
    }

    fun viewed(): Set<String> = app()?.let { memory(it, ReleaseNotices.SEEN_KEY + profile()).toSet() }.orEmpty()

    fun markViewed(owner: Long, rows: List<ReleaseGroup>) {
        val context = app() ?: return
        if (owner != SonarApp.account.ownerGeneration.value || rows.isEmpty()) return
        SonarApp.account.withCurrentOwner(owner) {
            val key = ReleaseNotices.SEEN_KEY + profile()
            val marks = ReleaseMath.remember(rows.flatMap(ReleaseMath::groupMarks),
                memory(context, key), ReleaseNotices.MEMORY_LIMIT)
            prefs(context).edit().putString(key, ReleaseNotices.encodeMemory(marks)).apply()
        }
    }

    private fun artistRefs(): List<String> = ReleaseArtists.refs(
        rows = SonarApp.playLog.rows.filterNot { it.excluded },
        logTracks = SonarApp.playLog.tracks,
        liked = SonarApp.library.liked.value,
        signals = SonarApp.history.signals,
        saved = SonarApp.playlists.artists.value.map { SavedArtist(it.artist.ref, it.artist.name) },
        prefs = SonarApp.artistPrefs.prefs.value,
        nowMs = System.currentTimeMillis(),
    )

    /** Сохранённая лента: по тапу трек берётся отсюда. */
    private fun loadedFeed(context: Context): List<ReleaseItem> {
        val owner = SonarApp.account.ownerGeneration.value
        val suffix = profile()
        val rows = ReleaseFeedFile(File(context.filesDir, FEED_FILE + suffix)).load()
        return if (owner == SonarApp.account.ownerGeneration.value && suffix == profile()) rows else emptyList()
    }

    /** Трек из последней ленты — сыграть по тапу на уведомление; нет в ленте — `null`. */
    suspend fun track(context: Context, ref: String): Track? = withContext(Dispatchers.IO) {
        loadedFeed(context.applicationContext).firstOrNull { it.ref == ref }?.track
    }

    /** Название альбома для шапки экрана, пока он грузится: из ленты; нет — пусто (экран догрузит сам). */
    suspend fun albumTitle(context: Context, ref: String): String = withContext(Dispatchers.IO) {
        val items = loadedFeed(context.applicationContext)
        items.firstOrNull { it.kind == ReleaseItem.Kind.Album && it.ref == ref }?.title
            ?: items.firstNotNullOfOrNull { item -> item.track?.album?.takeIf { it.ref == ref }?.title }.orEmpty()
    }

    // MARK: - Уведомления

    private fun ensureChannel(manager: NotificationManagerCompat) {
        // название — на языке интерфейса на момент отправки; повторное создание канала с тем же id меняет только название
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(t("Новинки исполнителей"))
                .build(),
        )
    }

    /** Разрешение дали, уведомления приложения и канал «Новинки исполнителей» не выключены в системе. */
    private fun canPost(manager: NotificationManagerCompat): Boolean =
        manager.areNotificationsEnabled() &&
            manager.getNotificationChannelCompat(CHANNEL_ID)?.importance != NotificationManagerCompat.IMPORTANCE_NONE

    /**
     * Android 13+: спросить разрешение на уведомления один раз (общий флаг с плеером) и только если есть окно. Возвращает,
     * поставлен ли запрос. Окно читаем на главном потоке в момент показа: к тому времени оно могло закрыться.
     */
    private fun askOnce(context: Context): Boolean {
        val player = context.getSharedPreferences(PLAYER_PREFS, Context.MODE_PRIVATE)
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val asked = player.getBoolean(ASKED_NOTIFICATIONS_KEY, false)
        if (!shouldRequestNotifications(Build.VERSION.SDK_INT, granted, asked) || requestPermission == null) return false
        Handler(Looper.getMainLooper()).post {
            val request = requestPermission ?: return@post
            player.edit().putBoolean(ASKED_NOTIFICATIONS_KEY, true).apply()
            request()
        }
        return true
    }

    /**
     * Одно уведомление на запись (альбом из 8 треков — одно); [groups] — уже не больше `MAX_NOTICES`. Возвращает записи, по
     * которым уведомление реально показано.
     */
    @SuppressLint("MissingPermission")
    private fun post(context: Context, groups: List<ReleaseGroup>, foreground: Boolean,
                     owner: Long, current: () -> Boolean): List<ReleaseGroup> {
        if (!current()) return emptyList()
        val manager = NotificationManagerCompat.from(context)
        ensureChannel(manager)
        if (!canPost(manager)) {
            if (foreground) askOnce(context)
            return emptyList()
        }
        val sent = ArrayList<ReleaseGroup>()
        for (group in groups) {
            val link = ReleaseNotices.link(group)
            val open = Intent(context, SonarActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setData(Uri.parse(link))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val tap = PendingIntent.getActivity(context, link.hashCode(), open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val text = ReleaseNotices.text(group)
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_bell_fill)
                .setContentTitle(t("Новинки"))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
                .setAutoCancel(true)
                .setContentIntent(tap)
                .build()
            try {
                // тот же ключ записи — то же уведомление (на iPhone — идентификатор `release-<ключ>`)
                SonarApp.account.withCurrentOwner(owner) {
                    if (current()) {
                        manager.notify("release-${group.key}", 0, notification)
                        sent += group
                    }
                }
            } catch (error: SecurityException) {
                Log.w(TAG, "уведомление не показано: ${error.javaClass.simpleName}")
            }
        }
        return sent
    }
}

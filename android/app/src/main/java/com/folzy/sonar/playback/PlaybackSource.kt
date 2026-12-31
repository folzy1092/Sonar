package com.folzy.sonar.playback

import android.net.Uri
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.Playable
import com.folzy.sonar.core.providers.YandexEditions
import com.folzy.sonar.core.providers.playable
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// Откуда плеер берёт звук: файл с телефона или сеть. Порт `PlaybackEngine.source(for:)` (`ios/Sonar/Playback/PlaybackEngine.swift`) —
// **менять в обоих местах: iOS и Android** (`docs/OFFLINE.md` §5). Скачанный (или из кэша волны) — из файла без сети; в офлайне
// ничего кроме файла не играет (ExoPlayer ходит в сеть мимо сторожа только через `Http.client`, но запрос всё равно не
// нужен). `fresh` / `safe` — прежняя ссылка не открылась: тогда файл, который не открылся, второй раз не берём — сеть.
// Отличия от iOS: кэш прослушанных не скачивает трек заново и не запоминает HLS.

/** Файл на телефоне и подпись качества для плашки плеера. */
internal data class LocalAudio(val file: File, val quality: String)

/** Решение «откуда играть». */
internal sealed interface SourcePick {
    data class Local(val audio: LocalAudio) : SourcePick

    /** Файла нет (или он не открылся) — разрешать поток у сервиса. */
    data object Network : SourcePick

    /** Офлайн и файла нет — не играет. */
    data object Unavailable : SourcePick
}

internal enum class ResolvedAction { Apply, Ignore, Reload, Pause }

internal object PlaybackSourcePlan {
    /** Перед передачей в дек и перед учётом ошибки действуют одни и те же правила.
     * Не повторяем бесконечно сбой файла, который уже открывали в офлайне. */
    fun afterWait(
        active: Boolean,
        changed: Boolean,
        offlineAtStart: Boolean,
        offline: Boolean,
        fromDisk: Boolean,
        available: Boolean,
    ): ResolvedAction = when {
        !active -> ResolvedAction.Ignore
        !offline && changed -> ResolvedAction.Reload
        OfflineFailurePlan.pausesInstead(offlineAtStart, offline) && !fromDisk ->
            if (available) ResolvedAction.Reload else ResolvedAction.Pause
        else -> ResolvedAction.Apply
    }

    /**
     * Запрос потока закончился отменой. Свою (открыли другой трек, сервис закрыт) пропускаем. Чужая — в это время
     * сменился вход в сервис: загрузка ещё нужна, поэтому один раз берём поток с новым входом, а потом встаём на треке.
     */
    fun afterCancel(active: Boolean, repeated: Boolean): ResolvedAction = when {
        !active -> ResolvedAction.Ignore
        repeated -> ResolvedAction.Pause
        else -> ResolvedAction.Reload
    }

    /**
     * Файл берётся, если офлайн или попытка обычная (не `fresh` и не `safe`): сначала скачанный, потом из кэша волны.
     * Нет файла: офлайн — [SourcePick.Unavailable], иначе сеть.
     */
    fun pick(offline: Boolean, fresh: Boolean, safe: Boolean, downloaded: LocalAudio?, waveCached: LocalAudio?): SourcePick {
        if (offline || (!fresh && !safe)) {
            (downloaded ?: waveCached)?.let { return SourcePick.Local(it) }
        }
        return if (offline) SourcePick.Unavailable else SourcePick.Network
    }

    /** Файл как поток ExoPlayer: `file:` с экранированием имени. */
    fun streamOf(audio: LocalAudio): StreamSource = StreamSource.File(audio.file.toURI().toString(), audio.quality)
}

/** Что лежит на телефоне: скачанное и кэш волны. */
internal interface LocalSources {
    fun preferNetwork(ref: String): Boolean = false
    /** Null means the selected recording has no verified edition preference. */
    fun editionPreference(track: Track): Boolean? = null
    suspend fun preferredEdition(track: Track, censor: Boolean): Playable? = null
    fun downloaded(ref: String): LocalAudio?

    fun waveCached(ref: String): LocalAudio?

    /** Трек сыграет без сети. Зовут и с главного потока — реализация не должна ходить на диск без нужды. */
    fun isLocal(ref: String): Boolean = downloaded(ref) != null || waveCached(ref) != null
}

/** Приложение: `SonarApp.downloads` и `SonarApp.waveCache`. */
internal object AppLocalSources : LocalSources {
    override fun preferNetwork(ref: String): Boolean =
        SonarApp.library.source(ref)?.let { it != ServiceRegistry.serviceOf(ref) } == true

    override fun editionPreference(track: Track): Boolean? =
        SonarApp.censorYandex().takeIf { !preferNetwork(track.ref) && YandexEditions.needsAlternate(track, it) }

    override suspend fun preferredEdition(track: Track, censor: Boolean): Playable? {
        val owner = SonarApp.account.ownerGeneration.value
        val pin = SonarApp.library.source(track.ref)
        fun current() = owner == SonarApp.account.ownerGeneration.value &&
            pin == SonarApp.library.source(track.ref) && SonarApp.censorYandex() == censor && !OfflineFlag.isOn
        if (!current()) return null
        return try {
            val result = SonarApp.music.playable(track, pin = pin, censorYandex = { SonarApp.censorYandex() },
                routeCurrent = ::current, editionOnly = true)
            if (!current() && !OfflineFlag.isOn) throw CancellationException()
            result.takeIf { current() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (!current() && !OfflineFlag.isOn) throw CancellationException()
            null
        }
    }


    /**
     * Из памяти (список скачанного и кэша волны, `DownloadStore.isDownloaded`), без `File.exists`: зовут с главного потока
     * (чистка очереди при офлайне, ошибка ExoPlayer). Файл пропал с диска — запись уйдёт при следующем чтении диска.
     */
    override fun isLocal(ref: String): Boolean = SonarApp.downloads.isDownloaded(ref) || SonarApp.waveCache.has(ref) || SonarApp.trackCache.has(ref)

    override fun downloaded(ref: String): LocalAudio? {
        val store = SonarApp.downloads
        return store.localFile(ref)?.let { LocalAudio(it, store.quality(ref) ?: t("Скачан")) }
    }

    override fun waveCached(ref: String): LocalAudio? {
        val cache = SonarApp.waveCache
        return cache.localFile(ref)?.let { LocalAudio(it, cache.quality(ref) ?: t("Офлайн")) }
            ?: SonarApp.trackCache.file(ref, touch = true)?.let { LocalAudio(it, t("Временный кэш")) }
    }

    /**
     * Обложка трека с телефона (скачанное или кэш волны) — в офлайне сеть её не отдаст; нет — null, берётся адрес трека.
     * Ходит на диск (`File.exists`) — звать не с главного потока.
     */
    fun cover(track: Track): Uri? {
        val url = track.coverUrl ?: return null
        val file = SonarApp.downloads.localCover(url) ?: SonarApp.waveCache.localCover(url)
        return file?.let(Uri::fromFile)
    }

    /** [cover] на IO: вызывающий — корутина сервиса на главном потоке. */
    suspend fun coverOffMain(track: Track): Uri? = withContext(Dispatchers.IO) { cover(track) }
}

/**
 * Обёртка над [network]: сначала файл с телефона (см. [PlaybackSourcePlan.pick]), иначе сеть; офлайн без файла — ошибка
 * «Нет в офлайне». Годится и для текущего трека, и для подгрузки следующего.
 */
internal fun localFirst(
    network: Resolver,
    sources: LocalSources,
    isOffline: () -> Boolean = { OfflineFlag.isOn },
    io: CoroutineContext = Dispatchers.IO,
    onEdition: (Playable) -> Unit = {},
): Resolver = { track, fresh, safe, broken ->
    // `File.exists` в `downloaded` / `waveCached` — не на главном потоке (вызывает корутина сервиса на Main)
    suspend fun pick(forceDisk: Boolean = false) = withContext(io) {
        val downloaded = sources.downloaded(track.ref)
        PlaybackSourcePlan.pick(
            offline = forceDisk || isOffline(),
            fresh = fresh,
            safe = safe,
            downloaded = downloaded,
            waveCached = sources.waveCached(track.ref),
        ) to (downloaded != null)
    }
    fun local(pick: SourcePick): StreamSource {
        if (pick is SourcePick.Local) return PlaybackSourcePlan.streamOf(pick.audio)
        throw ServiceError(t("Нет в офлайне — скачай трек, пока есть сеть"))
    }
    val (first, downloaded) = pick()
    // Only opportunistic cache is deferred; explicit downloads and offline
    // still follow the existing disk policy. Never ask a different provider.
    val edition = if (first is SourcePick.Local && !downloaded && !fresh && !safe && !broken && !isOffline())
        sources.editionPreference(track) else null
    if (edition != null) {
        val alternate = sources.preferredEdition(track, edition)
        currentCoroutineContext().ensureActive()
        if (isOffline()) local(pick(forceDisk = true).first)
        else {
            val (latest, nowDownloaded) = pick()
            currentCoroutineContext().ensureActive()
            if (isOffline()) local(pick(forceDisk = true).first)
            else if (nowDownloaded && latest is SourcePick.Local) local(latest)
            else if (sources.editionPreference(track) != edition) throw CancellationException()
            else if (alternate != null) {
                onEdition(alternate)
                alternate.playbackSource
            } else local(first)
        }
    } else {
    // У локальной копии нет метки сервиса. При явном выборе другого сервиса в сети
    // сначала пробуем его. В офлайне и при ошибке сети оставляем файл в приоритете.
    val explicit = first is SourcePick.Local && !isOffline() && sources.preferNetwork(track.ref)
    when {
        first != SourcePick.Network && !explicit -> local(first)
        isOffline() -> local(pick(forceDisk = true).first)
        else -> {
            val stream = try {
                network(track, fresh, safe, broken)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (!explicit && !isOffline()) throw failure
                null
            }
            // Сеть могла вернуться после отмены. Файл, появившийся во время запроса,
            // важнее прежней ссылки даже для повторной попытки с fresh или safe.
            currentCoroutineContext().ensureActive()
            if (stream == null || isOffline()) local(pick(forceDisk = true).first) else stream
        }
    }
    }
}

/** An in-memory result of the same download/cache/provider path as ordinary playback.
 * Owned by one link, ref and account; it never enters a snapshot, Intent or IPC message.
 */
internal data class SharedAudio(
    val ref: String,
    val owner: String?,
    val source: StreamSource,
    val via: com.folzy.sonar.core.providers.FallbackVia?,
    val editionCensor: Boolean? = null,
) {
    fun allowed(currentRef: String, currentOwner: String?, offline: Boolean, currentCensor: Boolean): Boolean =
        ref == currentRef && owner == currentOwner && (!offline || source.url.startsWith("file:")) &&
            (offline || editionCensor == null || editionCensor == currentCensor)
}

/** Unlike a media ID, this identity distinguishes consecutive decoder attempts for the same recording.
 * While a shared handoff is pending no decoder event may enter the ordinary retry/skip path.
 */
internal class SharedDecoderGate {
    val tag = Any()
    fun consume(itemTag: Any?, ready: Boolean, finish: (Boolean) -> Unit): Boolean {
        if (itemTag === tag) finish(ready)
        return true
    }
}

internal suspend fun prepareSharedAudio(track: Track, owner: String?): SharedAudio {
    val generation = SonarApp.account.ownerGeneration.value
    val censor = SonarApp.censorYandex().takeIf { track.ref.startsWith("ym:") }
    fun current() = generation == SonarApp.account.ownerGeneration.value && owner == SonarApp.account.user?.id &&
        (censor == null || censor == SonarApp.censorYandex())
    var via: com.folzy.sonar.core.providers.FallbackVia? = null
    val resolver = localFirst({ wanted, fresh, safe, broken ->
        val playable = SonarApp.music.playable(wanted, fresh = fresh, safe = safe, broken = broken,
            pin = SonarApp.library.source(wanted.ref), censorYandex = { SonarApp.censorYandex() },
            routeCurrent = { current() && !OfflineFlag.isOn })
        via = playable.via
        playable.source
    }, AppLocalSources, onEdition = { via = it.via })
    val source = resolver(track, false, false, false)
    if (!current()) throw CancellationException()
    return SharedAudio(track.ref, owner, source, via, censor)
}

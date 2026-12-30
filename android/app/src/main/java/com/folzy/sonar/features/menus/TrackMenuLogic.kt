package com.folzy.sonar.features.menus

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.RefKind
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.share.ShareLinkCodec
import com.folzy.sonar.core.share.ShareLinkKind
import com.folzy.sonar.features.search.TrackVersionLookup
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Какие пункты в меню трека — без Compose, чтобы гонять в JVM-тесте. Порт состава `TrackSheet` iPhone
// (`Features/Menus/TrackSheet.swift`) в части, которая работает на Android: ♥, «+», «В очередь» (на iPhone — кнопки капсулы),
// «Следующим», артист, альбом, «Скачать» / «Удалить загрузку» (состояние строки — `DownloadMenuLogic`), «Скачать обложку», «Устройства» (где играет музыка — пульт ПК), «Сведение» (у играющего), «Таймер сна», «Удалить из плейлиста», «Поделиться» и «Копировать ссылку» (короткая ссылка Sonar — `core/share/ShareLink.kt`). Очередь есть у любого трека, как на iPhone, — `available`
// пункты не прячет (там только бледнеет строка). Нет здесь: Sonar Mix по треку, аватары исполнителей,
// настроение, «Не интересно», «Чаще · Реже · Никогда» — они появятся вместе со своими функциями.
// **Менять в обоих местах: iOS `TrackSheet.swift`, Android.**

enum class TrackMenuAction {
    Like, AddToPlaylist, AddToQueue, PlayNext, AudioQuality, Tempo, GoToArtist, GoToAlbum, FindVersions,
    Download, SaveCover, Devices, Blend, SleepTimer, RemoveFromPlaylist, Share, CopyLink,
}

object TrackMenuLogic {
    fun canSelectSource(track: Track, removed: Set<String>): Boolean {
        val ref = ServiceRegistry.parse(track.ref) ?: return false
        return track.available && track.ref !in removed && ref.kind == RefKind.Track &&
            track.ref.substringAfter(':').isNotBlank() && ref.info.id != ServiceID.Local && ref.info.id !in ServiceRegistry.retired
    }

    /**
     * Пункты сверху вниз. [canRemove] — меню открыто из своего плейлиста (строка знает, как убрать себя). Артист, альбом и
     * ссылка — только если у трека они есть: пункт без цели ничего бы не открыл. [coverAvailable] — есть картинка и сеть
     * («Скачать обложку», после «Скачать» — как на iPhone); [sleepTimer] — трек играет сейчас и включена настройка
     * `player.sleep_button` («Таймер сна»); [devices] — трек играет сейчас («Устройства»: этот телефон или ПК, как `isCurrent`
     * на iPhone); [blend] — тоже только у играющего: «Сведение» (лист сведения и сет), сразу после «Устройств».
     */
    fun actions(
        track: Track,
        canRemove: Boolean,
        coverAvailable: Boolean = false,
        sleepTimer: Boolean = false,
        devices: Boolean = false,
        blend: Boolean = false,
        audioQuality: Boolean = false,
        tempo: Boolean = false,
    ): List<TrackMenuAction> = buildList {
        add(TrackMenuAction.Like)
        add(TrackMenuAction.AddToPlaylist)
        add(TrackMenuAction.AddToQueue)
        add(TrackMenuAction.PlayNext)
        if (audioQuality) add(TrackMenuAction.AudioQuality)
        if (tempo) add(TrackMenuAction.Tempo)
        if (artist(track) != null) add(TrackMenuAction.GoToArtist)
        if (album(track) != null) add(TrackMenuAction.GoToAlbum)
        if (TrackVersionLookup.query(track) != null) add(TrackMenuAction.FindVersions)
        if (ServiceRegistry.serviceOf(track.ref) != ServiceID.Local) add(TrackMenuAction.Download)
        if (coverAvailable) add(TrackMenuAction.SaveCover)
        if (devices) add(TrackMenuAction.Devices)
        if (blend) add(TrackMenuAction.Blend)
        if (sleepTimer) add(TrackMenuAction.SleepTimer)
        if (canRemove) add(TrackMenuAction.RemoveFromPlaylist)
        if (canShare(track)) add(TrackMenuAction.Share)
        if (canCopyLink(track)) add(TrackMenuAction.CopyLink)
    }

    /** Главный артист с настоящей страницей: у SoundCloud без id приходит `sca:0` — такого исполнителя нет. */
    fun artist(track: Track): ArtistRef? = track.artists.firstOrNull { it.ref == track.mainArtistRef }

    fun album(track: Track): AlbumRef? = track.album?.takeIf { it.ref.isNotBlank() }

    /** «Исполнитель — Трек» — как `CopyText.track` iPhone. */
    fun line(track: Track): String = if (track.artist.isEmpty()) track.title else "${track.artist} — ${track.title}"

    /** «Поделиться»: есть ссылка Sonar (нужны данные трека) или хотя бы ссылка сервиса. */
    fun canShare(track: Track): Boolean = canCopyLink(track) || publicLink(track) != null

    /** Не передаём адрес потока, параметры сеанса и пути на устройстве. */
    private fun publicLink(track: Track): String? {
        val url = track.url?.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() || url.port != 443) return null
        val id = track.ref.substringAfter(':')
        return when (val service = track.ref.substringBefore(':')) {
            "sc" -> ShareLinkCodec.scPath(track.url)?.let { "https://soundcloud.com/$it" }
            "yt" -> if (ShareLinkCodec.validId(service, id)) "https://www.youtube.com/watch?v=$id" else null
            "sp" -> if (ShareLinkCodec.validId(service, id)) "https://open.spotify.com/track/$id" else null
            "ym" -> if (ShareLinkCodec.validId(service, id)) "https://music.yandex.ru/track/$id" else null
            else -> url.toString().takeIf { url.query == null && url.fragment == null }
        }
    }

    /** «Копировать ссылку»: только ссылка Sonar — ссылку сервиса и так видно в самом сервисе. Локальный файл — нет. */
    fun canCopyLink(track: Track): Boolean = !track.title.isBlank() && ShareLinkCodec.data(track) != null

    /**
     * Текст для системного «Поделиться»: название и ссылка. [link] — ссылка Sonar (короткая или длинная); её нет —
     * ссылка сервиса; нет и её — делиться нечем (`null`).
     */
    fun shareText(track: Track, link: String? = null): String? =
        (link ?: publicLink(track))?.let { "${line(track)}\n$it" }

    /**
     * Тост после «Копировать ссылку» — только по факту. Буфер не принял — об этом, успех не показываем. Короткую просили и не
     * получили — говорим, что скопирована длинная; сервер не спрашивали (офлайн, не вошли) — это не неудача.
     */
    fun copyLinkToast(kind: ShareLinkKind, copied: Boolean): String = when {
        !copied -> t("Не удалось скопировать ссылку")
        kind == ShareLinkKind.LongAfterFailure -> t("Короткую ссылку получить не удалось — скопирована длинная")
        else -> t("Ссылка на трек скопирована")
    }

    /** Тост перед системным «Поделиться»: короткую не получили, уходит длинная; иначе молчим (как на iPhone). */
    fun shareFailureToast(kind: ShareLinkKind?): String? =
        if (kind == ShareLinkKind.LongAfterFailure) t("Короткую ссылку получить не удалось — отправляю длинную") else null
}

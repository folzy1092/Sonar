package com.folzy.sonar.features.menus

import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track

// Какие пункты в меню трека — без Compose, чтобы гонять в JVM-тесте. Порт состава `TrackSheet` iPhone
// (`Features/Menus/TrackSheet.swift`) в части, которая работает на Android: ♥, «+», «В очередь» (на iPhone — кнопки капсулы),
// «Следующим», артист, альбом, «Скачать» / «Удалить загрузку» (состояние строки — `DownloadMenuLogic`), «Удалить из плейлиста», «Поделиться». Очередь есть у любого трека, как на iPhone, — `available`
// пункты не прячет (там только бледнеет строка). Нет здесь: Sonar Mix по треку, обложка и аватар, «Играть из»,
// настроение, «Не интересно», «Чаще · Реже · Никогда» — они появятся вместе со своими функциями.
// **Менять в обоих местах: iOS `TrackSheet.swift`, Android.**

enum class TrackMenuAction { Like, AddToPlaylist, AddToQueue, PlayNext, GoToArtist, GoToAlbum, Download, RemoveFromPlaylist, Share }

object TrackMenuLogic {
    /**
     * Пункты сверху вниз. [canRemove] — меню открыто из своего плейлиста (строка знает, как убрать себя). Артист, альбом и
     * ссылка — только если у трека они есть: пункт без цели ничего бы не открыл.
     */
    fun actions(track: Track, canRemove: Boolean): List<TrackMenuAction> = buildList {
        add(TrackMenuAction.Like)
        add(TrackMenuAction.AddToPlaylist)
        add(TrackMenuAction.AddToQueue)
        add(TrackMenuAction.PlayNext)
        if (artist(track) != null) add(TrackMenuAction.GoToArtist)
        if (album(track) != null) add(TrackMenuAction.GoToAlbum)
        if (ServiceRegistry.serviceOf(track.ref) != ServiceID.Local) add(TrackMenuAction.Download)
        if (canRemove) add(TrackMenuAction.RemoveFromPlaylist)
        if (shareText(track) != null) add(TrackMenuAction.Share)
    }

    /** Главный артист с настоящей страницей: у SoundCloud без id приходит `sca:0` — такого исполнителя нет. */
    fun artist(track: Track): ArtistRef? = track.artists.firstOrNull { it.ref == track.mainArtistRef }

    fun album(track: Track): AlbumRef? = track.album?.takeIf { it.ref.isNotBlank() }

    /** «Исполнитель — Трек» — как `CopyText.track` iPhone. */
    fun line(track: Track): String = if (track.artist.isEmpty()) track.title else "${track.artist} — ${track.title}"

    /** Текст для системного «Поделиться»: название и ссылка сервиса; ссылки нет — делиться нечем (`null`). */
    fun shareText(track: Track): String? = track.url?.takeIf { it.isNotBlank() }?.let { "${line(track)}\n$it" }
}

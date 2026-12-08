package com.folzy.sonar.features.library

import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.ui.format.CompactNumber
import com.folzy.sonar.ui.format.Plural

// Подписи страниц исполнителя и альбома — порт `stats` и `subtitle` из `ArtistAlbumScreens.swift` iPhone. Чистые
// функции: язык и перевод приходят параметрами, поэтому проверяются на JVM без словарей приложения.

object PageText {
    private const val SEPARATOR = " · "

    private fun listeners(n: Int, lang: Lang, translate: (String) -> String) =
        "${CompactNumber.format(n, lang)} ${Plural.choose(n, "слушатель", "слушателя", "слушателей", lang, translate)}"

    /** «подписчиков»: число коротко и слово при числе — «109,3 тыс. подписчиков». */
    fun followers(n: Int, lang: Lang, translate: (String) -> String) =
        "${CompactNumber.format(n, lang)} ${Plural.choose(n, "подписчик", "подписчика", "подписчиков", lang, translate)}"

    /**
     * Строка под именем: «71,6 тыс. слушателей · 109,3 тыс. подписчиков»; чего у сервиса нет — не показываем; совсем
     * ничего — название сервиса [fallback].
     */
    fun artistStats(artist: Artist?, fallback: String, lang: Lang, translate: (String) -> String): String {
        val parts = buildList {
            artist?.listeners?.takeIf { it > 0 }?.let { add(listeners(it, lang, translate)) }
            artist?.followers?.takeIf { it > 0 }?.let { add(followers(it, lang, translate)) }
        }
        return if (parts.isEmpty()) fallback else parts.joinToString(SEPARATOR)
    }

    /** Подпись «число треков»: «8 треков». */
    fun tracks(n: Int, lang: Lang, translate: (String) -> String) =
        "$n ${Plural.choose(n, "трек", "трека", "треков", lang, translate)}"

    /** Под названием альбома: «Исполнитель · 2024 · 12 треков»; пока страница грузится — пусто. */
    fun albumSubtitle(album: Album?, trackCount: Int, lang: Lang, translate: (String) -> String): String {
        if (album == null) return ""
        val parts = buildList {
            add(album.artist)
            album.year?.let { add(it.toString()) }
            if (trackCount > 0) add(tracks(trackCount, lang, translate))
        }
        return parts.joinToString(SEPARATOR)
    }
}

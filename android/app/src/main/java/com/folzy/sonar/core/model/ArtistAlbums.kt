package com.folzy.sonar.core.model

/** Релизы страницы исполнителя: [albums] — альбомы и сборники, [singles] — синглы и EP. */
data class ArtistReleases(val albums: List<Album>, val singles: List<Album>)

/**
 * Релизы на странице исполнителя без дублей (explicit и clean одного релиза) и с синглами/EP отдельно от альбомов.
 * Менять в обоих местах: `windows/src/lib/artist-albums.ts` (`groupAlbums`) и iOS `ios/Sonar/Core/Library/ArtistAlbums.swift`.
 */
object ArtistAlbums {
    /**
     * Ключ дубля: заголовок без регистра и пробелов по краям + вид + год + число треков. Без вида ([Album.kind]) или без
     * числа треков (YouTube Music отдаёт 0) релизы не сравнить — ключа нет, склеивать нельзя.
     */
    private fun dupKey(a: Album): String? {
        val kind = a.kind
        if (kind.isNullOrEmpty() || a.trackCount <= 0) return null
        return "${a.title.trim().lowercase()}|$kind|${a.year ?: ""}|${a.trackCount}"
    }

    /** Сначала убирает дубли (остаётся первый; только релизы с известным видом и числом треков), затем single / ep → синглы. */
    fun group(albums: List<Album>): ArtistReleases {
        val seen = HashSet<String>()
        val main = ArrayList<Album>()
        val singles = ArrayList<Album>()
        for (a in albums) {
            val key = dupKey(a)
            if (key != null && !seen.add(key)) continue
            if (a.kind == "single" || a.kind == "ep") singles.add(a) else main.add(a)
        }
        return ArtistReleases(main, singles)
    }
}

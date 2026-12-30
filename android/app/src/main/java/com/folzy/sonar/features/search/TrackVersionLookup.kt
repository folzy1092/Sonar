package com.folzy.sonar.features.search

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.ServiceLink
import com.folzy.sonar.core.providers.CatalogLink

/** Только текстовый запрос, никаких догадок о цензуре, источнике или метаданных исходной записи. */
internal object TrackVersionLookup {
    private val spaces = Regex("[\\s\\p{Z}]+")
    private val address = Regex("(?i)(?:[a-z][a-z0-9+.-]*://|www\\.|spotify:|sonar:)")
    private val catalogAddress = Regex("(?i)(?:deezer|vk|play\\.spotify|snd)\\.(?:com|sc)/|try-sonar\\.ru/")
    private const val MAX_QUERY = 512
    // ASCII case-insensitive, one terminal catalog label only. Live/remix/radio edit remain distinct.
    private val editionSuffix = Regex("""(?:\((?i:clean|censored|explicit)\)|\[(?i:clean|censored|explicit)\])$""")

    fun query(track: Track): String? {
        val artist = spaces.replace(track.artist, " ").trim()
        val title = spaces.replace(track.title, " ").trim()
        if (artist.isEmpty() || title.isEmpty()) return null
        val raw = "$artist $title"
        if (!isText(raw)) return null
        val coreTitle = editionSuffix.replaceFirst(title, "").trim().ifEmpty { title }
        return "$artist $coreTitle"
    }

    fun isText(value: String): Boolean = value.isNotBlank() && value.length <= MAX_QUERY &&
        value.none { it.isISOControl() } && !address.containsMatchIn(value) && !catalogAddress.containsMatchIn(value) &&
        !value.split(spaces).any { ServiceLink.looksLikeLink(it.lowercase()) || CatalogLink.onCatalogHost(it) }
}

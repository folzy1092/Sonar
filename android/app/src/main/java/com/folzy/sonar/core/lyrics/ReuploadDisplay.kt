package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.text.TitlePair
import com.folzy.sonar.core.text.TitleSplit

/** Только подпись в плеере. Сам трек и ключи истории остаются исходными. См. ReuploadDisplay.swift. */
internal object ReuploadDisplay {
    private val version = Regex(
        """\s*([(\[][^()\[\]]*\b(?:remix|rmx|edit|mix|version|ver|sped ?up|slowed|reverb|nightcore|live|acoustic|cover|flip|bootleg|vip|extended|instrumental|mashup|remaster(?:ed)?)\b[^()\[\]]*[)\]])\s*$""",
        RegexOption.IGNORE_CASE,
    )

    fun eligible(ref: String?) = ref?.startsWith("sc:") == true || ref?.startsWith("yt:") == true

    fun title(rules: LyricsRuleSet, ref: String, artist: String, title: String): TitlePair? {
        if (!eligible(ref)) return null
        val folded = TitleSplit.fold(artist)
        rules.pair(ref)?.takeIf { it.display }?.let {
            if (TitleSplit.fold(it.artist) == folded && TitleSplit.fold(it.title) == TitleSplit.fold(title)) return null
            return TitlePair(it.artist.trim(), it.title.trim())
        }
        if (rules.isAuthor(artist)) return null
        val parsed = TitleSplit.searchPair(artist, title, rules.dash)
        if (parsed.artist.isBlank() || parsed.title.isBlank() || TitleSplit.fold(parsed.artist) == folded) return null
        val tail = version.find(title)?.groupValues?.get(1) ?: return parsed
        return if (TitleSplit.fold(tail) in TitleSplit.fold(parsed.title)) parsed
        else parsed.copy(title = parsed.title.trim() + " " + tail)
    }
}

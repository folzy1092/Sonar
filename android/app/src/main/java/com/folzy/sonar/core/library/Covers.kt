package com.folzy.sonar.core.library

import com.folzy.sonar.core.model.Track

/**
 * Обложки для коллажа без повторов (docs/POLISH_PROMPT.md п. 1). Зеркало iOS `Core/Library/Covers.swift` и ПК —
 * `windows/src/lib/covers.ts` и `src-tauri/src/store/covers.rs`. **Менять во всех местах: iOS, Windows, Android.**
 *
 * Повтор — тот же альбом, тот же адрес картинки после нормализации (без размера, схемы и `?…`) или, у
 * трека без альбома, тот же исполнитель + адрес. Идём по порядку и останавливаемся на четвёртой разной —
 * порядок стабильный. Итог: 4 разные → сетка 2×2; 1–3 → одна первая обложка; 0 → пусто (значок).
 * Сравнение по пикселям (perceptual hash) — потом, если повторы всё ещё будут видны.
 */
object Covers {
    /** Сколько обложек в сетке коллажа. */
    const val COLLAGE_SIZE = 4

    // (шаблон, чем заменить) — размер в имени файла SoundCloud, в конце пути Яндекса, в параметре YouTube
    private val sizePatterns: List<Pair<Regex, String>> = listOf(
        Regex("""-(t\d+x\d+|large|crop|original|small|tiny|badge|mini|medium)(\.\w+)$""", RegexOption.IGNORE_CASE) to "$2",
        Regex("""/(%%|m?\d+x\d+)$""", RegexOption.IGNORE_CASE) to "",
        Regex("""=(w\d+-h\d+|s\d+)[^/]*$""", RegexOption.IGNORE_CASE) to "",
    )

    /** Адрес обложки без схемы, `?…`, `#…` и размера (SoundCloud, Яндекс, YouTube). */
    fun key(url: String): String {
        var u = url.trim { it == ' ' || it == '\t' }
        val scheme = u.indexOf("://")
        u = when {
            scheme >= 0 -> u.substring(scheme + 3)
            u.startsWith("//") -> u.substring(2)
            else -> u
        }
        val cut = u.indexOfFirst { it == '?' || it == '#' }
        if (cut >= 0) u = u.substring(0, cut)
        for ((regex, template) in sizePatterns) u = regex.replace(u, template)
        return u.lowercase()
    }

    /** До [limit] разных обложек по порядку списка. */
    fun distinct(tracks: List<Track>, limit: Int = COLLAGE_SIZE): List<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>()
        for (track in tracks) {
            if (out.size >= limit) break
            val url = track.coverUrl
            if (url.isNullOrEmpty()) continue
            val urlKey = key(url)
            val album = track.album?.ref
            val keys = if (!album.isNullOrEmpty()) {
                listOf("u:$urlKey", "a:$album")
            } else {
                val artist = track.artist.trim { it == ' ' || it == '\t' }.lowercase()
                listOf("u:$urlKey", "p:$artist|$urlKey")
            }
            if (keys.any { it in seen }) continue
            seen.addAll(keys)
            out.add(url)
        }
        return out
    }

    /**
     * Коллажи соседних полок Главной: сначала свои обложки, чьи ref, альбом
     * и нормализованный адрес еще не показаны. Размер коллажа сохраняем
     * (4 или 1); оставшиеся места добираем из той же полки, если нужно.
     * Треки, порядок и причины рекомендаций остаются без изменений.
     */
    fun shelfCollages(rows: List<List<Track>>): List<List<String>> {
        val used = HashSet<String>()
        return rows.map { tracks ->
            val local = HashSet<String>()
            val candidates = ArrayList<Pair<String, List<String>>>()
            for (track in tracks) {
                val url = track.coverUrl?.takeIf { it.isNotEmpty() } ?: continue
                val keys = mutableListOf("u:${key(url)}")
                track.album?.ref?.takeIf { it.isNotEmpty() }?.let { keys.add("a:$it") }
                if (keys.any { it in local }) continue
                local.addAll(keys)
                if (track.ref.isNotEmpty()) keys.add("r:${track.ref}")
                candidates.add(url to keys)
            }
            if (candidates.isEmpty()) return@map emptyList()
            val count = if (candidates.size >= COLLAGE_SIZE) COLLAGE_SIZE else 1
            val seen = HashSet(used)
            val picked = ArrayList<Int>()
            for (i in candidates.indices) {
                if (picked.size >= count) break
                val keys = candidates[i].second
                if (keys.any { it in seen }) continue
                picked.add(i)
                seen.addAll(keys)
            }
            // Сохраняем 2x2 при наличии четырех своих разных обложек,
            // даже если часть уже показана в соседней полке.
            for (i in candidates.indices) {
                if (picked.size >= count) break
                if (i !in picked) picked.add(i)
            }
            picked.forEach { used.addAll(candidates[it].second) }
            picked.map { candidates[it].first }
        }
    }

    /** Что рисовать: 4 разные — сетка, иначе одна первая обложка, или пусто. */
    fun collage(tracks: List<Track>): List<String> {
        val covers = distinct(tracks)
        return if (covers.size >= COLLAGE_SIZE) covers else covers.take(1)
    }
}

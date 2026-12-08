package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.providers.Journal
import com.folzy.sonar.core.text.TitlePair
import com.folzy.sonar.core.text.TitleSplit
import com.folzy.sonar.core.text.TrackText
import com.folzy.sonar.core.text.trimmedText
import kotlinx.coroutines.CancellationException

// Порядок поиска текста — порт `ios/Sonar/Core/Lyrics/LyricsSearch.swift` (на ПК — `windows/src-tauri/src/lyrics/search.rs`;
// docs/TITLE_SPLIT.md «Порядок поиска текста», как в selfbot `fetch_any`). **Менять во всех местах: ПК, iOS, Android.**
// 1. обычная пара в lrclib — как есть → ядро названия → ключевые слова;
// 2. только если синхронного нет — варианты перезалива `TitleSplit.reuploadVariants` по очереди (у перезаливщика из правил —
//    первыми); не нашлось ни по одному — промах на `LyricsRules.VARIANT_RECHECK_MS`, сетевой сбой — не промах;
// 3. Genius — по `TitleSplit.searchPair` (настоящий артист + чистое название); у автора из `authors` — ник и название
//    как есть. NetEase (пословный YRC на iOS) на Android не перенесён;
// 4. нет синхронного нигде — простой текст из lrclib.
// Ручная пара из правил — вместо всех шагов; трек из «игнора» не ищется.

/** Пары для lrclib и одна пара для Genius. */
data class LyricsPlan(
    val normal: List<TitlePair>,
    val variants: List<TitlePair>,
    val variantsFirst: Boolean,
    val other: TitlePair,
)

class LyricsFinder(
    private val transport: LyricsTransport,
    private val rules: LyricsRules,
    private val journal: Journal = Journal.None,
) : LyricsProviding {
    override suspend fun find(query: LyricsQuery): Lyrics? {
        if (query.key.isNotEmpty()) rules.refreshIfDue(transport)
        return find(query, rules.now())
    }

    /** Ручная перепроверка трека — варианты перезалива пробовать снова. */
    override suspend fun recheck(key: String) = rules.forgetMiss(key)

    /** Найти текст. `null` — текста нигде нет; ошибка — сеть не ответила (не кэшировать как «нет»). */
    suspend fun find(query: LyricsQuery, now: Long): Lyrics? {
        val ruleSet = rules.current
        if (query.key.isNotEmpty() && ruleSet.isIgnored(query.key)) return null
        val missFresh = query.key.isNotEmpty() && rules.missIsFresh(query.key, now)
        val plan = plan(query, ruleSet, missFresh)
        val stages = if (plan.variantsFirst) {
            listOf(plan.variants to true, plan.normal to false)
        } else {
            listOf(plan.normal to false, plan.variants to true)
        }

        val pass = LrclibPass(Lrclib(transport), query.duration)
        for ((pairs, isVariant) in stages) {
            pass.tryPairs(pairs)?.let { (found, pair) ->
                if (isVariant) journal.note("тексты: текст нашёлся по названию перезалива «${pair.artist}» — «${pair.title}»")
                return found
            }
            if (pass.failed != null) break
            if (isVariant && pairs.isNotEmpty() && query.key.isNotEmpty()) rules.rememberMiss(query.key, now)
        }

        val other = plan.other
        try {
            Genius(transport).text(other.artist, other.title)?.let { text ->
                val lines = LyricsParser.plainLines(Genius.stripSections(text))
                if (lines.isNotEmpty()) return Lyrics.build(lines, synced = false, source = Lyrics.GENIUS)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (pass.failed == null && pass.plain == null) pass.failed = error
        }

        pass.plain?.let { plain ->
            val lines = LyricsParser.plainLines(plain)
            if (lines.isNotEmpty()) return Lyrics.build(lines, synced = false, source = Lyrics.LRCLIB)
        }
        pass.failed?.let { throw it }
        return null
    }

    companion object {
        /** Пара без повторов (без учёта регистра и знаков). */
        fun samePair(a: TitlePair, b: TitlePair): Boolean =
            TrackText.norm(a.artist) == TrackText.norm(b.artist) && TrackText.norm(a.title) == TrackText.norm(b.title)

        /** Как есть → ядро названия → ключевые слова, без повторов. */
        fun attempts(artist: String, title: String): List<TitlePair> {
            val keyword = TrackText.keywordTitle(title)
            val out = mutableListOf<TitlePair>()
            for (t in listOf(title, keyword.core, keyword.keywords)) {
                val pair = TitlePair(artist, t)
                if (t.trimmedText().isNotEmpty() && out.none { samePair(it, pair) }) out += pair
            }
            return out
        }

        fun plan(query: LyricsQuery, rules: LyricsRuleSet, missFresh: Boolean): LyricsPlan {
            rules.pair(query.key)?.let { manual ->
                return LyricsPlan(
                    normal = attempts(manual.artist, manual.title),
                    variants = emptyList(),
                    variantsFirst = false,
                    other = TitlePair(manual.artist, manual.title),
                )
            }
            val normal = attempts(query.artist, query.title)
            val variants = if (query.key.isNotEmpty() && missFresh) {
                emptyList()
            } else {
                TitleSplit.reuploadVariants(query.artist, query.title, rules.dash).filter { v -> normal.none { samePair(it, v) } }
            }
            // у автора из `authors` ник — настоящий артист: Genius ищет «ник + название как есть», без разбора
            // «артист - трек» (иначе подтянут чужую песню). Менять в обоих местах: ПК `lyrics/search.rs` `plan`.
            val isAuthor = rules.isAuthor(query.artist)
            val other = if (isAuthor) {
                TitlePair(query.artist, query.title)
            } else {
                TitleSplit.searchPair(query.artist, query.title, rules.dash)
            }
            return LyricsPlan(normal, variants, rules.isReuploader(query.artist) && !isAuthor, other)
        }
    }
}

/** Что lrclib уже дал: простой текст про запас и сбой сети. */
private class LrclibPass(private val lrclib: Lrclib, private val duration: Double) {
    var plain: String? = null
    var failed: Exception? = null

    /** Синхронный текст по первой подходящей паре и сама пара. Сбой сети — `failed`, дальше не спрашиваем. */
    suspend fun tryPairs(pairs: List<TitlePair>): Pair<Lyrics, TitlePair>? {
        for (pair in pairs) {
            val found = try {
                lrclib.fetch(pair.artist, pair.title, duration)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                failed = error
                return null // lrclib лежит — дальше спрашивать бесполезно
            }
            found.synced?.let { synced ->
                val lines = LyricsParser.parseLRC(synced, duration)
                if (lines.isNotEmpty()) return Lyrics.build(lines, synced = true, source = Lyrics.LRCLIB) to pair
            }
            if (plain == null) plain = found.plain
        }
        return null
    }
}

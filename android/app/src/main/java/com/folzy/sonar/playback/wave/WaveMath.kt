package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.library.ArtistPrefs
import com.folzy.sonar.core.history.Taste
import com.folzy.sonar.core.model.Track
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Чистая математика волны Sonar Mix — порт iOS `Playback/MyWave.swift` `WaveMath` (менять в обоих местах; на ПК — `wave.rs`,
 * **правила общие во всех местах**). Здесь же общие помощники Главной (`HomeFeed`): привычные артисты и выборка без повторов.
 * Без сети и состояния — тесты гоняют на JVM. Случайность и шум приходят лямбдой, время — числом (день от 1970-01-01).
 */
object WaveMath {
    /** Привычные артисты (ref): главные артисты свежих Любимых, потом недавнего — уникально. */
    fun favoriteArtistRefs(liked: List<Track>, recent: List<Track>, limit: Int): List<String> {
        val out = LinkedHashSet<String>()
        for (track in liked.take(LIKED_SCAN) + recent) {
            if (out.size >= limit) break
            track.mainArtistRef?.let(out::add)
        }
        return out.toList()
    }

    /** k случайных без повторов, в порядке выборки. */
    fun <T> sample(items: List<T>, k: Int, random: () -> Double): List<T> {
        val rest = items.toMutableList()
        val out = ArrayList<T>(minOf(k, rest.size))
        while (out.size < k && rest.isNotEmpty()) {
            val i = minOf(rest.size - 1, (random() * rest.size).toInt())
            out.add(rest.removeAt(i))
        }
        return out
    }

    private const val LIKED_SCAN = 300

    /** Размер порции. */
    const val PORTION = 10

    /** Не больше стольких треков артиста за сессию. */
    const val SESSION_ARTIST_CAP = 4

    /** Не больше стольких треков порции от одного сида (мягкий лимит). */
    const val SEED_CAP = 4

    /** Не больше стольких треков артиста в одной порции. */
    private const val PORTION_ARTIST_CAP = 2

    /** Шум оценки: `noise() * NOISE`. */
    private const val NOISE = 0.3

    /** Шум «забытых любимых». */
    private const val LIKED_NOISE = 0.6

    /** Похожих от каждого сида: «Обычное» — 25, остальным — 35 (есть из чего выбрать подходящее). */
    fun similarLimit(mode: WaveMode): Int = if (mode == WaveMode.Own) 25 else 35

    /** Настроения — группы тегов MIREX плюс жанры, что обычно туда ложатся (`wave.rs` `MOODS` 1:1). */
    val moods: List<Pair<WaveMode, List<String>>> = listOf(
        WaveMode.Hard to listOf(
            "phonk", "drift", "hardstyle", "hardcore", "drill", "trap", "rage", "metal", "rock", "punk", "dubstep", "dnb",
            "drum & bass", "drum and bass", "breakcore", "jersey", "hard", "aggressive", "brazilian", "funk", "techno",
            "industrial", "rusrap", "hip-hop", "hiphop", "rap", "energetic", "workout", "gym", "intense", "angry", "энерг",
        ),
        WaveMode.Calm to listOf(
            "lofi", "lo-fi", "chill", "ambient", "acoustic", "piano", "jazz", "calm", "relax", "classical", "instrumental",
            "soul", "r&b", "rnb", "downtempo", "bossa", "folk", "mellow", "soothing", "serene", "lounge", "спокой",
        ),
        WaveMode.Sad to listOf(
            "sad", "emo", "depress", "melanchol", "slowed", "reverb", "heartbreak", "lonely", "cry", "alone", "grief", "tears",
            "cloud rap", "cloudrap", "dark", "gloomy", "sorrow", "sadcore", "грус", "одинок", "слёз", "слез", "печал", "тоск",
            "меланхол",
        ),
        WaveMode.Fun to listOf(
            "pop", "dance", "house", "disco", "party", "happy", "summer", "hyperpop", "electro", "edm", "club", "remix",
            "sped up", "nightcore", "funk", "k-pop", "kpop", "upbeat", "feel good", "sunny", "cheerful", "latin", "весел",
            "радост", "лето",
        ),
        WaveMode.Night to listOf(
            "night", "midnight", "nocturn", "darkwave", "synthwave", "retrowave", "outrun", "vaporwave", "witch house",
            "trip-hop", "trip hop", "triphop", "deep house", "after hours", "afterhours", "city pop", "noir", "neo-soul",
            "neo soul", "dark", "ночь", "ночн", "полноч",
        ),
        WaveMode.Sleep to listOf(
            "sleep", "lullaby", "ambient", "drone", "meditat", "new age", "white noise", "rain sounds", "nature sounds",
            "dreamy", "dream pop", "healing", "432hz", "soft piano", "сон", "колыбел", "засып", "медитац",
        ),
        WaveMode.Popular to listOf(
            "hits", "chart", "top 40", "top 50", "top 100", "viral", "tiktok", "trending", "mainstream", "billboard", "хиты",
            "чарт", "тренд",
        ),
        WaveMode.Focus to listOf(
            "focus", "study", "concentrat", "instrumental", "lofi", "lo-fi", "chillhop", "jazzhop", "classical", "piano",
            "post-rock", "post rock", "minimal", "soundtrack", "score", "beats to", "coding", "фокус", "концентрац", "учёб",
            "учеб",
        ),
    )

    /** Популярность трека по числу прослушиваний: 1 тыс. и меньше — 0, 10 млн и больше — 1 (логарифм). Число неизвестно — 0. */
    fun popularity(track: Track): Double {
        val plays = track.plays ?: return 0.0
        return ((log10(plays.toDouble() + 1) - 3) / 4).coerceIn(0.0, 1.0)
    }

    /**
     * Насколько трек подходит настроению (`mood_fit`): совпал по жанру / тегам / названию — плюс (1.6…2.2), похож на другое
     * настроение — −0.8, ничего не известно — 0. Не настроение — 0.
     */
    fun moodFit(mode: WaveMode, track: Track): Double {
        if (!mode.isMood) return 0.0
        val text = "${(track.tags ?: "").lowercase()} ${track.title.lowercase()}"
        var own = 0
        var other = 0
        for ((m, words) in moods) {
            val n = words.count { text.contains(it) }
            if (m == mode) own = n else other = max(other, n)
        }
        if (own > 0) return 1.6 + 0.3 * (min(own, 3) - 1) - (if (other > own) 0.4 else 0.0)
        return if (other > 0) -0.8 else 0.0
    }

    /**
     * Настроение с учётом своих тегов (`wave.rs` `mood_score`): у трека есть свой тег — подошёл настроению `TrackMoods.OWN_FIT`
     * (выше любого жанра), не подошёл — `OWN_MISS`; тегов нет — по жанру ([moodFit]).
     */
    fun moodScore(mode: WaveMode, track: Track, own: Map<String, List<String>>): Double {
        if (!mode.isMood) return 0.0
        val tags = own[track.ref]
        if (!tags.isNullOrEmpty()) {
            return if (tags.any { TrackMoods.fits(it, mode.raw) }) TrackMoods.OWN_FIT else TrackMoods.OWN_MISS
        }
        return moodFit(mode, track)
    }

    /**
     * Треки со своим тегом под настроение (`own_mood_refs`), кроме слушанных недавно: их добавляют к Любимым в пул «забытых
     * любимых». Порядок — по ref, чтобы не зависеть от словаря.
     */
    fun ownMoodRefs(own: Map<String, List<String>>, mode: WaveMode, recent: Set<String>): List<String> {
        if (!mode.isMood) return emptyList()
        return own.filter { (ref, tags) -> ref !in recent && tags.any { TrackMoods.fits(it, mode.raw) } }.keys.sorted()
    }

    /** Знакомое и новое по режиму: [maxUnknown] — сколько незнакомых артистов пускать в порцию (null — без лимита), [minPlays] — порог. */
    data class Familiarity(val maxUnknown: Int?, val minPlays: Int)

    /**
     * Знакомое и новое по режиму (`familiarity`): сколько незнакомых артистов пустить в порцию из [n] и порог прослушиваний
     * SoundCloud для незнакомых. «Обычное» — до 30 %, настроения — до 40 %, волна по треку — до 50 %, «Популярное» — до 60 %
     * (хиты чужих артистов — его суть) и только заметные треки.
     */
    fun familiarity(mode: WaveMode, bySeed: Boolean, n: Int = PORTION): Familiarity {
        fun share(k: Double) = (n * k).roundToInt()
        if (bySeed) return Familiarity(share(0.5), 300)
        return when (mode) {
            WaveMode.Own -> Familiarity(share(0.3), 1000)
            WaveMode.Popular -> Familiarity(share(0.6), 50_000)
            // новинки соседей часто ещё без прослушиваний: ни доли, ни порога
            WaveMode.Fresh -> Familiarity(null, 0)
            else -> Familiarity(share(0.4), 1000)
        }
    }

    /** Сколько своих «забытых» лайков в порции (`liked_share`): «Обычное» — 3, настроение — 2, по треку — 0. */
    fun likedShare(mode: WaveMode, bySeed: Boolean): Int {
        if (bySeed) return 0
        return if (mode == WaveMode.Own) 3 else if (mode.isMood) 2 else 0
    }

    // «Свежее» — порт `wave.rs` (`day_number`, `is_fresh`, `fresh_pool`), менять во всех местах

    /** Релизы не старше стольких дней. */
    const val FRESH_DAYS = 30

    /** Свежих меньше — честная плашка «Свежего мало» и добор треками, которых нет в прослушиваниях. */
    const val FRESH_MIN = 10

    private const val DATE_LENGTH = 10
    private const val DAY_MS = 86_400_000L

    /** Номер дня от 1970-01-01 по `YYYY-MM-DD` (время после даты не смотрим). Кривая строка — null. */
    fun dayNumber(ymd: String): Int? {
        val b = ymd.toByteArray(Charsets.UTF_8).take(DATE_LENGTH)
        if (b.size != DATE_LENGTH || b[4] != DASH || b[7] != DASH) return null
        fun num(range: IntRange): Int? {
            var out = 0
            for (i in range) {
                if (b[i] < ZERO || b[i] > NINE) return null
                out = out * 10 + (b[i] - ZERO)
            }
            return out
        }
        var y = num(0..3) ?: return null
        val m = num(5..6) ?: return null
        val d = num(8..9) ?: return null
        if (m !in 1..12 || d !in 1..31) return null
        // Говард Хиннант, days_from_civil
        if (m <= 2) y -= 1
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    private const val DASH = '-'.code.toByte()
    private const val ZERO = '0'.code.toByte()
    private const val NINE = '9'.code.toByte()

    /** Сегодняшний номер дня (UTC); [nowMs] — миллисекунды Unix. */
    fun today(nowMs: Long): Int = Math.floorDiv(nowMs, DAY_MS).toInt()

    /** Дата известна и не старше [FRESH_DAYS] (на день вперёд — можно: часовые пояса сервисов). */
    fun isFresh(released: String?, today: Int): Boolean {
        val day = released?.let(::dayNumber) ?: return false
        return today - day in -1..FRESH_DAYS
    }

    /** Кандидаты «Свежего»: дата свежая, трек ни разу не играл, без 👎 и «Никогда», доступен; один ref — один раз. */
    fun freshPool(cands: List<DatedTrack>, today: Int, played: Set<String>, filter: WaveFilter): List<Track> {
        val seen = HashSet<String>()
        return cands.mapNotNull { c ->
            val t = c.track
            val ok = isFresh(c.released, today) && t.available && t.ref !in played && t.ref !in filter.banned &&
                !filter.isNever(t) && seen.add(t.ref)
            if (ok) t else null
        }
    }

    /**
     * Сиды порции (ref треков). Волна по треку — он и 2 последних зашедших; сессия уже идёт — 3 последних зашедших + 2 свежих
     * лайка + 1 старый («разведка»); начало — 5 из свежих лайков и дослушанного + 1 старый лайк; ничего нет — недавнее.
     */
    fun seeds(
        seed: Track?,
        good: List<Track>,
        likes: List<String>,
        finished: List<String>,
        recent: List<String>,
        mode: WaveMode = WaveMode.Own,
        random: () -> Double,
    ): List<String> {
        if (seed != null) {
            val out = mutableListOf(seed.ref)
            for (track in good.asReversed()) {
                if (track.ref != seed.ref && out.size < 3) out.add(track.ref)
            }
            return out
        }
        val fresh = likes.take(15)
        val old = if (likes.size > 15) likes.subList(15, min(likes.size, 300)) else emptyList()
        val live = good.asReversed().take(3).map { it.ref }
        if (live.isNotEmpty()) {
            val out = live.toMutableList()
            out += sample(fresh.filter { it !in out }, 2, random)
            out += sample(old.filter { it !in out }, 1, random)
            return out
        }
        var pool = fresh
        for (ref in finished.take(10)) if (ref !in pool) pool = pool + ref
        if (pool.isEmpty()) pool = recent.take(10)
        // настроение — больше сидов, чтобы было из чего выбрать подходящее
        val out = sample(pool, if (mode.isMood) 8 else 5, random).toMutableList()
        out += sample(old.filter { it !in out }, 1, random)
        return out
    }

    /** Оценка кандидата без шума: признаки × веса режима сессии (`wave.rs` `features` · `weights`). */
    fun score(track: Track, taste: Taste, origin: WaveOrigin, session: WaveSession): Double {
        val w = WaveWeights.of(session.mode)
        val known = if (taste.isKnown(track)) 1.0 else 0.0
        val liked = if (taste.likesArtist(track)) 1.0 else 0.0
        val votes = ((origin.votes[track.ref] ?: 1) - 1).coerceIn(0, 3).toDouble()
        val rank = origin.rank[track.ref] ?: 0.0
        val live = if (track.ref in origin.fromSession) 1.0 else 0.0
        val skippedArtist = if (track.artistKey in session.skippedArtists) 1.0 else 0.0
        val trackSkips = min(taste.trackSkips[track.ref] ?: 0.0, 2.0)
        val skipRate = track.artistKeys.minOfOrNull { key ->
            val plays = taste.plays[key] ?: 0.0
            val skips = taste.skips[key] ?: 0.0
            skips / (plays + skips + 1)
        } ?: 0.0
        return w.affinity * taste.affinity(track) + w.likedArtist * liked + w.known * known + w.fresh * (1 - known) +
            w.votes * votes + w.rank * rank + w.fromSession * live + w.sessionSkipped * skippedArtist +
            w.trackSkips * trackSkips + w.mood * moodScore(session.mode, track, taste.ownMoods) + w.skipRate * skipRate +
            w.popularity * popularity(track) + ArtistPrefs.WEIGHT * taste.pref(track)
    }

    /**
     * Порция из [n]: без дублей и фильтрованных, не два одинаковых артиста подряд (и не тот, что только что звучал, первым),
     * ≤ 2 трека артиста в порции и ≤ 4 за сессию, ≤ 4 от одного сида (второй проход добирает без этого лимита). [relaxed] —
     * разрешить слушанное за 7 дней. Поверх — повторы исполнителей ([rules], по умолчанию окно сессии): сначала любой
     * кандидат без повтора, потом ослабленный интервал, потом лимит окна. [onStats] — диагностика ослаблений.
     */
    fun pick(
        candidates: List<Track>,
        taste: Taste,
        origin: WaveOrigin,
        session: WaveSession,
        filter: WaveFilter,
        n: Int = PORTION,
        relaxed: Boolean = false,
        noise: () -> Double,
        onStats: ((WaveRepeats.Stats) -> Unit)? = null,
        rules: WaveRepeats.Repeats = session.repeats(),
    ): List<Track> {
        val served = session.servedCount
        val seen = HashSet<String>()
        var pool = candidates.filter { track ->
            val artist = track.artistKey
            track.available && seen.add(track.ref) &&
                track.ref !in filter.banned && track.ref !in filter.exclude &&
                (filter.evidence == null || track.ref in filter.evidence) &&
                (relaxed || track.ref !in filter.recent) &&
                artist !in filter.pausedArtists && !filter.isNever(track) &&
                (served[artist] ?: 0) < SESSION_ARTIST_CAP &&
                (filter.minPlaysUnknown == 0 || taste.isKnown(track) || (track.plays ?: Int.MAX_VALUE) >= filter.minPlaysUnknown)
        }
        // настроение: подходящих хватает — неподходящие мимо совсем; Сон и Концентрация строже — только подходящие словарю,
        // если их на порцию с запасом
        if (session.mode.isMood) {
            val fit = { t: Track -> moodScore(session.mode, t, taste.ownMoods) }
            val fits = pool.count { fit(it) > 0 }
            if (session.mode.isFunctional && fits >= n * 2) {
                pool = pool.filter { fit(it) > 0 }
            } else if (fits >= n * 3) {
                pool = pool.filter { fit(it) >= 0 }
            }
        }
        val scored = pool.map { it to score(it, taste, origin, session) + noise() * NOISE }
            .sortedByDescending { it.second }
            .map { it.first }
        val keys = scored.map(WaveRepeats::keys)
        val raw = filter.discovery
        val order = if (raw != null) {
            val ranked = scored.mapIndexed { i, track ->
                WaveDiscovery.Choice(
                    track.ref, track.artistKey, origin.seedOf[track.ref], taste.isKnown(track),
                    track.ref in filter.fresh, track.ref in filter.forgotten, filter.evidence?.get(track.ref) ?: 0, keys[i],
                )
            }
            WaveDiscovery.fromSetting(raw).order(
                ranked, n, served, session.servedArtists.takeLast(3).toSet(),
                PORTION_ARTIST_CAP, SESSION_ARTIST_CAP, SEED_CAP, rules,
            )
        } else {
            arrange(scored, keys, rules, taste, origin, session, filter, n)
        }
        if (onStats != null) {
            val taken = order.toHashSet()
            onStats(rules.audit(order.map(keys::get), keys.filterIndexed { i, _ -> i !in taken }))
        }
        return order.map(scored::get)
    }

    /**
     * Расстановка отсортированных кандидатов: лимиты артиста, сида и незнакомых; проходы — с лимитом сида, без него, потом
     * с ослабленным интервалом повторов и с ослабленным лимитом окна. На место — наименьшая цена повтора, при равной —
     * выше по рейтингу. Совпадает с `wave.rs` `arrange`.
     */
    private fun arrange(
        scored: List<Track>,
        keys: List<WaveRepeats.Keys>,
        rules: WaveRepeats.Repeats,
        taste: Taste,
        origin: WaveOrigin,
        session: WaveSession,
        filter: WaveFilter,
        n: Int,
    ): List<Int> {
        val served = session.servedCount
        val out = mutableListOf<Int>()
        val used = BooleanArray(scored.size)
        val perArtist = HashMap<String, Int>()
        val perSeed = HashMap<String, Int>()
        var unknown = 0
        val maxUnknown = filter.maxUnknown ?: Int.MAX_VALUE
        val tail = session.servedArtists.takeLast(3).toSet()
        for ((capSeeds, maxLevel) in listOf(true to 0, false to 0, false to 1, false to 2)) {
            while (out.size < n) {
                val chosen = out.map(keys::get)
                val last = out.lastOrNull()?.let { scored[it].artistKey }
                var best = -1
                var bestCost = WaveRepeats.Cost(Int.MAX_VALUE)
                for ((i, t) in scored.withIndex()) {
                    if (used[i]) continue
                    val a = t.artistKey
                    val count = perArtist[a] ?: 0
                    val fits = !(out.isEmpty() && a in tail) &&
                        (unknown < maxUnknown || taste.isKnown(t)) &&
                        last != a &&
                        count < PORTION_ARTIST_CAP &&
                        count + (served[a] ?: 0) < SESSION_ARTIST_CAP &&
                        (!capSeeds || origin.seedOf[t.ref]?.let { (perSeed[it] ?: 0) < SEED_CAP } ?: true)
                    if (!fits) continue
                    val cost = rules.cost(chosen, keys[i])
                    if (cost.level <= maxLevel && cost < bestCost) {
                        best = i
                        bestCost = cost
                    }
                }
                if (best < 0) break
                val t = scored[best]
                if (!taste.isKnown(t)) unknown += 1
                perArtist.merge(t.artistKey, 1, Int::plus)
                origin.seedOf[t.ref]?.let { perSeed.merge(it, 1, Int::plus) }
                used[best] = true
                out += best
            }
        }
        return out
    }

    /** Порция с запасными проходами (как `wave_portion`): знакомого не хватило на половину — без лимита незнакомых; меньше трёх — и со слушанным за неделю. */
    fun portion(
        candidates: List<Track>,
        taste: Taste,
        origin: WaveOrigin,
        session: WaveSession,
        filter: WaveFilter,
        n: Int = PORTION,
        noise: () -> Double,
        onStats: ((WaveRepeats.Stats) -> Unit)? = null,
    ): List<Track> {
        // диагностика повторов — от того прохода, чья порция ушла в очередь
        fun run(f: WaveFilter, relaxed: Boolean): Pair<List<Track>, WaveRepeats.Stats> {
            var stats = WaveRepeats.Stats()
            val out = pick(candidates, taste, origin, session, f, n, relaxed, noise, onStats?.let { { s: WaveRepeats.Stats -> stats = s } })
            return out to stats
        }
        var (out, used) = run(filter, false)
        if (filter.discovery != null) {
            if (out.size < minOf(n, 3) && session.mode != WaveMode.Fresh) {
                val retry = run(filter, true)
                if (retry.first.size > out.size) {
                    out = retry.first
                    used = retry.second
                }
            }
        } else {
            val open = filter.copy(maxUnknown = null)
            if (out.size < n / 2 && filter.maxUnknown != null) run(open, false).let { out = it.first; used = it.second }
            if (out.size < 3) run(open, true).let { out = it.first; used = it.second }
        }
        onStats?.invoke(used)
        return out
    }

    /** «Забытые любимые»: лайки, что не играли 30 дней, лучшие по вкусу, артисты не повторяются. */
    fun pickLiked(
        liked: List<Track>,
        taste: Taste,
        session: WaveSession,
        filter: WaveFilter,
        playedMonth: Set<String>,
        k: Int,
        noise: () -> Double,
    ): List<Track> {
        if (k <= 0) return emptyList()
        val served = session.servedCount
        val scored = liked.filter { t ->
            t.available && t.ref !in filter.banned && t.ref !in filter.exclude && t.ref !in playedMonth &&
                (filter.evidence == null || t.ref in filter.evidence) &&
                t.artistKey !in filter.pausedArtists && !filter.isNever(t) && (served[t.artistKey] ?: 0) < SESSION_ARTIST_CAP &&
                (!session.mode.isMood || moodScore(session.mode, t, taste.ownMoods) > 0)
        }
            .map { it to taste.affinity(it) - 0.6 * min(taste.trackSkips[it.ref] ?: 0.0, 2.0) + noise() * LIKED_NOISE }
            .sortedByDescending { it.second }
        val artists = HashSet<String>()
        return scored.map { it.first }.filter { artists.add(it.artistKey) }.take(k)
    }

    /** Свои лайки — на места 2, 5, 8 (первым всегда новое); рядом тот же артист — место дальше. */
    fun insertLiked(portion: List<Track>, liked: List<Track>, n: Int = PORTION): List<Track> {
        val out = portion.toMutableList()
        val taken = out.mapTo(HashSet()) { it.ref }
        for ((slot, track) in listOf(2, 5, 8).zip(liked.filter { it.ref !in taken })) {
            val a = track.artistKey
            val fits = { i: Int ->
                i > 0 && i <= out.size &&
                    out[i - 1].artistKey != a &&
                    (i == out.size || out[i].artistKey != a) &&
                    out.count { it.artistKey == a } < PORTION_ARTIST_CAP
            }
            val at = (min(slot, out.size)..out.size).firstOrNull(fits)
            if (at != null) out.add(at, track)
        }
        return out.take(n)
    }
}

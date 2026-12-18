package com.folzy.sonar.playback.wave

import java.security.MessageDigest

object WaveStyle {
    private val codes = listOf("en", "ru", "es", "uk", "de", "pl")
    private val words = listOf(
        "the and you that this they their there where when what with from for have has had were was will would could should been being because into between without about again underneath before after every your yours while ourselves through never always something somebody nothing everything still tonight feel heart light night only why away through holding we me my wanted walking mountains streets return take going learning waiting can shall alone home speak lonely",
        "это что чтобы как когда где куда уже ещё если между через потому для меня тебя тебя ему неё нами наших твоих свой мои твой всем только совсем здесь снова никогда всегда почему который которая будет были было даже этого твоё душа сердце ночь домой дороги улицы никто увидеть понять идти люблю помню один сегодня завтра холод тепло небо вместе станем слышу светят сейчас знаю слышишь жду вокруг возле тихо едва разбуди неужели",
        "los las una uno unos unas del para pero porque donde cuando como aunque desde hasta estoy estamos eres tengo tenemos tienes quieren quieren nunca ahora noche calles calles corazón cielo mañana siempre puedo quiero contigo nosotros vuestras nuestros nuestras nosotros aquello sobre nada nadie vida deseo fuera espacio volver siento conocer caminar ciudad mis tus esta este aquí allá ayer quizás mientras alrededor silencio escuchar primero voy canción",
        "що щоб який яка якого коли куди звідки зараз навколо поруч відтоді тому через після проте поки треба мене тебе вони вчора сьогодні завтра ніч світло серце небо мій твій свої їду їй його її цієї цією вже іще ніколи завжди чому люблю пам’ятаю памятаю знаю чую бачу тихенько залишу чекати місто вулиці ходити збираю навіть також разом повертатися хочу тобі дуже немає будь має український",
        "der die das den dem des ein eine einer und ich mich dich sich kein nicht nach doch noch waren wird werden wurde jetzt heute morgen immer nie wegen zwischen deshalb obwohl vielleicht schon einmal zurück zuhause dabei für durch ohne oder sondern dort etwas alles mein deine euch unser seine uns ihr gehen sehen hören bleiben kennen leben leben liebe straße stadt nacht allein leise kalt warm",
        "oraz albo żeby jestem jesteśmy będzie będziemy który która gdzie kiedy tutaj teraz zawsze nigdy tylko jeszcze jednak chociaż przecież dla przez między właśnie także nawet twoje nasze wasze swoje mój twój moje ciebie niego mnie sobie dzisiaj dzisiaj wczoraj jutro noc serce świat miasto domu ulice gdziekolwiek wracać słyszę widzę chcę muszę kocham pamiętam światło ciemność cisza",
    )
    private val lexicon = buildMap {
        for ((i, row) in words.withIndex()) {
            for (word in row.split(' ')) {
                val previous = get(word)
                put(word, if (previous != null && previous != i) -1 else i)
            }
        }
    }
    /** Апостроф внутри слова: «пам'ятаю», «пам’ятаю» и «памʼятаю» — одно слово в форме с ’ (как в словаре). */
    private val apostrophes = setOf('\''.code, 0x2019, 0x02BC)
    private const val APOSTROPHE = '\u2019'

    sealed interface Language {
        data object Unknown : Language
        data object Instrumental : Language
        data class Primary(val code: Int) : Language
        data class Mixed(val counts: List<Int>, val recognized: Int) : Language
    }

    /**
     * Слова строки — одинаково на ПК, iPhone и Android (`wave_style.rs`, `WaveStyle.swift`, общий набор —
     * docs/fixtures/wave-style.tsv): нижний регистр, буквы по свойству Unicode Alphabetic, апострофы внутри слова
     * остаются (приводятся к ’), по краям слова — отбрасываются; всё остальное разделяет слова.
     */
    internal fun tokens(text: String): List<String> {
        val out = ArrayList<String>()
        val word = StringBuilder()
        fun flush() {
            val trimmed = word.trim(APOSTROPHE)
            if (trimmed.isNotEmpty()) out.add(trimmed.toString())
            word.setLength(0)
        }
        val lower = text.lowercase()
        var i = 0
        while (i < lower.length) {
            val cp = lower.codePointAt(i)
            when {
                cp in apostrophes -> word.append(APOSTROPHE)
                Character.isAlphabetic(cp) -> word.appendCodePoint(cp)
                else -> flush()
            }
            i += Character.charCount(cp)
        }
        flush()
        return out
    }

    fun classify(lyrics: List<String>): Language {
        val counts = IntArray(codes.size)
        var total = 0
        for (line in lyrics.take(300)) {
            val item = line.trim()
            if (item.startsWith("[") || item.startsWith("http:") || item.startsWith("https:")) continue
            val terms = tokens(item).take(80)
            total += terms.size
            val hits = IntArray(codes.size)
            val unique = HashSet<String>()
            for (term in terms) {
                val code = lexicon[term] ?: continue
                if (code < 0) continue
                hits[code]++
                unique.add(term)
            }
            val votes = hits.sum()
            val top = hits.indices.maxByOrNull { hits[it] } ?: 0
            if (unique.size >= 2 && hits[top] * 4 >= terms.size && hits[top] * 10 >= votes * 8) {
                counts[top] += terms.size - votes + hits[top]
                for (i in hits.indices) if (i != top) counts[i] += hits[i]
            } else {
                for (i in hits.indices) counts[i] += hits[i]
            }
        }
        val recognized = counts.sum()
        if (total < 20 || recognized * 5 < total * 3) return Language.Unknown
        val top = counts.indices.maxByOrNull { counts[it] } ?: 0
        return if (counts[top] * 5 >= recognized * 3) Language.Primary(top)
        else Language.Mixed(counts.toList(), recognized)
    }

    class Memo {
        private val entries = HashMap<String, Pair<ByteArray, Language>>()
        fun assess(ref: String, lyrics: List<String>): Language {
            val digest = MessageDigest.getInstance("SHA-256")
            for (line in lyrics) {
                digest.update(line.toByteArray(Charsets.UTF_8))
                digest.update(0)
            }
            val version = digest.digest()
            entries[ref]?.let { if (it.first.contentEquals(version)) return it.second }
            val result = classify(lyrics)
            if (entries.size >= 512) entries.clear()
            entries[ref] = version to result
            return result
        }
    }

    data class Policy(val trackLanguage: String, val trackGenre: String) {
        private val language: Int? = when (trackLanguage) { "en" -> 0; "ru" -> 1; else -> null }
        private val rap = trackGenre == "rap"
        val needsLyrics: Boolean get() = language != null
        val active: Boolean get() = needsLyrics || rap

        /** Меньшее число — более надёжное совпадение. null — трек не проходит выбранный фильтр. */
        fun rank(ref: String, tags: String, original: Language): Int? {
            val words = tokens(tags)
            fun has(vararg terms: String): Boolean =
                (0..words.size - terms.size).any { start -> terms.indices.all { words[start + it] == terms[it] } }
            var genre = 0
            if (rap) {
                val match = has("rap") || has("рэп") || has("рэпа") || has("hiphop") || has("hip", "hop") ||
                    has("хип", "хоп") || has("хипхоп") || has("boom", "bap") || has("uk", "drill") || has("trap", "rap")
                val conflict = has("rock") || has("рок") || has("classical") || has("классика") ||
                    has("jazz") || has("джаз") || has("techno") || has("tech", "house") || has("country")
                if (!match || conflict) return null
                if (ref.startsWith("ym:")) genre = 2
            }
            val wanted = language ?: return genre
            val voiced = codes.indices.filter { i ->
                has("vocals", codes[i]) || has("vocal", "language", codes[i]) || has("lyrics", "language", codes[i])
            }
            val evidence = when {
                original != Language.Unknown -> original
                voiced.size == 1 -> Language.Primary(voiced[0])
                has("instrumental") || has("no", "vocals") -> Language.Instrumental
                else -> Language.Unknown
            }
            return when (evidence) {
                is Language.Primary -> if (evidence.code == wanted) genre else null
                Language.Instrumental -> null
                is Language.Mixed -> if (evidence.counts[wanted] * 10 >= evidence.recognized * 3) 3 + genre else null
                Language.Unknown -> {
                    val hints = codes.indices.filter { i ->
                        has("language", codes[i]) || has("lang", codes[i]) ||
                            (i == 0 && has("english", "rap")) ||
                            (i == 1 && (has("russian", "rap") || has("русский", "рэп")))
                    }
                    if (voiced.size <= 1 && hints == listOf(wanted)) 6 + genre else null
                }
            }
        }
    }
}

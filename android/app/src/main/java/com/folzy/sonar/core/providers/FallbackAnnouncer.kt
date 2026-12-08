package com.folzy.sonar.core.providers

// Когда говорить «Играет из …»: хук плеера `resolve` вызывается и для текущего трека, и для подгрузки следующего, а тост
// нужен, когда трек с резервом действительно заиграл (на iPhone — `announce` в `PlaybackEngine`, когда подгруженный
// становится текущим). Поэтому `via` каждого разрешённого трека запоминается, а текст отдаётся, когда ref совпал с
// текущим: сразу после разрешения (трек уже текущий) или при смене текущего (был подгружен заранее).
// Одна всплывашка на трек и сброс памяти — правила `FallbackNotice` (`Fallback.kt`).
class FallbackAnnouncer(private val translate: Translate) {
    private val lock = Any()
    private val vias = LinkedHashMap<String, FallbackVia?>()
    private var current: String? = null
    private var shown: String? = null

    /** Поток трека `ref` разрешён (`via` — null, если свой). Текст тоста — если трек уже текущий и надо говорить. */
    fun resolved(ref: String, via: FallbackVia?): String? = synchronized(lock) {
        if (vias.size >= MAX_REMEMBERED) vias.clear()
        vias[ref] = via
        if (ref == current) notice(ref) else null
    }

    /** Текущим стал `ref` (null — ничего не играет). Текст тоста — если его поток уже разрешён с резервом. */
    fun currentChanged(ref: String?): String? = synchronized(lock) {
        if (ref == current) return null
        current = ref
        if (ref == null || ref !in vias) null else notice(ref)
    }

    private fun notice(ref: String): String? {
        val next = FallbackNotice.next(vias[ref], ref, shown, translate)
        shown = next.shown
        return next.text
    }

    private companion object {
        const val MAX_REMEMBERED = 64
    }
}

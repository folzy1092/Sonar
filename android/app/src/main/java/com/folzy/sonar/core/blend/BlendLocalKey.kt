package com.folzy.sonar.core.blend

/** Хрома уже есть у анализатора фраз. Как в windows/src/player/blend/local-key.ts, храним только два числа на такт. */
internal object BlendLocalKey {
    class Profile(val keys: List<Int>, val confidence: List<Int>)

    fun tonalWindows(chroma: List<FloatArray>): Profile {
        val keys = ArrayList<Int>(chroma.size)
        val confidence = ArrayList<Int>(chroma.size)
        val sum = DoubleArray(12)
        for (i in chroma.indices) {
            sum.fill(0.0)
            // Молчание не должно наследовать тональность соседнего такта.
            if (chroma[i].any { it > 0f }) {
                for (j in maxOf(0, i - 2) until minOf(chroma.size, i + 2)) {
                    for (k in sum.indices) sum[k] += chroma[j][k].toDouble()
                }
            }
            val result = BlendKey.keyOfChroma(sum)
            keys.add(result.key ?: -1)
            confidence.add(BlendMath.jsRoundInt(result.keyConf * 100))
        }
        return Profile(keys, confidence)
    }

    /** Не менее двух третей тактов с уверенной оценкой и ни одного противоречия. */
    fun overlapKey(bars: BlendBars, first: Int, count: Int): Int? {
        val keys = bars.localKey ?: return null
        val confidence = bars.localKeyConf ?: return null
        var known = 0
        var result: Int? = null
        for (i in first until minOf(first + count, keys.size, confidence.size)) {
            val key = keys[i]
            if (key < 0 || confidence[i] < 100 * BlendKey.KEY_CONF_MIN) continue
            if (result != null && key != result) return null
            result = key
            known++
        }
        return result?.takeIf { known >= 2 && known * 3 >= count * 2 }
    }
}

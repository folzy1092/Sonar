package com.folzy.sonar.core.blend

/** Индекс в исходном сете различает даже два одинаковых трека. В хаб отправляются только настоящие ref. */
internal object SetSlots {
    fun fits(before: List<Int>, after: List<Int>, pins: Set<Int>): Boolean =
        pins.all { slot -> before.indexOf(slot).let { it >= 0 && after.getOrNull(it) == slot } }

    fun canRebuild(rows: List<SetRow>, pins: Set<Int>): Boolean {
        var available = 0
        for (row in rows) {
            if (row.slot in pins) available = 0 else if (row.analyzed && ++available >= 2) return true
        }
        return false
    }

    /** Закреплённые вхождения разделяют независимые промежутки. При явной пересборке
     * меняем приоритет равных кандидатов, сохраняя порядок хвоста без анализа. */
    fun order(
        input: List<SetInput>, slots: List<Int>, pins: Set<Int>, curve: SetCurve, rebuild: Boolean,
        targets: ((Int) -> Double)? = null, offset: Int = 0,
    ): List<Int> {
        val next = ArrayList<Int>(slots.size)
        val group = ArrayList<SetInput>()
        fun commitGap(preserveLast: Boolean = false) {
            if (group.isEmpty()) return
            if (rebuild && group.size > 1) {
                val first = group.indexOfFirst { it.bpm != null && it.loudness != null }
                if (first >= 0) group.add(group.removeAt(first))
            }
            SetBuilder.build(group, curve, targets = targets, offset = offset + next.size, preserveLast = preserveLast)
                .rows.mapTo(next) { it.ref.toInt() }
            group.clear()
        }
        for (slot in slots.distinct()) {
            val item = input.getOrNull(slot) ?: continue
            if (slot in pins) {
                commitGap(preserveLast = true)
                next.add(slot)
            } else group.add(item.copy(ref = slot.toString(), sourceRef = item.ref))
        }
        commitGap()
        return next
    }

    /** Скачки считаются и на обоих переходах к закреплённым трекам. */
    fun rank(input: List<SetInput>, slots: List<Int>): SetResult {
        val rows = ArrayList<SetRow>(slots.size)
        for (slot in slots.distinct()) {
            val item = input.getOrNull(slot) ?: continue
            val bpm = item.bpm.takeIf { item.loudness != null }
            val prev = rows.lastOrNull()
            val jump = bpm != null && prev?.bpm != null && SetBuilder.isJump(prev.bpm, prev.key, bpm, item.key)
            rows.add(SetRow(item.ref, bpm, item.key.takeIf { bpm != null }, bpm != null, jump, slot))
        }
        return SetResult(rows, rows.count { it.jump }, rows.count { it.analyzed })
    }
}

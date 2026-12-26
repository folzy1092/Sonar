package com.folzy.sonar.playback

import java.util.Random
import kotlin.test.assertEquals
import org.junit.Test

/**
 * Эталон — один плоский список записей в порядке игры. У каждой есть номер появления.
 * Рабочий код хранит два массива и два набора индексов. Сравниваем после каждой команды,
 * в том числе когда все треки называются одинаково.
 */
class QueueSequencesTest {
    private enum class Origin { List, Manual, Mix }
    private data class Row(val id: Int, val ref: String, val origin: Origin)
    private enum class Op { Next, End, Batch, TopUp, Remove, Move, Jump, Trim, Artist, Repeat, Auto, Skip, Back, Shuffle, Plain }

    @Test
    fun manualDuplicateSurvivesWaveRefreshAndArtistChange() {
        val q = QueueModel(listOf("a"), listOf(0), 0).appended(listOf("x")).enqueue("x", next = false)
        assertEquals(listOf(1), q.origins.waveTail(q.order, q.pos, keep = 1))
        for (kept in listOf(q.truncated(1), q.droppingUpcoming { it == "x" })) {
            assertEquals(listOf("a", "x"), kept.ordered)
            assertEquals(QueueOrigins(manual = setOf(1)), kept.origins)
            assertEquals(listOf("a"), kept.removeUpcoming(0).ordered)
        }
        val first = q.moveUpcoming(1, toEnd = false)
        assertEquals(listOf(0, 2, 1), first.order)
        assertEquals(setOf(1), first.origins.inOrder(first.order).manual)
        assertEquals(QueueOrigins(automatic = setOf(1)), first.removeUpcoming(0).origins)
    }

    @Test
    fun tenThousandDeterministicSequences() {
        val ops = Op.entries
        repeat(10_000) { seed ->
            val rng = Random(seed.toLong())
            var id = 0
            fun row(ref: String, origin: Origin) = Row(id++, ref, origin)
            val rows = MutableList(1 + rng.nextInt(5)) { row("x", Origin.List) }
            var pos = rng.nextInt(rows.size)
            var q = QueueModel(rows.map { it.ref }, rows.indices.toList(), pos)
            var mode = RepeatMode.Off
            repeat(32) { step ->
                val op = ops[rng.nextInt(ops.size)]
                val ref = if (rng.nextBoolean()) "x" else "y"
                val offset = rng.nextInt(rows.size - pos + 1) - 1
                val at = pos + 1 + offset
                when (op) {
                    Op.Next, Op.End -> {
                        val next = op == Op.Next
                        q = q.enqueue(ref, next)
                        rows.add(if (next) pos + 1 else rows.size, row(ref, Origin.Manual))
                    }
                    Op.Batch, Op.TopUp -> {
                        val list = listOf(ref, "x")
                        val manual = op == Op.Batch
                        q = if (manual) q.append(list) else q.appended(list)
                        list.forEach { rows.add(row(it, if (manual) Origin.Manual else Origin.Mix)) }
                    }
                    Op.Remove -> {
                        q = q.removeUpcoming(offset)
                        if (at > pos && at < rows.size) rows.removeAt(at)
                    }
                    Op.Move -> {
                        val end = rng.nextBoolean()
                        q = q.moveUpcoming(offset, end)
                        if (at > pos && at < rows.size) {
                            val moved = rows.removeAt(at)
                            rows.add(if (end) rows.size else pos + 1, moved)
                        }
                    }
                    Op.Jump -> {
                        val target = rng.nextInt(rows.size + 2) - 1
                        q = q.jumpTo(target)
                        if (target in rows.indices) pos = target
                    }
                    Op.Trim -> {
                        q = q.truncated(at)
                        rows.subList(maxOf(pos + 1, at), rows.size).removeAll { it.origin != Origin.Manual }
                    }
                    Op.Artist -> {
                        q = q.droppingUpcoming { it == ref }
                        rows.subList(pos + 1, rows.size).removeAll { it.origin != Origin.Manual && it.ref == ref }
                    }
                    Op.Repeat -> mode = mode.next
                    Op.Back -> {
                        q = q.jumpTo(QueueMath.prevPos(q.pos, q.order.size, mode))
                        if (pos > 0) pos--
                    }
                    Op.Auto, Op.Skip -> {
                        val next = QueueMath.nextPos(q.pos, q.order.size, mode, manual = op == Op.Skip)
                        if (next != null) q = q.jumpTo(next)
                        if (mode != RepeatMode.One || op == Op.Skip) {
                            if (pos + 1 < rows.size) pos++ else if (mode != RepeatMode.Off) pos = 0
                        }
                    }
                    Op.Shuffle, Op.Plain -> {
                        val current = rows[pos]
                        val (order, newPos) = PlaybackPlan.reorder(q.order, q.pos, op == Op.Shuffle, rng::nextDouble)
                        q = q.copy(order = order, pos = newPos)
                        rows.sortBy { it.id }
                        if (op == Op.Shuffle) {
                            // Случайная перестановка допустима любая, но текущая запись обязана стать первой.
                            val source = rows.toList()
                            order.forEachIndexed { i, index -> rows[i] = source[index] }
                            pos = 0
                        } else pos = rows.indexOf(current)
                        check(rows[pos] == current) { "seed=$seed step=$step op=$op" }
                    }
                }
                val stored = rows.sortedBy { it.id }
                val layout = q.origins.inOrder(q.order)
                check(q.pos == pos && q.current == rows[pos].ref && q.items == stored.map { it.ref } &&
                    q.order == rows.map { stored.indexOf(it) } &&
                    layout.manual == rows.indices.filter { rows[it].origin == Origin.Manual }.toSet() &&
                    layout.automatic == rows.indices.filter { rows[it].origin == Origin.Mix }.toSet()
                ) { "seed=$seed step=$step op=$op expected=$rows pos=$pos actual=$q" }
            }
        }
    }
}

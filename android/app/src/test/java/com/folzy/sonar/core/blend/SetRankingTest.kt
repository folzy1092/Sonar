package com.folzy.sonar.core.blend

import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

/** 25 списков × четыре кривые. Генератор совпадает с set-repeats.test.ts, время измеряется отдельно на каждой платформе. */
class SetRankingTest {
    private data class Measurement(
        var adjacent: Int = 0, var jumps: Int = 0, var worst: Double = 0.0, var sum: Double = 0.0, var ms: Double = 0.0,
    ) {
        fun add(value: Measurement) {
            adjacent += value.adjacent
            jumps += value.jumps
            worst += value.worst
            sum += value.sum
            ms += value.ms
        }
    }

    @Test fun compareOneHundredSetsWithGreedyTwoStepAndPreviousRanking() {
        val report = mutableMapOf<String, Measurement>()
        for (seed in 1..25) {
            var random = seed.toUInt()
            fun next(n: UInt): Int {
                random = random * 1664525u + 1013904223u
                return (random % n).toInt()
            }
            val tracks = List(20) { SetInput("sc:$it", 80.0 + next(66u), next(24u), -18.0 + next(13u)) }
            val songs = tracks + listOf(tracks[0], tracks[6], tracks[9], tracks[15])
            val input = songs.mapIndexed { index, song -> song.copy(ref = index.toString(), sourceRef = song.ref) }
            val old = input.map { it.copy(sourceRef = null) }
            val levels = songs.map { BlendParty.trackEnergy(it.loudness!!, it.bpm!!) }
            val low = levels.min()
            val high = levels.max()
            val mean = levels.average()
            for (curve in SetCurve.entries) {
                fun measure(name: String, method: SetBuilder.Ranking, items: List<SetInput> = input): Measurement {
                    val start = System.nanoTime()
                    val result = SetBuilder.build(items, curve, method)
                    val ms = (System.nanoTime() - start) / 1_000_000.0
                    val ids = result.rows.map { it.ref.toInt() }
                    assertEquals(songs.indices.toList(), ids.sorted())
                    val value = Measurement(jumps = result.jumps, ms = ms)
                    for (i in 1 until ids.size) {
                        val a = songs[ids[i - 1]]
                        val b = songs[ids[i]]
                        if (a.ref == b.ref) value.adjacent++
                        val target = SetBuilder.curveTarget(curve, i, ids.size, low, high, mean)
                        val cost = SetBuilder.camelotDistance(a.key, b.key)!! +
                            0.25 * SetBuilder.bpmDiffPct(a.bpm!!, b.bpm!!) + 10 * abs(levels[ids[i]] - target)
                        value.worst = maxOf(value.worst, cost)
                        value.sum += cost
                    }
                    report.getOrPut(name) { Measurement() }.add(value)
                    return value
                }
                val greedy = measure("greedy", SetBuilder.Ranking.GREEDY)
                val two = measure("two", SetBuilder.Ranking.TWO_STEP)
                val before = measure("before", SetBuilder.Ranking.CHAIN, old)
                val after = measure("chain", SetBuilder.Ranking.CHAIN)
                assertTrue(after.adjacent <= before.adjacent)
                assertTrue(after.jumps <= before.jumps)
                assertTrue(after.worst <= before.worst + 1e-9)
                assertTrue(after.sum <= maxOf(before.sum, minOf(greedy.sum, two.sum)) + 1e-9)
            }
        }
        println("G04 $report")
        assertTrue(report.getValue("chain").adjacent < report.getValue("before").adjacent)
        assertTrue(report.getValue("chain").adjacent < report.getValue("greedy").adjacent)
    }
}

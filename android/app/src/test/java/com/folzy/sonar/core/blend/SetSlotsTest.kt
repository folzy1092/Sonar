package com.folzy.sonar.core.blend

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.Test

/** Те же примеры закреплений, что в windows/src/player/blend/set-builder-slots.test.ts. */
class SetSlotsTest {
    private val input = List(13) { SetInput("sc:$it", 120.0, 0, -9.0) }
    private val slots = input.indices.toList()

    @Test fun keepsFourAnchorsAndMembershipOfTheThreeGaps() {
        val pins = setOf(0, 4, 8, 12)
        val next = SetSlots.order(input, slots, pins, SetCurve.WAVE, true)
        assertTrue(SetSlots.fits(slots, next, pins))
        for (i in listOf(1, 5, 9)) {
            val group = next.subList(i, i + 3)
            assertNotEquals(slots.subList(i, i + 3), group)
            assertEquals(slots.subList(i, i + 3), group.sorted())
        }
        assertEquals(input.indices.toList(), slots)
    }

    @Test fun cannotSilentlyMoveOrOmitAPinWhenChangingLength() {
        val pins = setOf(2, 8)
        assertTrue(SetSlots.fits(slots, slots.take(9), pins))
        assertFalse(SetSlots.fits(slots, slots.take(8), pins))
        assertFalse(SetSlots.fits(slots, slots.drop(1), pins))
        assertFalse(SetSlots.fits(slots, slots.reversed(), pins))
        assertFalse(SetSlots.fits(slots, slots, setOf(29)))
    }

    @Test fun unpinnedMatchesTheChainAndUnanalysedTailKeepsItsOrder() {
        val mixed = input.mapIndexed { i, row ->
            if (i > 9) row.copy(bpm = null) else row.copy(bpm = 100.0 + i, key = (i * 7) % 24)
        }
        val order = SetSlots.order(mixed, slots, emptySet(), SetCurve.FALL, false)
        assertEquals(SetBuilder.build(mixed, SetCurve.FALL).rows.map { it.ref }, order.map { mixed[it].ref })
        assertEquals(listOf(9, 10, 11, 12), SetSlots.order(mixed, slots, setOf(9), SetCurve.WAVE, true).takeLast(4))
        assertEquals(slots, SetSlots.order(mixed, slots, slots.toSet(), SetCurve.RISE, true))
    }

    @Test fun countsBothBoundariesOfAPinnedRow() {
        val rows = input.mapIndexed { i, row -> if (i == 5) row.copy(bpm = 159.0) else row }
        val result = SetSlots.rank(rows, slots)
        assertEquals(2, result.jumps)
        assertEquals(listOf("sc:5", "sc:6"), result.rows.filter { it.jump }.map { it.ref })
    }

    @Test fun requiresTwoAnalyzedRowsInTheSameGapForRebuild() {
        val rows = SetSlots.rank(input + SetInput("tail", null, null, null), (0..13).toList()).rows
        val odd = (1..11 step 2).toSet()
        assertFalse(SetSlots.canRebuild(rows, odd))
        assertTrue(SetSlots.canRebuild(rows, odd - 11))
    }

    @Test fun ranksIndividualOccurrencesEvenWhenTheyShareARef() {
        val repeated = input.map { it.copy(ref = "sc:1") }
        val rank = SetSlots.rank(repeated, listOf(2, 1, 0, 1, 99))
        assertEquals(listOf(2, 1, 0), rank.rows.map { it.slot })
        assertEquals(3, rank.analyzed)
        assertEquals(listOf("sc:1", "sc:1", "sc:1"), rank.rows.map { it.ref })
    }
}

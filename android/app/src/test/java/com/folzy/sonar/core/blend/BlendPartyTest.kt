package com.folzy.sonar.core.blend

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Порядок «Свести для вечеринки» (docs/BLEND.md §9) — порт `ios/SonarTests/BlendPartyTests.swift`
// ↔ `party-core.test.ts`; менять во всех местах.

class BlendPartyTest {
    private val f = BlendFixtures
    private val flat: (BlendAnalysis) -> Double = { 0.5 }

    @Test
    fun partyContextRoundTrip() {
        val ctx = BlendParty.partyContext("playlist:42")
        assertTrue(BlendParty.isPartyContext(ctx))
        assertEquals("playlist:42", BlendParty.partyBase(ctx))
        assertFalse(BlendParty.isPartyContext("playlist:42"))
        assertFalse(BlendParty.isPartyContext(null))
    }

    @Test
    fun louderAndFasterIsHigherWithinUnit() {
        assertTrue(BlendParty.trackEnergy(f.an("a", -8.0, 128.0)) > BlendParty.trackEnergy(f.an("b", -14.0, 128.0)))
        assertTrue(BlendParty.trackEnergy(f.an("a", -10.0, 140.0)) > BlendParty.trackEnergy(f.an("b", -10.0, 100.0)))
        for (l in listOf(-70.0, -30.0, 0.0, 5.0)) {
            val e = BlendParty.trackEnergy(f.an("x", l, 90.0))
            assertTrue(e >= 0)
            assertTrue(e <= 1)
        }
    }

    @Test
    fun halfTempoCountsAsDouble() {
        assertEquals(
            BlendParty.trackEnergy(f.an("a", -10.0, 64.0)),
            BlendParty.trackEnergy(f.an("b", -10.0, 128.0)),
            0.5e-5,
        )
    }

    @Test
    fun warmupTargetsAboveCurrent() {
        val r = BlendParty.arcTarget(ArcState(5 * 60_000.0, 0, 0, 0.5), 0.5)
        assertFalse(r.dip)
        assertTrue(r.target > 0.5)
    }

    @Test
    fun holdPeakThenDipOnFifthThenSixth() {
        fun hold(sinceDip: Int, dips: Int) = ArcState(BlendParty.WARMUP_MS + 1, sinceDip, dips, 0.8)
        assertEquals(0.8, BlendParty.arcTarget(hold(0, 0), 0.7).target, 0.005)
        assertFalse(BlendParty.arcTarget(hold(3, 0), 0.8).dip)
        val down = BlendParty.arcTarget(hold(4, 0), 0.8)
        assertTrue(down.dip)
        assertTrue(down.target < 0.8)
        assertFalse(BlendParty.arcTarget(hold(4, 1), 0.8).dip)
        assertTrue(BlendParty.arcTarget(hold(5, 1), 0.8).dip)
    }

    @Test
    fun firstFromFirstTenPoolOfEightOthers() {
        for (seed in 1 until 30) {
            val o = PartyOrder(f.refs(50), f.seeded(seed.toLong()))
            assertTrue(f.refs(BlendParty.START_FROM).contains(o.first))
            assertEquals(BlendParty.POOL, o.pool.size)
            assertFalse(o.pool.contains(o.first))
        }
    }

    @Test
    fun shortPlaylistPoolIsTheRest() {
        val o = PartyOrder(f.refs(3), f.seeded())
        assertEquals(2, o.pool.size)
    }

    @Test
    fun emptyPlaylistIsDone() {
        val o = PartyOrder(emptyList(), f.seeded())
        assertEquals("", o.first)
        assertTrue(o.done)
        assertNull(o.suggest(0.0, { PartyLook(null, true) }, flat))
    }

    @Test
    fun wholePlaylistExactlyOnce() {
        val all = f.refs(40)
        val o = PartyOrder(all, f.seeded(7))
        val look = { r: String -> PartyLook(f.an(r, -12.0 + ((r.drop(1).toIntOrNull() ?: 0) % 7).toDouble()), false) }
        val played = arrayListOf(o.first)
        o.commit(o.first, 0.5, 0.0)
        while (true) {
            o.refill { false }
            val next = o.suggest(0.0, look, flat) ?: break
            played.add(next)
            o.commit(next, 0.5, 0.0)
        }
        assertEquals(all.size, played.size)
        assertEquals(all.size, played.toSet().size)
        assertTrue(o.done)
    }

    @Test
    fun poolRefillsToEightAliveIgnoringFailed() {
        val o = PartyOrder(f.refs(30), f.seeded(3))
        val bad = o.pool.take(3).toSet()
        val added = o.refill { bad.contains(it) }
        assertEquals(3, added.size)
        assertEquals(BlendParty.POOL, o.pool.count { !bad.contains(it) })
    }

    @Test
    fun pendingAndFailedGoLast() {
        val o = PartyOrder(f.refs(12), f.seeded(5))
        val failed = o.pool[0]
        val pending = o.pool[1]
        val ready = o.pool[2]
        val look = { r: String ->
            if (r == ready) PartyLook(f.an(r, -10.0), false) else PartyLook(null, r == failed)
        }
        // есть готовый — берём его, хоть он и третий
        assertEquals(ready, o.suggest(0.0, look, flat))
        // готовых нет — первый ещё считающийся, сбойный пропускаем
        val noReady = { r: String -> if (r == ready) PartyLook(null, true) else look(r) }
        assertEquals(pending, o.suggest(0.0, noReady, flat))
        // одни сбойные — всё равно играем, по порядку пула
        assertEquals(o.pool[0], o.suggest(0.0, { PartyLook(null, true) }, flat))
    }

    @Test
    fun betterPlanWinsAtEqualEnergy() {
        val o = PartyOrder(f.refs(12), f.seeded(2))
        val a = o.pool[0]
        val b = o.pool[1]
        val look = { r: String -> PartyLook(if (r == a || r == b) f.an(r, -10.0) else null, false) }
        val score = { n: BlendAnalysis -> if (n.ref == b) 0.9 else 0.2 }
        assertEquals(b, o.suggest(0.0, look, score))
    }

    @Test
    fun energyFollowsArc() {
        // 80 треков, энергия вразнобой от тихих до громких; любой переход одинаково хорош
        val all = f.refs(80)
        val loud = all.withIndex().associate { (i, r) -> r to (-20 + ((i * 37) % 80).toDouble() / 5) }
        val look = { r: String -> PartyLook(f.an(r, loud[r] ?: 0.0), false) }
        val energyOf = { r: String -> BlendParty.trackEnergy(f.an(r, loud[r] ?: 0.0)) }
        val o = PartyOrder(all, f.seeded(11))
        val trackMs = 4.0 * 60_000
        val energies = arrayListOf(energyOf(o.first))
        o.commit(o.first, energies[0], 0.0)
        for (i in 1..24) {
            o.refill { false }
            val next = assertNotNull(o.suggest(i * trackMs, look, flat))
            energies.add(energyOf(next))
            o.commit(next, energyOf(next), i * trackMs)
        }
        // разгон — первые 20 минут (треки 1…5): в среднем растёт и не проваливается
        val warm = energies.take(6)
        assertTrue(warm[5] > warm[0])
        for (i in 1 until warm.size) assertTrue(warm[i] > warm[i - 1] - 0.05)
        // дальше — держим, но с провалами: между спадами 5–6 треков
        val hold = energies.drop(6)
        val dropsAt = hold.indices.filter { it > 0 && hold[it] < hold[it - 1] - 0.08 }
        assertTrue(dropsAt.size >= 2)
        for (i in 1 until dropsAt.size) assertTrue(dropsAt[i] - dropsAt[i - 1] >= 4)
    }
}

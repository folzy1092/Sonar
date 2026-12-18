package com.folzy.sonar.playback.wave

import java.io.File
import org.junit.Test
import kotlin.test.assertEquals

class WavePickRevisionTest {
    @Test
    fun rejectsAbandonedLookupsEvenAfterReverting() {
        for (row in File("../../docs/fixtures/wave-options-revision.tsv").readLines().filterNot { it.isBlank() || it.startsWith("#") }) {
            val (from, to, expected) = row.split(' ')
            val revision = WavePickRevision()
            val stamps = row.split(' ').drop(3).map(revision::observe)
            assertEquals(expected.toBooleanStrict(), stamps[from.toInt()] == stamps[to.toInt()], row)
        }
    }
}

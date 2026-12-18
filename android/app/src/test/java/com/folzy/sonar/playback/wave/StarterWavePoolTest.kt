package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.*

class StarterWavePoolTest {
    private fun tr(ref:String, a:String, ok:Boolean = true) = Track(ref, ref, a, listOf(ArtistRef(a,a)), available=ok)
    @Test fun weightAndPairFairnessRespectBansAndUnavailable() = runBlocking {
        assertEquals(listOf(4,2,1,0,0), listOf(0,10,19,20,30).map(StarterWavePool::slots))
        val topCalls = mutableListOf<String>()
        val src = object : WaveSource {
            override suspend fun similar(ref:String,limit:Int) = listOf(tr("skip","bad"),tr("not","other",false),tr("similar"+ref,"other"))
            override suspend fun artistTop(ref:String,limit:Int):List<Track> { topCalls += ref; return listOf(tr("top"+ref,ref)) }
            override suspend fun freshReleases(artists:List<String>):List<DatedTrack> = emptyList()
        }
        val result = StarterWavePool.candidates(src, listOf("sca:21","yma:22"), listOf(tr("liked","sca:21")), 0, setOf("skip"), setOf("bad"))
        assertEquals(listOf("liked","topyma:22","similarliked","similartopyma:22"),result.map {it.ref})
        assertEquals(listOf("yma:22"),topCalls)
        assertTrue(StarterWavePool.candidates(src,listOf("sca:21"),emptyList(),20,emptySet(),emptySet()).isEmpty())
    }
}

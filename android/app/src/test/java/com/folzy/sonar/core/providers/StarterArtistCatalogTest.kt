package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import org.junit.Test
import kotlin.test.*

class StarterArtistCatalogTest {
    @Test fun rankStableRealRefsNotDisplayNamesOrDuplicateCredits() {
        val a = ArtistRef("sca:1","Same","https://example.invalid/avatar")
        val b = ArtistRef("sca:2","Same")
        val bad = ArtistRef("sca:0","Uploader")
        val wrongSource = ArtistRef("yma:3","Other service")
        fun t(id: String, vararg artists: ArtistRef) = Track(id,id,"",artists.toList())
        val result = starterRank("sc", listOf(t("first",a,a,b,bad,wrongSource), t("second",b)))
        assertEquals(listOf("sca:2","sca:1"),result.map { it.ref })
        assertEquals("first",result.first().example)
        assertEquals(a.avatarUrl,result.last().avatar)
    }
    @Test fun explicitCreditAndTitleDisagreementDoNotMakeUploaderAnArtist() {
        assertFalse(isAttributedUploader("Mirror","Real Artist","Song"))
        assertFalse(isAttributedUploader("Mirror",null,"Real Artist — Song"))
        assertFalse(isAttributedUploader("",null,"Song"))
        assertTrue(isAttributedUploader("The Artist"," the artist ","Song title"))
    }
}

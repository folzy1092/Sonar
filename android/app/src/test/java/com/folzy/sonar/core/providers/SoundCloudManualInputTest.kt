package com.folzy.sonar.core.providers

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SoundCloudManualInputTest {
    private val id = "synthetic-public-client-id"

    @Test fun tokenAloneGivesFieldSpecificFeedback() {
        assertEquals(SoundCloudManualInput.MISSING_ID, SoundCloudManualInput.error("  ", "synthetic"))
    }

    @Test fun paddedPasteIsValidButPaddingDoesNotCountTowardMinimum() {
        assertNull(SoundCloudManualInput.error("  $id\n", "\r\nsynthetic-value  "))
        assertEquals(SoundCloudManualInput.INVALID_ID, SoundCloudManualInput.error(" " + "x".repeat(19), ""))
        assertNull(SoundCloudManualInput.error("x".repeat(20), ""))
    }

    @Test fun rejectsEmbeddedWhitespaceControlsOrHeaderPrefixWithoutEchoingTheInput() {
        assertEquals(SoundCloudManualInput.INVALID_ID, SoundCloudManualInput.error("synthetic public-client-id", ""))
        listOf("two parts", "OAuth synthetic", "a\nb", "a\u0000b", "a\u007fb").forEach {
            assertEquals(SoundCloudManualInput.INVALID_TOKEN, SoundCloudManualInput.error(id, it))
        }
    }

    @Test fun optionalTokenCanBeEmptyAndOpaquePunctuationIsNotRewritten() {
        assertNull(SoundCloudManualInput.error(id, "  "))
        assertNull(SoundCloudManualInput.error(id, "synthetic.THIS+/=~"))
    }
}

package com.folzy.sonar.core.dm

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Тап по вложению — те же случаи, что iPhone `AttachmentActionTests` и ПК `attachment-action.test.ts`. */
class AttachmentActionTest {
    @Test
    fun trackPlaysByRef() {
        val action = AttachmentAction.of(DMAttachment.Track("sc:1", "Песня", "Исполнитель", null))
        assertEquals(AttachmentAction.PlayTrack("sc:1"), action)
        assertTrue(action.isClickable)
    }

    @Test
    fun trackWithoutRefHasNoClick() {
        val action = AttachmentAction.of(DMAttachment.Track("", "Песня", "Исполнитель", null))
        assertEquals(AttachmentAction.None, action)
        assertFalse(action.isClickable)
    }

    @Test
    fun playlistOpensSharedByCode() {
        assertEquals(AttachmentAction.OpenShared("Ab3dE9x"), AttachmentAction.of(DMAttachment.Playlist("Ab3dE9x", "Вечер", 12, null)))
    }

    @Test
    fun playlistWithoutCodeHasNoClick() {
        assertEquals(AttachmentAction.None, AttachmentAction.of(DMAttachment.Playlist("", "Вечер", 12, null)))
    }

    @Test
    fun roomInviteOpensRoomsScreen() {
        val action = AttachmentAction.of(DMAttachment.Room("r42", "ann", "Тусовка"))
        assertEquals(AttachmentAction.OpenRoom, action)
        assertTrue(action.isClickable)
    }

    @Test
    fun roomInviteOpensRoomsEvenWithoutTitle() {
        assertEquals(AttachmentAction.OpenRoom, AttachmentAction.of(DMAttachment.Room("r42", "ann", "")))
    }
}

package com.folzy.sonar.features.social

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

/** Что экран «Сообщения» пишет вместо списка. */
class MessagesEmptyNoteTest {
    @Test
    fun signedOutWinsOverEverything() {
        assertEquals(
            "Друзья живут на сервере: без входа их не увидеть.",
            emptyNote(available = false, loaded = false, failed = true, threads = 0),
        )
    }

    @Test
    fun failedLoadSaysNoConnectionInsteadOfLoading() {
        assertEquals("Не удалось загрузить данные. Попробуй еще раз.", emptyNote(available = true, loaded = false, failed = true, threads = 0))
        assertEquals("Загружаю…", emptyNote(available = true, loaded = false, failed = false, threads = 0))
    }

    @Test
    fun loadedListIgnoresStaleFailure() {
        assertEquals(
            "Открой профиль друга и нажми «Написать». Там же можно кинуть трек.",
            emptyNote(available = true, loaded = true, failed = true, threads = 0),
        )
        assertNull(emptyNote(available = true, loaded = true, failed = false, threads = 2))
    }
}

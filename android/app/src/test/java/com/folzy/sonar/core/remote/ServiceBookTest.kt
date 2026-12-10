package com.folzy.sonar.core.remote

import kotlin.test.assertEquals
import org.junit.Test

class ServiceBookTest {
    @Test
    fun clearForgetsEverythingFoundSoFar() {
        val book = ServiceBook()
        book.resolved("pc-1", testPC)
        assertEquals(listOf(testPC), book.snapshot())

        book.clear()

        assertEquals(emptyList(), book.snapshot(), "поиск остановлен — старый список не показываем при следующем открытии")
    }
}

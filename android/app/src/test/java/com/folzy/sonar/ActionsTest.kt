package com.folzy.sonar

import org.junit.Assert.*
import org.junit.Test

class ActionsTest {
    @Test fun truncatedAndOversizedFiles() {
        val file = java.io.File.createTempFile("actions", ".txt")
        try {
            val complete = "Android build 7 ACTIONS\n1 +1ms NEXT\n"
            file.writeText(complete + "2 +2ms PA")
            assertEquals(complete, Actions.readComplete(file))
            file.writeText("7 1000\n" + complete + "2 +2ms PA")
            assertEquals("", Actions.recoverExit(file) { _, _ -> null })
            assertEquals(complete + "NATIVE_CRASH\n", Actions.recoverExit(file) { pid, at ->
                if (pid == 7 && at == 1000L) ExitCause.NATIVE_CRASH else null
            })
            file.writeText(complete + "a".repeat(16384))
            assertEquals("", Actions.readComplete(file))
        } finally {
            file.delete()
        }
        assertEquals("", Actions.readComplete(file))
    }

    @Test fun boundedOrderedAndCleared() {
        val ring = ActionRing { 123L }
        repeat(55) { ring.add(Action.LOAD) }
        assertEquals(50, ring.text().trim().lines().size)
        assertTrue(ring.text().startsWith("6 +0ms LOAD"))
        ring.add(Action.READY, Action.HLS, 55)
        ring.add(Action.READY, Action.HLS, 55)
        assertTrue(ring.text().endsWith("56 +0ms READY HLS #55\n"))
        assertTrue(ring.text().toByteArray().size < 16384)
        ring.clear()
        assertEquals("", ring.text())
    }
}

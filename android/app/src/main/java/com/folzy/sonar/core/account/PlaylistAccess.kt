package com.folzy.sonar.core.account

// Q1–Q5. Полный порядок ID в одном собственном списке до фильтров. Не связан с оплатой.
class PlaylistAccess(orderedIds: List<String>, mode: Mode = Mode.OFF) {
    enum class Mode { OFF, FREE, DEEP }

    val space: Int? = when (mode) {
        Mode.OFF -> null
        Mode.FREE -> (500 - orderedIds.size).coerceAtLeast(0)
        Mode.DEEP -> (2000 - orderedIds.size).coerceAtLeast(0)
    }

    // Не ухудшаем доступ к прежним спискам Deep длиннее 2000.
    private val allowed = (if (mode == Mode.FREE) orderedIds.take(500) else orderedIds).toHashSet()
    val playable: Int get() = allowed.size
    fun allows(itemId: String): Boolean = itemId in allowed
}

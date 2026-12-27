package com.folzy.sonar.core.rooms

/** Два вхождения одной записи, чтобы подмена сравнения entry_id сравнением ref роняла тесты. */
internal fun blendRoom(stage: String = "preparing"): Room {
    val gains = (0..32).map { i ->
        val angle = i * kotlin.math.PI / 64
        listOf(kotlin.math.cos(angle), kotlin.math.sin(angle))
    }.toMutableList()
    gains[32] = listOf(0.0, 1.0)
    val plan = RoomBlend("b9", stage, "r2", "r3", 1, 30000, 24000, 1100, 30000, 6000,
        if (stage == "armed") 25000 else null, gains, listOf(1.0, 1.0), emptyList())
    return RoomCore.newRoom("r1", RoomMember("host"), emptyList(), 1000).copy(
        queue = listOf(RoomItem("sc:1", "host", "r2"), RoomItem("sc:1", "host", "r3")),
        members = listOf(RoomMember("host"), RoomMember("guest")),
        rev = 9, playing = true, speed = 1.0, blend = plan,
    )
}

package com.folzy.sonar.core.rooms

/** Только действия человека. Тик комнаты и потеря аудиофокуса идут прямо в движок. */
sealed interface RoomCommand {
    data object Toggle : RoomCommand
    data class SetPlaying(val playing: Boolean) : RoomCommand
    data class Seek(val positionMs: Long) : RoomCommand
    data object Previous : RoomCommand
    data object Next : RoomCommand
}

enum class RoomControl { Room, Player, MiniPlayer, Cover, Widget, MediaSession }
enum class CommandResult { Waiting, Confirmed, Rejected, LocalPause, Resync, Unchanged }

/** Последнее намерение, без имён, названий и ссылок. Живёт только в памяти текущего посещения комнаты. */
data class RoomCommandTrace(
    val source: RoomControl,
    val command: RoomCommand,
    val role: RoomRole?,
    val rev: Int,
    val playing: Boolean,
    val localPaused: Boolean,
    val result: CommandResult,
)

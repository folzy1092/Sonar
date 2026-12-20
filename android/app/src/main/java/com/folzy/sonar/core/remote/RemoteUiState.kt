package com.folzy.sonar.core.remote

// Что показывают экраны пульта: фаза входа и сводное состояние (порт `RemoteControl` из iOS, `@Published`-поля).
// Собирает и отдаёт `RemoteController.ui`.

sealed interface RemotePhase {
    data object Idle : RemotePhase

    data object Connecting : RemotePhase

    /** ПК ещё не знает телефон — нужен код с экрана ПК. */
    data object NeedsCode : RemotePhase

    data object Connected : RemotePhase

    data class Failed(val text: String) : RemotePhase
}

/** Что показывают экраны пульта. [receivedAtMs] — когда пришло [state]: позицию трека досчитываем своими часами (`positionSeconds`). */
data class RemoteUiState(
    /** ПК с включённым пультом в этой сети. */
    val pcs: List<RemotePC> = emptyList(),
    /** Выбранный ПК (`null` — играет этот телефон). */
    val target: RemotePC? = null,
    val phase: RemotePhase = RemotePhase.Idle,
    val state: RemoteState? = null,
    val receivedAtMs: Long = 0,
    /** Код не подошёл / устарел — показываем под полем кода. */
    val codeError: String? = null,
    /** Поиск ПК не работает (обычно нет доступа к локальной сети). */
    val browseFailed: Boolean = false,
    /** Замер синхронизации комнат: телефон играет сам, не пересылая на ПК; пинг чаще. */
    val measuring: Boolean = false,
    /** Последний замер «туда-обратно» до ПК по ping / pong, мс (для поправки на полпути). */
    val rttMs: Double? = null,
    /** Session that produced the current timeline; null until fresh state arrives after (re)connect. */
    val timelineConnectionEpoch: Int? = null,
) {
    /** Режим пульта: плеер и мини-плеер показывают ПК, а не этот телефон. */
    val isActive: Boolean get() = target != null && state != null && !measuring
    val isConnected: Boolean get() = phase == RemotePhase.Connected
    val pcName: String get() = state?.device?.name ?: target?.name ?: ""

    /** Позиция на ПК сейчас, секунды. */
    fun positionSeconds(nowMs: Long): Double = state?.position(maxOf(0L, nowMs - receivedAtMs) / 1000.0) ?: 0.0
}

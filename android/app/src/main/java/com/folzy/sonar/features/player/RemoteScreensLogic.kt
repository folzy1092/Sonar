package com.folzy.sonar.features.player

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.remote.PCTransferState
import com.folzy.sonar.core.remote.RemotePC
import com.folzy.sonar.core.remote.RemotePhase
import com.folzy.sonar.core.remote.RemoteProtocol
import com.folzy.sonar.core.remote.RemoteState
import com.folzy.sonar.core.remote.RemoteSyncPC
import com.folzy.sonar.core.remote.RemoteUiState
import com.folzy.sonar.core.sync.SyncStatus
import com.folzy.sonar.features.settings.DeviceText

// Что показывают экраны пульта — без Compose, чтобы гонять в JVM-тесте. Порт логики `DevicePickerSheet`, `LANSyncCard`,
// `PCFilesCard` и `RemotePlayerView` iPhone (`ios/Sonar/Features/Player/`). Тексты — те же русские ключи.
// **Менять в обоих местах: iOS, Android.** Отличия: «Этот телефон» вместо «Этот iPhone», а подсказки про доступ к сети и про QR
// свои (на Android нет ни «Настроек iPhone → Локальная сеть», ни камеры, которая открывает QR-ссылку).

/** Строка устройства в листе «Где играть». */
data class DeviceRow(val title: String, val subtitle: String?, val selected: Boolean, val busy: Boolean)

object DevicePickerLogic {
    /** Что с выбранным ПК. Текст ошибки уже переведён ядром. */
    fun statusText(phase: RemotePhase): String = when (phase) {
        RemotePhase.Idle -> ""
        RemotePhase.Connecting -> t("Подключаюсь…")
        RemotePhase.NeedsCode -> t("Нужен код с экрана ПК")
        RemotePhase.Connected -> t("Играет здесь")
        is RemotePhase.Failed -> phase.text
    }

    /** Найденные ПК; выбранный по QR, которого нет в поиске, — первым. */
    fun computers(target: RemotePC?, found: List<RemotePC>): List<RemotePC> {
        val extra = if (target != null && found.none { it.id == target.id }) listOf(target) else emptyList()
        return extra + found
    }

    /** «Этот телефон»: выбран, пока ПК не выбран. */
    fun phoneRow(ui: RemoteUiState): DeviceRow = DeviceRow(
        title = t("Этот телефон"),
        subtitle = if (ui.target == null) t("Играет здесь") else null,
        selected = ui.target == null,
        busy = false,
    )

    fun pcRow(pc: RemotePC, ui: RemoteUiState): DeviceRow {
        val chosen = ui.target?.id == pc.id
        return DeviceRow(
            title = pc.name,
            subtitle = if (chosen) statusText(ui.phase).ifEmpty { null } else null,
            selected = chosen && ui.isConnected,
            busy = chosen && ui.phase == RemotePhase.Connecting,
        )
    }

    /** Подсказка, пока ПК не найдены. [localNetworkDenied] — на Android 17+ отказали в доступе к локальной сети: без него поиск молчит. */
    fun hint(browseFailed: Boolean, localNetworkDenied: Boolean = false): String =
        if (localNetworkDenied) {
            t("Нет доступа к локальной сети — без него Sonar не найдёт ПК. Разреши его в настройках телефона: Приложения → Sonar → Разрешения.")
        } else if (browseFailed) {
            t("Не удаётся искать ПК в сети. Проверь, что телефон подключён к Wi-Fi, и разреши Sonar доступ к локальной сети в настройках телефона.")
        } else {
            t("Ищу Sonar на компьютерах в этой сети Wi-Fi. На ПК включи Настройки → Система → Пульт.")
        }

    fun codeHint(): String = t("На ПК: Настройки → Система → Пульт → «Привязать iPhone».")

    /** Поле кода — только когда выбранный ПК просит код. */
    fun showsCodeEntry(ui: RemoteUiState): Boolean = ui.phase == RemotePhase.NeedsCode && ui.target != null

    fun cleanCode(typed: String): String = RemoteProtocol.cleanCode(typed)

    fun canSubmit(code: String): Boolean = RemoteProtocol.isCode(code)

    /** Пока идёт вход, повторно код не отправляем: кнопка «Привязать» неактивна. */
    fun canSubmit(code: String, phase: RemotePhase): Boolean = canSubmit(code) && phase != RemotePhase.Connecting

    /** ПК, с которым идёт синк по Wi‑Fi (без входа в аккаунт; [lanPcId] — `lanPcId` из `RemoteGraph`), — карточка синка; иначе `null`. */
    fun syncCardPc(syncPC: RemoteSyncPC?, lanPcId: String?): RemoteSyncPC? =
        syncPC?.takeIf { lanPcId != null && it.id == lanPcId }

    /** Привязанный пультом ПК: с него можно забрать скачанное; в офлайне и без ключа карточки нет. */
    fun filesCardPc(syncPC: RemoteSyncPC?, hasKey: Boolean, offline: Boolean): RemoteSyncPC? =
        syncPC?.takeIf { !offline && hasKey }

    /** Код введён целиком — можно сразу отправлять (как на iPhone: без нажатия «Привязать»). */
    fun autoSubmit(typed: String): String? = cleanCode(typed).takeIf(::canSubmit)
}

object SyncCardLogic {
    fun title(pc: RemoteSyncPC): String = t("Синхронизация с {name}", mapOf("name" to pc.name))

    fun status(status: SyncStatus, nowMs: Long): String {
        if (status.syncing) return t("Синхронизирую…")
        status.lastError?.let { return it }
        val at = status.lastSyncAt ?: return t("Ещё не синхронизировались")
        return t("Синхронизировано {when}", mapOf("when" to DeviceText.ago(at, nowMs)))
    }

    fun isError(status: SyncStatus): Boolean = status.lastError != null && !status.syncing
}

object PCFilesCardLogic {
    fun title(pc: RemoteSyncPC): String = t("Скачанное с {name}", mapOf("name" to pc.name))

    fun status(state: PCTransferState): String {
        if (state.running) {
            if (state.total <= 0) return t("Смотрю, что скачано на ПК…")
            val current = minOf(state.done + 1, state.total)
            return t("Забираю {done} из {total}…", mapOf("done" to "$current", "total" to "${state.total}"))
        }
        state.lastError?.let { return it }
        val count = state.lastCount ?: return ""
        return if (count == 0) t("Всё скачанное с ПК уже здесь") else t("Забрано треков: {count}", mapOf("count" to "$count"))
    }

    fun isError(state: PCTransferState): Boolean = state.lastError != null && !state.running

    fun showsProgress(state: PCTransferState): Boolean = state.running && state.total > 0

    /** Весь заход: готовые файлы плюс доля текущего. */
    fun progress(state: PCTransferState): Float {
        if (state.total <= 0) return 0f
        return ((state.done + state.fileProgress) / state.total).toFloat().coerceIn(0f, 1f)
    }
}

object RemotePlayerLogic {
    /** Позиция на экране, мс: ПК прислал `state`, дальше идём своими часами. */
    fun positionMs(ui: RemoteUiState, nowMs: Long): Long = (ui.positionSeconds(nowMs) * MS_PER_SECOND).toLong()

    /** Доля трека 0..1; длина неизвестна — 0. */
    fun fraction(ui: RemoteUiState, nowMs: Long): Float {
        val duration = ui.state?.duration ?: 0.0
        if (duration <= 0) return 0f
        return (ui.positionSeconds(nowMs) / duration).toFloat().coerceIn(0f, 1f)
    }

    /** «Играет на ПК» — чип сверху плеера и строка мини-плеера. */
    fun playingOn(ui: RemoteUiState): String = t("Играет на {name}", mapOf("name" to ui.pcName))

    /** Заголовок очереди: «Далее · название списка» или просто «Далее». */
    fun upNextTitle(state: RemoteState?): String {
        val context = state?.contextTitle?.takeIf { it.isNotEmpty() } ?: return t("Далее")
        return t("Далее · {name}", mapOf("name" to context))
    }

    /** Ничего в очереди — вместо списка кнопка «Sonar Mix на ПК». */
    fun showsWave(state: RemoteState?): Boolean = state?.queue.isNullOrEmpty()

    /** Дорожка с треком — есть что перематывать. */
    fun showsProgress(state: RemoteState?): Boolean = state?.track != null

    fun repeatLabel(on: Boolean): String = if (on) t("Повтор включён") else t("Повтор выключен")

    fun shuffleLabel(on: Boolean): String = if (on) t("Перемешивание включено") else t("Перемешивание выключено")

    /** Кнопки ПК живут только при связи: пока её нет, они бледные и не нажимаются. */
    fun controlsEnabled(ui: RemoteUiState): Boolean = ui.isConnected

    private const val MS_PER_SECOND = 1000.0
}

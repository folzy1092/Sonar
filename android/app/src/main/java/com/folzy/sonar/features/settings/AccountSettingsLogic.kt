package com.folzy.sonar.features.settings

import com.folzy.sonar.core.account.AccountDevice
import com.folzy.sonar.core.account.AccountUser
import com.folzy.sonar.core.account.AccountValidation
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.account.AuthGateText
import com.folzy.sonar.features.account.RegisterFields
import com.folzy.sonar.features.account.Translate
import kotlin.coroutines.cancellation.CancellationException

// Логика аккаунта в настройках без Compose — порт состояния `GeneralSettingsView`, `AccountSecurityView` и `DevicesView`
// iPhone (карточка аккаунта, пароль, Telegram, устройства). Тексты здесь — русские ключи словаря; где нужен готовый текст,
// он идёт через `translate` (по умолчанию `t`), чтобы тесты не зависели от языка телефона. Экраны: `AccountSettings.kt`,
// `AccountDevices.kt`. **Правила (24 часа до выхода на других устройствах, проверки пароля) — общие с ПК и iPhone.**

private val translateWithT: Translate = { key, params -> t(key, params) }

object AccountSettingsText {
    /** `DevicesView.tooNew` на iPhone — правило сервера `session_too_new`. */
    const val TOO_NEW = "Вход был недавно — завершать другие сессии можно через 24 часа"
    const val SESSION_ENDED = "Сессия закончилась — войди заново"
    const val LINK_EXPIRED = "Ссылка истекла — попробуй ещё раз"
    const val PASSWORD_REQUIRED_FOR_UNLINK = "Сначала задай пароль — без него Telegram отвязать нельзя."
    const val NO_PASSWORD_YET = "Пароля ещё нет — ты входил только через Telegram."

    /**
     * Текст ошибки для экранов аккаунта: как у форм входа ([AuthGateText.errorText]), но 401 здесь — не «неверный пароль», а
     * «сессия закончилась» (сессию `ApiClient` уже стёр). Отмену не глотаем.
     */
    fun errorText(error: Throwable, translate: Translate = translateWithT): String {
        if (error is CancellationException) throw error
        if (error is ApiError && error.kind == ApiError.Kind.UNAUTHORIZED) return translate(SESSION_ENDED, emptyMap())
        return AuthGateText.errorText(error, translate)
    }

    /** Ошибка «выйти на устройстве»: `session_too_new` — своё пояснение про 24 часа. */
    fun revokeErrorText(error: Throwable, translate: Translate = translateWithT): String {
        if (error is ApiError && error.code == ApiError.SESSION_TOO_NEW_CODE) return translate(TOO_NEW, emptyMap())
        return errorText(error, translate)
    }

    fun accountTitle(user: AccountUser): String = "@${user.username}"

    fun accountSubtitle(user: AccountUser, translate: Translate = translateWithT): String =
        translate("Логин: {login}", mapOf("login" to user.login))

    fun accountNumber(user: AccountUser): String? = user.number?.let { "#$it" }

    /** Под карточкой пароля: без пароля (вход был только через Telegram) — пояснение. */
    fun passwordFooter(user: AccountUser): String? = if (user.hasPassword) null else NO_PASSWORD_YET

    fun passwordButton(user: AccountUser): String = if (user.hasPassword) "Сменить пароль" else "Задать пароль"

    /** Под карточкой Telegram: привязан, а пароля нет — отвязать нельзя, пока не задан пароль. */
    fun telegramFooter(user: AccountUser): String? =
        if (user.telegram != null && !user.hasPassword) PASSWORD_REQUIRED_FOR_UNLINK else null

    /** «@name» привязанного Telegram, а если ника нет — «Привязан» (ключ словаря). */
    fun telegramTitle(telegram: AccountUser.Telegram): String = telegram.username?.let { "@$it" } ?: "Привязан"

    /** Отвязывать можно, только если есть пароль (иначе аккаунт останется без входа). */
    fun canUnlinkTelegram(user: AccountUser, busy: Boolean): Boolean = user.hasPassword && !busy
}

/** Форма смены пароля. Как на iPhone: без пароля («вошёл через Telegram») текущий пароль не спрашиваем. */
data class PasswordForm(
    val old: String = "",
    val new: String = "",
    val repeat: String = "",
    val hasPassword: Boolean = true,
) {
    /** Проблема нового пароля — после ввода, не на пустом поле. Русский ключ или `null`. */
    val newProblem: String? get() = if (new.isEmpty()) null else AccountValidation.passwordProblem(new)

    val repeatProblem: String? get() = if (repeat.isEmpty() || repeat == new) null else RegisterFields.PASSWORDS_DIFFER

    /** Текущий пароль для запроса: нет пароля — `null`. */
    val oldForRequest: String? get() = if (hasPassword) old else null

    fun canSave(busy: Boolean): Boolean =
        !busy && (!hasPassword || old.isNotEmpty()) && AccountValidation.passwordProblem(new) == null && new == repeat
}

/** Строки списка устройств. */
object DeviceText {
    private const val MS_PER_SECOND = 1_000L
    private const val SECONDS_PER_MINUTE = 60L
    private const val MINUTES_PER_HOUR = 60L
    private const val HOURS_PER_DAY = 24L

    /** «только что» / «5 мин назад» / «3 ч назад» / «2 дн назад» — ключи словаря с `{n}`. */
    fun ago(thenMs: Long, nowMs: Long, translate: Translate = translateWithT): String {
        val seconds = maxOf(0L, (nowMs - thenMs) / MS_PER_SECOND)
        val minutes = seconds / SECONDS_PER_MINUTE
        val hours = minutes / MINUTES_PER_HOUR
        return when {
            minutes < 1 -> translate("только что", emptyMap())
            hours < 1 -> translate("{n} мин назад", mapOf("n" to "$minutes"))
            hours < HOURS_PER_DAY -> translate("{n} ч назад", mapOf("n" to "$hours"))
            else -> translate("{n} дн назад", mapOf("n" to "${hours / HOURS_PER_DAY}"))
        }
    }

    /** «Сейчас здесь · Sonar 1.0 · Android 15» или «5 мин назад · …» (версия и система — если сообщило устройство). */
    fun subtitle(device: AccountDevice, nowMs: Long, translate: Translate = translateWithT): String {
        val seen = if (device.current) translate("Сейчас здесь", emptyMap()) else ago(device.lastSeenAt, nowMs, translate)
        val parts = listOfNotNull(seen, device.appVersion?.let { "Sonar $it" }, device.os?.takeIf { it.isNotEmpty() })
        return parts.joinToString(" · ")
    }

    /** Это устройство первым, остальные — как отдал `AccountStore.devices` (уже по времени в сети). */
    fun split(devices: List<AccountDevice>): Pair<AccountDevice?, List<AccountDevice>> =
        devices.firstOrNull { it.current } to devices.filterNot { it.current }

    /** Название действия «выйти»: на этом устройстве — выход из аккаунта (ключ словаря). */
    fun revokeLabel(device: AccountDevice): String = if (device.current) "Выйти из аккаунта" else "Выйти на устройстве"

    fun revokeTitle(device: AccountDevice, translate: Translate = translateWithT): String =
        translate("Выйти на «{name}»?", mapOf("name" to device.name))

    fun revokeMessage(device: AccountDevice): String =
        if (device.current) "Придётся войти заново." else "На этом устройстве придётся войти заново."

    /** Выйти на этом устройстве можно всегда, на других — когда своя сессия старше 24 часов. */
    fun canRevoke(device: AccountDevice, canRevokeOthers: Boolean): Boolean = device.current || canRevokeOthers

    /** Пояснение, почему «выйти» погашено (ключ словаря), или `null`. */
    fun revokeNote(device: AccountDevice, canRevokeOthers: Boolean): String? =
        if (canRevoke(device, canRevokeOthers)) null else AccountSettingsText.TOO_NEW

    /** Под списком других устройств: пока рано выходить на них — то же пояснение. */
    fun othersFooter(canRevokeOthers: Boolean): String? = if (canRevokeOthers) null else AccountSettingsText.TOO_NEW

    /** Имя для переименования: обрезанные пробелы, пустое — `null` (`AccountStore.renameDevice` пустое тоже не шлёт). */
    fun cleanName(raw: String): String? = raw.trim().takeIf { it.isNotEmpty() }
}

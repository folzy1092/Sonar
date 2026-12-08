package com.folzy.sonar.core.account

import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// Блокировка аккаунта (`403 account_banned`, docs/API.md §1) — порт `ios/Sonar/Core/Account/AccountBan.swift`. Сервер не
// стирает сессию, а отвечает этим кодом на любой запрос; приложение выходит из аккаунта само и показывает срок и причину.
// **Правило «причина — до 200 символов, пустая — нет причины» общее для iPhone и Android: менять в обоих местах.**

/** До когда и почему заблокирован аккаунт. Строить через [of] / [from]: они чистят причину. */
data class BanInfo(
    /** До какого момента (мс Unix); `null` — навсегда. */
    val until: Long?,
    val reason: String?,
) {
    val isForever: Boolean get() = until == null

    /** Срок вышел (экран мог пролежать долго): ворота тогда просто просят войти заново. */
    fun isOver(now: Long): Boolean = until != null && now >= until

    /** «27.11.2026, 14:05» в языке интерфейса; `null` — навсегда. */
    fun untilText(locale: Locale, timeZone: TimeZone = TimeZone.getDefault()): String? {
        val moment = until ?: return null
        val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
        format.timeZone = timeZone
        return format.format(Date(moment))
    }

    companion object {
        const val REASON_MAX = 200

        fun of(until: Long?, reason: String?): BanInfo {
            val trimmed = reason?.trim().orEmpty()
            val clipped = if (trimmed.codePointCount(0, trimmed.length) > REASON_MAX) {
                trimmed.substring(0, trimmed.offsetByCodePoints(0, REASON_MAX))
            } else {
                trimmed
            }
            return BanInfo(until, clipped.ifEmpty { null })
        }

        /** Из ошибки API; не блокировка — `null`. */
        fun from(error: ApiError): BanInfo? = if (error.isBanned) of(error.until, error.reason) else null
    }
}

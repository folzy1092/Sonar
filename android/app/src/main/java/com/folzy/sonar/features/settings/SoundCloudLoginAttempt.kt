package com.folzy.sonar.features.settings

import java.net.URI

/**
 * Одна попытка входа в SoundCloud: от открытия окна до токена или закрытия. Чистый класс без Android API.
 * `stale` — токен, который уже был до входа (отвергнутый или старый): его cookie не принимаем. Токен выходит наружу
 * только через [accept] и ровно один раз; после [cancel] и после успеха попытка ничего не принимает. Состояние у каждой
 * попытки своё: `cancel` старой не задевает новую. Ошибка загрузки страницы попытку не кончает — вход решает cookie.
 */
class SoundCloudLoginAttempt(val stale: String?) {
    enum class State { Waiting, Accepted, Cancelled }

    @Volatile
    var state: State = State.Waiting
        private set

    /** Попытка ещё ждёт токен. */
    val isWaiting: Boolean get() = state == State.Waiting

    /** true — токен принят: непустой, не `stale`, попытка ещё ждала. Дальше попытка закрыта. */
    @Synchronized
    fun accept(token: String?): Boolean {
        if (state != State.Waiting) return false
        if (token.isNullOrEmpty() || token == stale) return false
        state = State.Accepted
        return true
    }

    /** Окно закрыли: поздняя cookie игнорируется. Принятую попытку не трогает. */
    @Synchronized
    fun cancel() {
        if (state == State.Waiting) state = State.Cancelled
    }
}

/** Какие адреса окно входа не открывает: магазин и app-link воронки «скачай приложение» уводят из Sonar. */
object SoundCloudLoginRules {
    private val WEB_SCHEMES = setOf("http", "https")

    /** Хост сам или любой его поддомен. */
    private val BLOCKED_HOSTS = listOf(
        "play.google.com",
        "market.android.com",
        "app.goo.gl",
        "page.link",
        "app.link",
        "onelink.me",
    )

    /** true — окно этот адрес не открывает: не сайт (intent://, market://, file://) или хост магазина / app-link. */
    fun blocked(scheme: String?, host: String?): Boolean {
        if (scheme?.lowercase() !in WEB_SCHEMES) return true
        val name = host?.lowercase()?.trimEnd('.') ?: return false
        return BLOCKED_HOSTS.any { name == it || name.endsWith(".$it") }
    }

    /** То же по строке адреса; непонятный адрес — блок. */
    fun blocked(url: String): Boolean {
        val uri = try {
            URI(url)
        } catch (_: java.net.URISyntaxException) {
            return true
        }
        return blocked(uri.scheme, uri.host)
    }
}

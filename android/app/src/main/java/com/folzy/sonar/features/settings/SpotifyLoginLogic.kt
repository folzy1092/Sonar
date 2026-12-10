package com.folzy.sonar.features.settings

import com.folzy.sonar.core.providers.Spotify

// Чистая логика окна входа в Spotify (без Android — проверяется на JVM). Порт смысла `CookieLoginSheet.swift` с
// `cookie: "sp_dc", domain: "spotify.com"`: человек входит на accounts.spotify.com, браузер возвращается на open.spotify.com —
// тогда из cookie домена spotify.com берётся `sp_dc` и окно закрывается. На iPhone у окна временное хранилище; на Android
// `CookieManager` один на приложение (в нём живёт и вход SoundCloud), поэтому до и после окна стираются только cookie spotify.com.

object SpotifyLoginLogic {
    /** Имя cookie входа Spotify: по ней `Spotify` получает веб-токен. */
    const val COOKIE_NAME = "sp_dc"

    /**
     * Адреса, по которым спрашиваем `CookieManager`: он отдаёт cookie только под конкретный адрес. `sp_dc` ставится на весь
     * `.spotify.com`, поэтому видна на любом из них.
     */
    val COOKIE_URLS: List<String> = listOf(
        "https://open.spotify.com/",
        "https://accounts.spotify.com/",
        "https://www.spotify.com/",
        "https://spotify.com/",
    )

    /** Хосты, чьи cookie стираются до и после окна: только домен spotify.com — SoundCloud и YouTube не трогаем. */
    val FORGET_URLS: List<String> = COOKIE_URLS + listOf(
        "https://login.spotify.com/",
        "https://challenge.spotify.com/",
    )

    /** Окно вернулось на open.spotify.com: вход мог завершиться. */
    fun isWebPage(host: String?): Boolean = host.equals(Spotify.WEB_HOST, ignoreCase = true)

    /**
     * `sp_dc` из строк `Cookie` (по одной на адрес из [COOKIE_URLS]): первая непустая подходящая. Значение, непохожее на ключ
     * ([Spotify.normalizeSpDc] — слишком короткое или с лишними символами), вход не завершает: ждём дальше.
     */
    fun spDc(headers: List<String?>): String? =
        headers.firstNotNullOfOrNull { header ->
            LoginCookies.pairs(header).firstOrNull { it.first == COOKIE_NAME }?.second?.let(Spotify::normalizeSpDc)
        }
}

package com.folzy.sonar.features.settings

import com.folzy.sonar.core.providers.YouTubeAuth

// Чистая логика окна входа в YouTube Music (без Android — проверяется на JVM). Порт смысла `YouTubeLoginSheet.swift`: после
// входа браузер возвращается на music.youtube.com — тогда из cookie домена youtube.com собирается заголовок (`SAPISID` нужен для
// подписи запросов) и окно закрывается. На iPhone у окна временное хранилище cookie; на Android `CookieManager` один на
// приложение (в нём живёт и вход SoundCloud), поэтому после окна стираются только cookie Google и YouTube ([expiries]).

object YouTubeLoginLogic {
    /**
     * Адреса, по которым спрашиваем `CookieManager`: он отдаёт cookie только под конкретный адрес. Только домен youtube.com —
     * cookie `google.com` (сам вход в Google) в Sonar не попадают, как и на iPhone (`hasSuffix("youtube.com")`).
     */
    val COOKIE_URLS: List<String> = listOf(
        "https://music.youtube.com/",
        "https://www.youtube.com/",
        "https://youtube.com/",
    )

    /**
     * Хосты, чьи cookie стираются после окна: сам вход в Google (иначе следующее окно сразу возьмёт тот же аккаунт и
     * «Другой аккаунт» не сработает) и YouTube. Другие сайты — SoundCloud — не трогаем.
     */
    val FORGET_URLS: List<String> = listOf(
        "https://accounts.google.com/",
        "https://www.google.com/",
        "https://google.com/",
        "https://myaccount.google.com/",
        "https://accounts.youtube.com/",
        "https://consent.youtube.com/",
    ) + COOKIE_URLS

    /** Окно вернулось на music.youtube.com: вход мог завершиться. */
    fun isMusicPage(host: String?): Boolean = host.equals(YouTubeAuth.MUSIC_HOST, ignoreCase = true)

    /** Строка `Cookie` → пары (имя, значение), см. [LoginCookies.pairs]. */
    fun pairs(header: String?): List<Pair<String, String>> = LoginCookies.pairs(header)

    /**
     * Cookie со всех адресов [COOKIE_URLS] → заголовок для `connectYouTube`; одноимённые — первая (cookie «только для хоста»
     * music.youtube.com идёт раньше общей). Нет `SAPISID` — вход ещё не завершён, null.
     */
    fun cookieHeader(headers: List<String?>): String? {
        val merged = LinkedHashMap<String, String>()
        for (header in headers) for ((name, value) in pairs(header)) merged.putIfAbsent(name, value)
        return YouTubeAuth.cookieHeader(merged.map { it.key to it.value })
    }

    /** Имена cookie со всех строк `Cookie` — что стирать. */
    fun names(headers: List<String?>): Set<String> = LoginCookies.names(headers)

    /** Строки `Set-Cookie`, гасящие cookie [name] на [host], см. [LoginCookies.expiries]. */
    fun expiries(name: String, host: String): List<String> = LoginCookies.expiries(name, host)
}

package com.folzy.sonar.features.settings

// Cookie окон входа (YouTube Music, Spotify) — общая часть без Android, проверяется на JVM. `CookieManager` отдаёт только строку
// `Cookie` под конкретный адрес и не умеет «удалить по имени», поэтому имена читаем из строки, а гасим записью с `Max-Age=0`.

object LoginCookies {
    /** Строка `Cookie` от `CookieManager.getCookie` (`a=1; b=2`) → пары (имя, значение); без `=` и с пустым именем — пропуск. */
    fun pairs(header: String?): List<Pair<String, String>> {
        if (header.isNullOrBlank()) return emptyList()
        return header.split(';').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val name = part.substring(0, eq).trim()
            if (name.isEmpty()) null else name to part.substring(eq + 1).trim()
        }
    }

    /** Имена cookie со всех строк `Cookie` — что стирать. */
    fun names(headers: List<String?>): Set<String> = headers.flatMapTo(LinkedHashSet()) { header -> pairs(header).map { it.first } }

    /** Хост из адреса вида `https://host/` — для [expiries]. */
    fun hostOf(url: String): String = url.removePrefix("https://").trimEnd('/')

    /**
     * Строки `Set-Cookie`, которые гасят cookie [name] на [host]: `CookieManager` не отдаёт ни домен, ни путь, поэтому гасим
     * обычную cookie хоста, «домен и поддомены» (`.host`) и общий корень (`.youtube.com`, `.spotify.com`). `Secure` нужен
     * префиксным `__Secure-` / `__Host-`: без него браузер такую запись не примет.
     */
    fun expiries(name: String, host: String): List<String> {
        val parts = host.lowercase().split('.')
        val root = if (parts.size >= 2) parts.takeLast(2).joinToString(".") else host
        val domains = listOf(null, host, ".$host", ".$root").distinct()
        return domains.map { domain ->
            buildString {
                append(name).append("=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/; Secure")
                if (domain != null) append("; Domain=").append(domain)
            }
        }
    }
}

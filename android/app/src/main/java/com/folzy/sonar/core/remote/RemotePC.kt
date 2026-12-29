package com.folzy.sonar.core.remote

import java.net.URI
import java.net.URLDecoder
import okhttp3.HttpUrl

// ПК в списке «Где играть», ссылка из QR и тексты ошибок пульта. Порт нижней части
// `ios/Sonar/Core/Remote/RemoteProtocol.swift`. **Менять в обоих местах: iOS, Android** (ссылку собирает ПК — `mod.rs` `pair_link`).

/**
 * ПК, к которому можно подключиться: найден в сети (NSD, адрес уже определён) или пришёл из QR (адрес и порт).
 * На iPhone есть ещё «служба Bonjour без адреса» — NWConnection сам её разрешает; `NsdManager` отдаёт адрес только после
 * `resolveService`, поэтому у Android всегда `host` и `port`.
 */
data class RemotePC(val id: String, val name: String, val host: String, val port: Int) {
    companion object {
        /**
         * Из TXT службы (`mdns.rs`: `id`, `v`, `name`). Нет id — служба чужая или старая, не показываем; другая версия
         * протокола — тоже. Нет имени в TXT — имя службы.
         */
        fun fromService(serviceName: String, host: String, port: Int, txt: Map<String, String>): RemotePC? {
            val id = txt["id"]?.takeIf { it.isNotEmpty() } ?: return null
            txt["v"]?.let { if (it.toIntOrNull() != RemoteProtocol.VERSION) return null }
            if (host.isEmpty() || port !in 1..MAX_PORT) return null
            val title = txt["name"]?.let { RemoteProtocol.cleanName(it, fallback = "PC") } ?: serviceName
            return RemotePC(id, title, host, port)
        }

        const val MAX_PORT = 65535
    }
}

/** Результаты поиска → список: без повторов по id (один ПК может прийти по Wi‑Fi и по кабелю), по имени. */
fun List<RemotePC>.uniqueSorted(): List<RemotePC> =
    sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }).distinctBy { it.id }

/** TXT-запись службы NSD (значения — байты) → строки; не UTF‑8 и пустые значения пропускаем. */
fun txtOf(attributes: Map<String, ByteArray?>): Map<String, String> =
    attributes.mapNotNull { (key, value) -> value?.let { key to it.toString(Charsets.UTF_8) } }.toMap()

/** `sonar://remote/pair?pc=&name=&host=&port=&code=` — QR с экрана «Система → Пульт» (`mod.rs` `pair_link`). */
data class RemotePairLink(val pc: RemotePC, val code: String) {
    companion object {
        /** `null` — не наша ссылка или в ней чего-то не хватает. */
        fun parse(link: String): RemotePairLink? {
            val uri = runCatching { URI(link) }.getOrNull() ?: return null
            if (uri.scheme?.lowercase() != "sonar" || uri.host?.lowercase() != "remote") return null
            if (uri.path.orEmpty().trim('/').substringBefore('/').lowercase() != "pair") return null
            val query = query(uri.rawQuery ?: return null)
            val id = query["pc"]?.takeIf { it.isNotEmpty() } ?: return null
            val host = query["host"]?.takeIf { it.isNotEmpty() && '%' !in it } ?: return null
            // Проверяем только поле host, без DNS и подключения. Битый QR не должен отключать текущий пульт.
            try {
                HttpUrl.Builder().host(host)
            } catch (_: IllegalArgumentException) {
                return null
            }
            val port = query["port"]?.toIntOrNull()?.takeIf { it in 1..RemotePC.MAX_PORT } ?: return null
            val code = query["code"]?.takeIf(RemoteProtocol::isCode) ?: return null
            val name = query["name"]?.let { RemoteProtocol.cleanName(it, fallback = host) } ?: host
            return RemotePairLink(RemotePC(id, name, host, port), code)
        }

        /** Первое значение каждого ключа; «+» остаётся плюсом (ПК кодирует пробел как `%20`). */
        private fun query(raw: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (part in raw.split('&')) {
                val name = part.substringBefore('=')
                if (name.isEmpty() || !part.contains('=')) continue
                val value = runCatching { URLDecoder.decode(part.substringAfter('=').replace("+", "%2B"), "UTF-8") }.getOrNull() ?: continue
                out.putIfAbsent(name, value)
            }
            return out
        }
    }
}

/** Ошибка от ПК → текст для человека (по-русски; переводит `t()` на месте показа). */
object RemoteErrorText {
    fun russian(code: String): String = when (code) {
        "bad_code" -> "Код не подошёл — проверь цифры на экране ПК"
        "code_expired", "no_code" -> "Код устарел — на ПК нажми «Привязать iPhone» ещё раз"
        "code_burned" -> "Слишком много попыток — на ПК нажми «Привязать iPhone» ещё раз"
        "not_paired" -> "ПК не узнал этот телефон — введи новый код"
        "bad_version" -> "Обнови Sonar на ПК или на телефоне — версии пульта разные"
        else -> "ПК не принял команду"
    }
}

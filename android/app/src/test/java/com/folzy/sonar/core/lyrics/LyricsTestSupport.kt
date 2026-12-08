package com.folzy.sonar.core.lyrics

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.JsonElement
import okhttp3.Request

/** Сеть без сети: ответ по запросу (`null` — 404), все запросы записываются. */
class FakeLyricsTransport(private val respond: (Request) -> LyricsResponse?) : LyricsTransport {
    val requests = CopyOnWriteArrayList<Request>()

    override suspend fun send(request: Request, timeoutMs: Long): LyricsResponse {
        requests += request
        return respond(request) ?: LyricsResponse(404, ByteArray(0))
    }

    val hosts: List<String> get() = requests.map { it.url.host }
}

fun reply(text: String, status: Int = 200, headers: Map<String, String> = emptyMap()) =
    LyricsResponse(status, text.toByteArray(), headers)

fun Request.param(name: String): String? = url.queryParameter(name)

val Request.path: String get() = url.encodedPath

fun pair(artist: String, title: String) = com.folzy.sonar.core.text.TitlePair(artist, title)

/** Заглушка ссылки на сервер Sonar: ответ по методу и пути (`null` — 404), записывает вызовы. */
class FakeServerLink(var available: Boolean = true, private val respond: (String, String) -> ServerReply?) : LyricsServerLink {
    val calls = CopyOnWriteArrayList<Triple<String, String, JsonElement?>>()

    override fun isAvailable(): Boolean = available

    override suspend fun get(path: String, timeoutMs: Long): ServerReply {
        calls += Triple("GET", path, null)
        return respond("GET", path) ?: ServerReply(404)
    }

    override suspend fun post(path: String, body: JsonElement, timeoutMs: Long): ServerReply {
        calls += Triple("POST", path, body)
        return respond("POST", path) ?: ServerReply(404)
    }

    fun posts(): List<Triple<String, String, JsonElement?>> = calls.filter { it.first == "POST" }
}

fun ok(text: String, status: Int = 200) = ServerReply(status, text.toByteArray())

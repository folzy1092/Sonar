package com.folzy.sonar.core.remote

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Общие подделки для тестов пульта: ПК, который отвечает по сценарию, без сети и без Android.

const val TEST_KEY = "kkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkk" // 43 символа, как у настоящего ключа
const val TEST_PC_ID = "pc-1"

val testPhone = RemoteDevice("a1b2c3d4-0000-4000-8000-000000000001", "iPhone 16")
val testPC = RemotePC(TEST_PC_ID, "Folzy-PC", "192.168.1.5", RemoteProtocol.DEFAULT_PORT)

fun track(ref: String, title: String = "T"): Track = Track(ref = ref, title = title, artist = "A", durationMs = 200_000)

/** Ответ ПК: конверт `{v, type, re, body}`. */
fun pcReply(type: String, re: String?, body: String = "{}"): String =
    """{"v":1,"type":"$type",${if (re != null) "\"re\":\"$re\"," else ""}"body":$body}"""

fun welcomeText(re: String?, pcId: String = TEST_PC_ID, name: String = "Folzy-PC") =
    pcReply("welcome", re, """{"pc":{"id":"$pcId","name":"$name"}}""")

/** Что пришло от телефона: тип, id и тело. */
class Sent(val text: String) {
    private val root = SonarJson.parseToJsonElement(text) as JsonObject
    val type: String = (root["type"] as JsonPrimitive).content
    val id: String = (root["id"] as JsonPrimitive).content
    val body: JsonObject = root["body"] as? JsonObject ?: JsonObject(emptyMap())
}

class FakeConnection(
    val pc: RemotePC,
    val maxMessage: Int,
    private val onEvent: (RemoteEvent) -> Unit,
    private val script: (FakeConnection, Sent) -> Unit,
    private val autoReady: Boolean,
) : RemoteConnection {
    val sent = java.util.concurrent.CopyOnWriteArrayList<Sent>()

    @Volatile
    var started = false

    @Volatile
    var cancelled = false

    override fun start() {
        started = true
        if (autoReady) emit(RemoteEvent.Ready)
    }

    override fun send(text: String) {
        if (cancelled) return
        val message = Sent(text)
        sent += message
        script(this, message)
    }

    override fun cancel() {
        cancelled = true
    }

    /** Сообщение от ПК (после `cancel` события не приходят — как у настоящей связи). */
    fun emit(event: RemoteEvent) {
        if (!cancelled) onEvent(event)
    }

    /** Запоздалое событие уже закрытой связи: настоящая связь так не делает, но гонка возможна — контроллер обязан отбросить. */
    fun emitLate(event: RemoteEvent) = onEvent(event)

    fun say(text: String) = emit(RemoteEvent.Message(text))

    fun types(): List<String> = sent.map { it.type }
}

/** Делает подделки связей и хранит их по порядку создания. */
class FakeConnector(
    private val autoReady: Boolean = true,
    var script: (FakeConnection, Sent) -> Unit = { _, _ -> },
) : RemoteConnector {
    val connections = java.util.concurrent.CopyOnWriteArrayList<FakeConnection>()

    override fun create(pc: RemotePC, maxMessage: Int, onEvent: (RemoteEvent) -> Unit): RemoteConnection =
        FakeConnection(pc, maxMessage, onEvent, { c, m -> script(c, m) }, autoReady).also { connections += it }

    val last: FakeConnection get() = connections.last()
}

/** Обычный ПК: на `hello` и `pair` отвечает входом, на пустой запрос — ничем; остальное — [extra]. */
fun pcScript(
    pcId: String = TEST_PC_ID,
    key: String = TEST_KEY,
    code: String = "123456",
    extra: (FakeConnection, Sent) -> Unit = { _, _ -> },
): (FakeConnection, Sent) -> Unit = { connection, message ->
    when (message.type) {
        "hello" ->
            if ((message.body["key"] as? JsonPrimitive)?.content == key) connection.say(welcomeText(message.id, pcId))
            else connection.say(pcReply("error", message.id, """{"code":"not_paired"}"""))
        "pair" ->
            if ((message.body["code"] as? JsonPrimitive)?.content == code) {
                connection.say(pcReply("paired", message.id, """{"pc":{"id":"$pcId","name":"Folzy-PC"},"key":"$key"}"""))
            } else {
                connection.say(pcReply("error", message.id, """{"code":"bad_code"}"""))
            }
        "ping" -> connection.say(pcReply("pong", message.id))
        else -> extra(connection, message)
    }
}

/** Поиск, который сразу «находит» заданные ПК (или падает). */
class FakeBrowser(private val found: List<RemotePC> = emptyList(), private val failWith: String? = null) : RemoteBrowser {
    var started = 0
    var stopped = 0
    override var isRunning = false

    override fun start(onChange: (List<RemotePC>) -> Unit, onFail: (String) -> Unit) {
        started++
        isRunning = true
        if (failWith != null) onFail(failWith) else if (found.isNotEmpty()) onChange(found)
    }

    override fun stop() {
        stopped++
        isRunning = false
    }
}

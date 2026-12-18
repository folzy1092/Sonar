package com.folzy.sonar.core.onboarding

import android.content.SharedPreferences
import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

@Serializable data class StarterArtist(val ref: String, val name: String, val source: String)
@Serializable data class StarterDecision(val status: String, val pendingService: String? = null, val artists: List<StarterArtist> = emptyList())
data class ScopedDecision(val uid: String, val decision: StarterDecision)

/** This stays in memory. Do not log, serialize or place it in saved state. */
class StarterSession(val uid: String, internal val token: String)

interface StarterEvents {
    fun read(uid: String): List<String>
    fun write(uid: String, events: List<String>)
}
class PersistentStarterEvents(private val prefs: SharedPreferences) : StarterEvents {
    override fun read(uid: String) = prefs.getString("events." + uid, "").orEmpty().split(',').filter { it.isNotEmpty() }
    override fun write(uid: String, events: List<String>) {
        val key = "events." + uid
        if (events.isEmpty()) prefs.edit().remove(key).apply() else prefs.edit().putString(key, events.joinToString(",")).apply()
    }
}
fun interface StarterWire {
    suspend fun send(session: StarterSession, method: String, path: String, data: kotlinx.serialization.json.JsonElement?,
                     query: List<Pair<String, String>>): StarterDecision
}
fun ApiClient.starterWire() = StarterWire { session, method, path, data, query ->
    sendForSession(method, path, StarterDecision.serializer(), session.token, data, query)
}
class StarterArtists(
    private val wire: StarterWire,
    private val prefs: StarterEvents,
    private val scope: CoroutineScope,
    private val identity: () -> StarterSession?,
    private val online: () -> Boolean,
) {
    private val serial = Mutex()
    private val active = MutableStateFlow<ScopedDecision?>(null)
    val state = active.asStateFlow()
    fun session(): StarterSession? = identity()
    fun selected(): List<StarterArtist> = active.value?.takeIf { it.uid == identity()?.uid && it.decision.status == "selected" }?.decision?.artists.orEmpty()
    fun selectedRefs(): List<String> = selected().map { it.ref }
    private fun matches(s: StarterSession) = identity()?.let { it.uid == s.uid && it.token == s.token } == true
    private fun check(s: StarterSession) { if (!matches(s)) throw CancellationException("Account changed") }
    private fun set(s: StarterSession, result: StarterDecision) { check(s); active.value = ScopedDecision(s.uid, result) }
    private fun events(s: StarterSession) = prefs.read(s.uid)

    /** Persist only explicit events on the originating account. No credentials, names, drafts or listening history. */
    fun changed(s: StarterSession?, source: String, connected: Boolean) {
        if (s == null || !matches(s) || source !in SOURCES) return
        val cached = active.value?.takeIf { it.uid == s.uid }?.decision
        if (cached != null && cached.status != "pending") return
        val event = (if (connected) "+" else "-") + source
        synchronized(prefs) {
            val queue = events(s)
            if (queue.lastOrNull() != event) prefs.write(s.uid, queue + event)
        }
        scope.launch { refresh(s) }
    }

    private suspend fun request(s: StarterSession, method: String, path: String = PATH,
                                data: kotlinx.serialization.json.JsonElement? = null, query: List<Pair<String,String>> = emptyList()): StarterDecision {
        check(s)
        val result = wire.send(s, method, path, data, query)
        check(s)
        return result
    }

    /** All writers for the same process are ordered. A request dispatched with an old session cannot mutate a new account. */
    private suspend fun drain(s: StarterSession): StarterDecision? {
        var last: StarterDecision? = null
        while (true) {
            val head = synchronized(prefs) { events(s).firstOrNull() } ?: return last
            val reply = if (head == "skip") request(s, "PUT", data = ApiClient.obj("artists" to JsonArray(emptyList())))
            else request(s, "PUT", "$PATH/service", ApiClient.obj(
                    "source" to JsonPrimitive(head.drop(1)), "connected" to JsonPrimitive(head.startsWith("+"))))
            last = reply
            synchronized(prefs) {
                val rest = events(s).drop(1)
                prefs.write(s.uid, if (reply.status != "pending") emptyList() else rest)
            }
        }
    }

    suspend fun refresh(s: StarterSession? = identity()) {
        if (s == null) { if (identity() == null) active.value = null; return }
        if (!matches(s)) return
        if (active.value?.uid != s.uid) active.value = null
        if (!online()) return
        try {
            serial.withLock { set(s, drain(s) ?: request(s, "GET")) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Connectivity/reachability/resume will retry; login is never blocked. */ }
    }

    suspend fun choose(s: StarterSession, artists: List<StarterArtist>) {
        serial.withLock {
            drain(s)
            val payload = JsonArray(artists.map { a -> ApiClient.obj("ref" to JsonPrimitive(a.ref), "name" to JsonPrimitive(a.name),
                                                                    "source" to JsonPrimitive(a.source)) })
            try { set(s, request(s, "PUT", data = ApiClient.obj("artists" to payload))) }
            catch (e: ApiError) {
                if (e.status == 409) set(s, request(s, "GET"))
                throw e
            }
        }
    }

    /** "Skip all" is an explicit terminal decision, not a local completion of the tips. Retry if offline. */
    fun skipAll() {
        val s = identity() ?: return
        synchronized(prefs) { prefs.write(s.uid, events(s) + "skip") }
        scope.launch { refresh(s) }
    }

    suspend fun remove(s: StarterSession, a: StarterArtist) = serial.withLock {
        set(s, request(s, "DELETE", "$PATH/${a.source}", query = listOf("ref" to a.ref)))
    }
    companion object {
        private const val PATH = "onboarding/artists"
        val SOURCES = setOf("sc", "ym", "sp", "yt")
    }
}

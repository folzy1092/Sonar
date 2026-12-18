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
@Serializable data class StarterDecision(val status: String, val pendingService: String? = null, val artists: List<StarterArtist> = emptyList(),
    val connectionGeneration: Long? = null, val serviceGenerations: Map<String,Long> = emptyMap())
data class ScopedDecision(val uid: String, val decision: StarterDecision)

/** This stays in memory. Do not log, serialize or place it in saved state. */
class StarterSession(val uid: String, internal val token: String)

interface StarterEvents {
    fun read(uid: String): List<String>
    fun write(uid: String, events: List<String>)
    fun revision(uid: String, source: String): Long = 0
    fun revisions(uid: String, values: Map<String,Long>) {}
}
class PersistentStarterEvents(private val prefs: SharedPreferences) : StarterEvents {
    override fun revision(uid: String, source: String) = prefs.getLong("rev.$uid.$source", 0)
    override fun revisions(uid: String, values: Map<String,Long>) {
        val edit = prefs.edit()
        for (src in StarterArtists.SOURCES) edit.putLong("rev.$uid.$src", values[src] ?: 0L)
        edit.apply()
    }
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
    private var nextAttempt = 0L
    private val attempts = mutableMapOf<Pair<String,String>, Long>()
    private val active = MutableStateFlow<ScopedDecision?>(null)
    val state = active.asStateFlow()
    fun session(): StarterSession? = identity()
    fun selected(): List<StarterArtist> = active.value?.takeIf { it.uid == identity()?.uid && it.decision.status == "selected" }?.decision?.artists.orEmpty()
    fun selectedRefs(): List<String> = selected().map { it.ref }
    private fun matches(s: StarterSession) = identity()?.let { it.uid == s.uid && it.token == s.token } == true
    private fun check(s: StarterSession) { if (!matches(s)) throw CancellationException("Account changed") }
    private fun set(s: StarterSession, result: StarterDecision) { check(s); synchronized(prefs) { prefs.revisions(s.uid, result.serviceGenerations); active.value = ScopedDecision(s.uid, result) } }
    private fun events(s: StarterSession) = prefs.read(s.uid)

    /** Capture account and source generation BEFORE opening provider auth, not after its async completion.
     * Each new explicit attempt also cancels stale callbacks for the same provider across this process. */
    fun begin(source: String): (Boolean) -> Unit {
        val s = identity() ?: return {}
        if (source !in SOURCES) return {}
        val key = s.uid to source
        val (attempt, expected) = synchronized(prefs) {
            val current = active.value?.takeIf { it.uid == s.uid }?.decision
            if (current != null && current.status != "pending") return {}
            val known = current?.serviceGenerations?.get(source) ?: prefs.revision(s.uid, source)
            val queued = events(s).mapNotNull { event ->
                val (name, rev) = parseEvent(event) ?: return@mapNotNull null
                if (name.drop(1) == source) rev + 1 else null
            }
            (++nextAttempt).also { attempts[key] = it } to maxOf(known, queued.maxOrNull() ?: 0L)
        }
        return publish@{ connected ->
            if (!matches(s)) return@publish
            synchronized(prefs) {
                if (attempts[key] != attempt) return@publish
                attempts.remove(key)
                val event = (if (connected) "+" else "-") + source + ":" + expected
                prefs.write(s.uid, events(s) + event)
            }
            scope.launch { refresh(s) }
        }
    }

    private fun parseEvent(raw: String): Pair<String, Long>? {
        val split = raw.split(':', limit=2)
        if (split.size != 2 || split[0].drop(1) !in SOURCES || split[0].firstOrNull() !in listOf('+','-')) return null
        return split[0] to (split[1].toLongOrNull() ?: return null)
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
            val event = parseEvent(head)
            if (head != "skip" && event == null) {
                // Older local builds queued bare source names; never guess their original connection generation.
                synchronized(prefs) { prefs.write(s.uid, events(s).drop(1)) }
                continue
            }
            val source = event?.first?.drop(1)
            val reply = try {
                if (head == "skip") request(s, "PUT", data = ApiClient.obj("artists" to JsonArray(emptyList())))
                else request(s, "PUT", "$PATH/service", ApiClient.obj(
                    "source" to JsonPrimitive(source!!), "connected" to JsonPrimitive(event!!.first.startsWith("+")),
                    "expectedGeneration" to JsonPrimitive(event.second)))
            } catch (e: ApiError) {
                if (e.status != 409 || source == null) throw e
                val fresh = request(s, "GET")
                synchronized(prefs) {
                    // Events derived from the rejected baseline must not be replayed as if they were fresh.
                    prefs.write(s.uid, events(s).filterNot { parseEvent(it)?.first?.drop(1) == source })
                    set(s, fresh)
                }
                last = fresh
                continue
            }
            last = reply
            synchronized(prefs) {
                prefs.write(s.uid, if (reply.status != "pending") emptyList() else events(s).drop(1))
                set(s, reply)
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

    suspend fun choose(s: StarterSession, artists: List<StarterArtist>, generation: Long) {
        serial.withLock {
            drain(s)
            val payload = JsonArray(artists.map { a -> ApiClient.obj("ref" to JsonPrimitive(a.ref), "name" to JsonPrimitive(a.name),
                                                                    "source" to JsonPrimitive(a.source)) })
            val data = if (artists.isEmpty()) ApiClient.obj("artists" to payload) else ApiClient.obj("artists" to payload, "connectionGeneration" to JsonPrimitive(generation))
            try { set(s, request(s, "PUT", data = data)) }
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

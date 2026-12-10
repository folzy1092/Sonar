package com.folzy.sonar.core.community

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * «Сообщество» с сервера (COMMUNITY Э6) — порт iPhone `CommunityStore` и ПК `lib/community.svelte.ts`: таблица «Слушатели»
 * лежит вместе со своим ключом (аккаунт · период · охват · строки) — экран рисует её, только если ключ совпал с выбранным;
 * кэш на минуту; поздний ответ прошлого выбора и смена аккаунта цифры не подменяют. Популярные плейлисты — тоже на минуту.
 * Без входа и в офлайне загрузка тихо ничего не делает ([available] = `false`).
 *
 * Эндпоинты (docs/API.md §5а-1): `GET community/listeners`, `GET community/playlists`, `POST share/p/{code}/saved`.
 */
class CommunityStore(
    private val client: ApiClient,
    private val isOffline: () -> Boolean,
    private val hasSession: () -> Boolean,
    /** Ник вошедшего (`""` — никого): сменился — всё прежнее выбрасывается. */
    private val myUsername: () -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Строки таблицы под своим ключом; `failed` — запрос не удался (строк нет). */
    data class Loaded(val key: String, val data: Listeners?, val failed: Boolean)

    private class Cached(val at: Long, val data: Listeners)

    private val lock = Any()
    private val listenersFlow = MutableStateFlow<Loaded?>(null)
    private val playlistsFlow = MutableStateFlow<List<SharedPlaylistCard>?>(null)
    private val cache = HashMap<String, Cached>()
    private var playlistsAt: Long? = null
    private val seq = AtomicInteger()
    private var owner = ""

    val listeners: StateFlow<Loaded?> = listenersFlow.asStateFlow()

    /** `null` — ещё не грузили; пусто — нет данных или сервер не ответил. */
    val playlists: StateFlow<List<SharedPlaylistCard>?> = playlistsFlow.asStateFlow()

    val me: String get() = myUsername()

    val available: Boolean get() = !isOffline() && hasSession()

    fun key(period: CommunityPeriod, scope: CommunityScope, limit: Int): String = "$me|${period.raw}|${scope.raw}|$limit"

    /** Выход из аккаунта: таблицы и плейлисты прошлого пользователя уходят. */
    fun reset() {
        seq.incrementAndGet()
        synchronized(lock) { clearLocked("") }
    }

    private fun resetIfOtherAccount() {
        val name = me
        synchronized(lock) {
            if (owner != name) clearLocked(name)
        }
    }

    private fun clearLocked(newOwner: String) {
        owner = newOwner
        cache.clear()
        listenersFlow.value = null
        playlistsFlow.value = null
        playlistsAt = null
    }

    /** Таблица «Слушатели»: из кэша (свежее минуты) или с сервера. Сбой — `failed`, прежняя таблица под другим ключом не трогается. */
    suspend fun loadListeners(period: CommunityPeriod, scope: CommunityScope, limit: Int) {
        if (!available) return
        resetIfOtherAccount()
        val who = synchronized(lock) { owner }
        val key = key(period, scope, limit)
        // до кэша: иначе поздний ответ прошлого запроса перетёр бы взятое из кэша
        val n = seq.incrementAndGet()
        synchronized(lock) {
            val hit = cache[key]
            if (hit != null && clock() - hit.at < FRESH_FOR_MS) {
                listenersFlow.value = Loaded(key, hit.data, failed = false)
                return
            }
        }
        val raw = fetch(
            "community/listeners",
            listOf("period" to period.raw, "scope" to scope.raw, "limit" to limit.toString()),
        )
        if (n != seq.get() || who != me) return
        val data = raw?.let(CommunityCore::parseListeners)
        synchronized(lock) {
            if (data != null) cache[key] = Cached(clock(), data)
            listenersFlow.value = Loaded(key, data, failed = data == null)
        }
    }

    /** Популярные плейлисты недели (12 карточек). Не ответил сервер — прежние остаются, а при первом разе — пустой список. */
    suspend fun loadPlaylists() {
        if (!available) return
        resetIfOtherAccount()
        val at = synchronized(lock) { playlistsAt }
        if (playlistsFlow.value != null && at != null && clock() - at < FRESH_FOR_MS) return
        val who = synchronized(lock) { owner }
        val raw = fetch("community/playlists", listOf("period" to "week", "limit" to PLAYLISTS_LIMIT.toString()))
        if (who != me) return
        synchronized(lock) {
            if (raw != null) {
                playlistsFlow.value = CommunityCore.parsePlaylists(raw)
                playlistsAt = clock()
            } else if (playlistsFlow.value == null) {
                playlistsFlow.value = emptyList()
            }
        }
    }

    /** «Сохранить к себе» на `/p/<код>` — счётчик сохранений на сервере. Сбой молча: счётчик не стоит ошибки на экране. */
    suspend fun markSaved(code: String) {
        if (!available) return
        // код — буквы и цифры; всё остальное в путь не пускаем (слэш и `..` дали бы чужой путь)
        val clean = code.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }
        if (clean.isEmpty()) return
        try {
            client.call("POST", "share/p/$clean/saved")
        } catch (_: ApiError) {
            // не засчиталось — не страшно
        }
    }

    /** Тело ответа; ошибка сервера или сети — `null` (отмена корутины пролетает мимо). */
    private suspend fun fetch(path: String, query: List<Pair<String, String>>): String? = try {
        client.data("GET", path, query).decodeToString()
    } catch (_: ApiError) {
        null
    }

    companion object {
        /** Сколько живёт кэш таблицы и плейлистов. */
        const val FRESH_FOR_MS = 60_000L

        private const val PLAYLISTS_LIMIT = 12
    }
}

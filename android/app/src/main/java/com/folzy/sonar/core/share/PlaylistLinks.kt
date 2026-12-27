package com.folzy.sonar.core.share

import android.content.SharedPreferences
import com.folzy.sonar.core.account.AccountStore
import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.SonarPlaylist
import com.folzy.sonar.core.storage.rowLimit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Тот же состав и порядок, что у list-share.ts и ListShare.swift. На экран и в POST идёт один снимок. */
internal data class PublicPlaylist(val source: String, val snapshot: SharedSnapshot) {
    fun body(publish: Boolean): JsonObject = buildJsonObject {
        put("source", source)
        put(if (publish) "publish" else "update", true)
        put("kind", snapshot.kind)
        put("name", snapshot.name)
        snapshot.total?.let { put("total", it) }
        put("tracks", buildJsonArray {
            for (row in snapshot.tracks) add(buildJsonObject {
                put("ref", row.ref)
                put("title", row.title)
                put("artist", row.artist)
                row.durationMs?.let { put("duration_ms", it) }
                row.coverUrl?.let { put("cover_url", it) }
            })
        })
    }

    companion object {
        private val idPattern = Regex("[A-Za-z0-9:_-]{1,77}")
        fun source(list: SonarPlaylist): String? =
            if (list.owner == null && !list.isCollab && idPattern.matches(list.id)) "pl:${list.id}" else null

        fun preview(list: SonarPlaylist, limited: Boolean): PublicPlaylist? {
            val source = source(list) ?: return null
            val title = ShareLinkCodec.clip(list.name).ifEmpty { return null }
            val seen = HashSet<String>()
            val rows = ArrayList<SharedItem>()
            val limit = list.rowLimit(limited) ?: list.tracks.size
            for (track in list.tracks.asSequence().take(limit)) {
                val ref = SharedList.shareRef(track.ref) ?: continue
                val name = ShareLinkCodec.clip(track.title)
                if (name.isEmpty() || !seen.add(ref) || rows.size >= SharedList.TRACKS_MAX) continue
                rows += SharedItem(ref, name, ShareLinkCodec.clip(track.artist),
                    track.durationMs.takeIf { it in 1 until 6 * 3600 * 1000 },
                    track.coverUrl?.takeIf(ShareLinkCodec::validCover))
            }
            if (rows.isEmpty()) return null
            return PublicPlaylist(source, SharedSnapshot("playlist", title, rows, total = seen.size.takeIf { it > rows.size }))
        }
    }
}

internal data class ShareOwner(val base: String, val user: String, val epoch: Long) {
    val key get() = "${base.length}:$base$user"
}

/** Запоминаем только подтверждённые здесь публикации. Поиск ссылки на другом устройстве не включает рассылку. */
internal class PlaylistLinks(
    val owner: () -> ShareOwner?,
    private val current: (String) -> SonarPlaylist?,
    private val limited: () -> Boolean,
    private val read: (String) -> Map<String, String>,
    private val save: (ShareOwner, Map<String, String>) -> Unit,
    private val send: suspend (ShareOwner, String, String, JsonObject?) -> JsonObject,
) {
    private val writes = Mutex()
    private val changed = MutableStateFlow(0L)
    private val sent = mutableMapOf<String, PublicPlaylist>()
    private var lastOwner: ShareOwner? = null

    private fun requireOwner(expected: ShareOwner) {
        if (owner() != expected) throw CancellationException("Сессия сменилась")
    }

    private fun list(expected: ShareOwner, id: String): SonarPlaylist {
        requireOwner(expected)
        return current(id)?.takeIf { PublicPlaylist.source(it) != null } ?: throw ApiError.badResponse
    }

    private fun select(expected: ShareOwner) {
        if (lastOwner != expected) {
            sent.clear()
            lastOwner = expected
        }
    }

    private fun remember(expected: ShareOwner, id: String, code: String?, value: PublicPlaylist? = null) {
        requireOwner(expected)
        select(expected)
        val links = read(expected.key)
        if (value == null) sent.remove(id) else sent[id] = value
        if (links[id] == code) return
        save(expected, if (code != null) links + (id to code) else links - id)
        changed.value++
    }

    private suspend fun active(expected: ShareOwner, source: String): String? {
        requireOwner(expected)
        val result = send(expected, "POST", "share/p/lookup", buildJsonObject { put("source", source) })
        requireOwner(expected)
        if (result["code"] == JsonNull) return null
        return result["code"]?.string?.takeIf(ShareLinkCodec::validCode) ?: throw ApiError.badResponse
    }

    suspend fun lookup(expected: ShareOwner, id: String): String? = writes.withLock {
        val code = active(expected, PublicPlaylist.source(list(expected, id)) ?: throw ApiError.badResponse)
        if (read(expected.key)[id] != code) remember(expected, id, null)
        code
    }

    suspend fun publish(expected: ShareOwner, id: String, shown: PublicPlaylist): String = writes.withLock {
        if (PublicPlaylist.preview(list(expected, id), limited()) != shown) throw ApiError.badResponse
        val response = send(expected, "POST", "share", shown.body(publish = true))
        val code = response["code"]?.string?.takeIf(ShareLinkCodec::validCode) ?: throw ApiError.badResponse
        remember(expected, id, code, shown)
        code
    }

    suspend fun revoke(expected: ShareOwner, id: String, code: String) = writes.withLock {
        list(expected, id)
        if (!ShareLinkCodec.validCode(code)) throw ApiError.badResponse
        val result = send(expected, "DELETE", "share/p/$code", null)
        if (result["ok"] != JsonPrimitive(true)) throw ApiError.badResponse
        remember(expected, id, null)
    }

    internal suspend fun refresh() {
        val expected = owner() ?: return
        writes.withLock { select(expected) }
        for ((id, code) in read(expected.key)) {
            try {
                writes.withLock {
                    requireOwner(expected)
                    if (read(expected.key)[id] != code) return@withLock
                    val pl = current(id)
                    if (pl == null || PublicPlaylist.source(pl) == null) {
                        remember(expected, id, null)
                        return@withLock
                    }
                    val latest = PublicPlaylist.preview(pl, limited()) ?: return@withLock
                    if (sent[id] == latest) return@withLock
                    // Отзыв или повторная публикация на другом устройстве. Не шлём данные по старой привязке.
                    if (active(expected, latest.source) != code) {
                        remember(expected, id, null)
                        return@withLock
                    }
                    if (current(id) != pl || PublicPlaylist.preview(pl, limited()) != latest) return@withLock
                    val result = send(expected, "POST", "share", latest.body(publish = false))
                    requireOwner(expected)
                    if (result["code"]?.string == code) sent[id] = latest
                }
            } catch (_: ApiError) {
                // Повторить при следующем изменении списка или возврате сети.
            }
        }
    }

    suspend fun observe(store: PlaylistStore, account: AccountStore) {
        val availability = combine(account.ownerGeneration, account.state, account.reachable, OfflineFlag.state, FreeTestMode.owner) {
            _, _, _, offline, _ -> !offline && owner() != null
        }
        combine(availability, store.playlists, changed) { online, _, _ -> online }.collectLatest { online ->
            if (online) {
                delay(3_000)
                refresh()
            } else if (!account.signedIn) {
                writes.withLock { sent.clear(); lastOwner = null }
            }
        }
    }

    companion object {
        fun create(api: ApiClient, store: PlaylistStore, account: AccountStore, prefs: SharedPreferences): PlaylistLinks {
            fun identity(): ShareOwner? {
                if (OfflineFlag.isOn) return null
                val base = api.currentBase() ?: return null
                val generation = account.ownerGeneration.value
                val user = account.user?.id ?: return null
                return ShareOwner(base, user, generation)
            }
            return PlaylistLinks(::identity, store::playlist, { store.limited() },
                read = { key ->
                    prefs.getStringSet(key, emptySet()).orEmpty().associate { it.substringBefore('=') to it.substringAfter('=') }
                },
                save = { owner, links ->
                    account.withCurrentOwner(owner.epoch) {
                        prefs.edit().putStringSet(owner.key, links.map { (id, code) -> "$id=$code" }.toSet()).apply()
                    } ?: throw CancellationException("Сессия сменилась")
                },
            ) { expected, method, path, body ->
                val session = account.sessionForOwner(expected.epoch, expected.user)
                if (session == null || identity() != expected) throw CancellationException("Сессия сменилась")
                api.sendForSession(method, path, JsonObject.serializer(), session, body)
            }
        }
    }
}

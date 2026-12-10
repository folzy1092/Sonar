package com.folzy.sonar.core.sync

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import kotlinx.serialization.Serializable

// Куда отправлять синк — порт `SyncTransport` и `HTTPSyncTransport` из `ios/Sonar/Core/Sync/SyncEngine.swift`
// (на ПК — `Transport` и `Http` в `windows/src-tauri/src/sync.rs`). **Пути, параметры, порции и правила страниц менять во
// всех местах: iOS (ios/Sonar/Core/Sync), Windows (windows/src-tauri/src/sync.rs), Android.** Протокол — docs/API.md §6.
// Сеть — только через `ApiClient` (он на `Http.client`, сторож офлайна первым в цепочке).

/** Куда отправлять: сервер по HTTP ([HttpSyncTransport]) или в памяти (`MemorySyncServer` в тестах). */
interface SyncTransport {
    suspend fun push(ops: List<SyncOp>): SyncPushReply

    /**
     * `allowMassDelete` — человек явно велел «правда — телефон»: серверу можно принять массовое удаление
     * (`"allow_mass_delete": true` в теле `POST /sync/push`). Сторона, которая поля не знает, шлёт как обычный `push`.
     */
    suspend fun push(ops: List<SyncOp>, allowMassDelete: Boolean): SyncPushReply = push(ops)

    suspend fun pull(since: Long): SyncPullReply

    suspend fun plays(plays: List<PlayUpload>): Int

    /** С кем обмен — метка журнала (`SyncTarget.tag`): сменилась сторона — курсоры с нуля. Сервер — `"server"`, ПК по Wi‑Fi — `"lan:<id>"`. */
    val target: String get() = "server"

    /** Обмен закончен: связь, открытая на него, закрывается. Сервер по HTTP держать нечего. */
    fun close() {}

    /** Ошибка такого рода повторится при каждом круге (ПК отвязал телефон) — цикл синка стоит остановить. */
    fun endsSyncing(error: Exception): Boolean = false

    /** Шлёт ли эта сторона прослушивания. ПК по Wi‑Fi — нет: их телефон отдаёт серверу сам. */
    val sendsPlays: Boolean get() = true

    /** Всё живое на стороне разом (`GET /sync/snapshot`) — для «Отправить / Получить». Умеет только сервер. */
    suspend fun snapshot(): SyncPullReply = throw SyncError.SnapshotUnsupported

    /** Одна страница снимка с `rev > after` (`GET /sync/snapshot?after=`). Сторона без страниц отдаёт снимок одной страницей. */
    suspend fun snapshotPage(after: Long): SnapshotPage {
        val all = snapshot()
        return SnapshotPage(rev = all.rev, changes = all.changes, next = all.rev, more = false)
    }

    /**
     * Кусок тела крупного значения по заглушке `$blob` (`GET /sync/blob/<sha>`, `Range: bytes=a-b`); `null` — всё тело.
     * Диапазон включительно, как в заголовке: `0..12287` — первые 12 КБ. Нет на стороне — `SnapshotUnsupported`; на сервере
     * нет тела — 404 ([ApiError]). Куски собирает и повторяет движок.
     */
    suspend fun blobPart(sha: String, range: IntRange?): ByteArray = throw SyncError.SnapshotUnsupported
}

/** Сервер Sonar по HTTP (API.md §6). */
class HttpSyncTransport(private val client: ApiClient) : SyncTransport {
    @Serializable
    private class PlaysBody(val plays: List<PlayUpload>)

    @Serializable
    private class PlaysAccepted(val accepted: Int)

    override suspend fun push(ops: List<SyncOp>): SyncPushReply = push(ops, allowMassDelete = false)

    override suspend fun push(ops: List<SyncOp>, allowMassDelete: Boolean): SyncPushReply {
        val body = SyncPushBody(ops, allowMassDelete = if (allowMassDelete) true else null)
        return client.send("POST", "sync/push", SyncPushReply.serializer(), body = ApiClient.encode(SyncPushBody.serializer(), body))
    }

    /**
     * Страницы `GET /sync/pull`: сервер отдаёт до [PULL_BYTES] (старый — до ~1 МБ), `more` — просить ещё с `rev`. Страница
     * посередине не пришла — уже полученное не выбрасываем (как ПК `sync.rs`): курсор сдвинется на полученное, остальное — в
     * следующий обмен. Первая же страница не пришла — это ошибка обмена.
     */
    override suspend fun pull(since: Long): SyncPullReply {
        var rev = since
        val changes = mutableListOf<SyncChange>()
        repeat(MAX_PAGES) {
            val page = try {
                // blobs=1: картинки профиля приходят заглушкой, тело — отдельно (`blobPart`)
                client.send(
                    "GET",
                    "sync/pull",
                    SyncPullPage.serializer(),
                    query = listOf("since" to rev.toString(), "max_bytes" to PULL_BYTES.toString(), "blobs" to "1"),
                )
            } catch (error: ApiError) {
                if (changes.isEmpty()) throw error
                return SyncPullReply(rev, changes)
            }
            changes += page.changes
            rev = maxOf(rev, page.rev)
            if (page.more != true) return SyncPullReply(rev, changes)
        }
        return SyncPullReply(rev, changes)
    }

    override suspend fun plays(plays: List<PlayUpload>): Int {
        val body = ApiClient.encode(PlaysBody.serializer(), PlaysBody(plays))
        return client.send("POST", "plays", PlaysAccepted.serializer(), body = body).accepted
    }

    override suspend fun snapshotPage(after: Long): SnapshotPage {
        val body = client.send(
            "GET",
            "sync/snapshot",
            SyncSnapshotBody.serializer(),
            query = listOf("after" to after.toString(), "max_bytes" to PULL_BYTES.toString(), "blobs" to "1"),
        )
        return body.toPage(after)
    }

    /** Снимок целиком (для «Отправить»): те же страницы, собранные подряд. */
    override suspend fun snapshot(): SyncPullReply {
        var rev = 0L
        var after = 0L
        val changes = mutableListOf<SyncChange>()
        while (true) {
            val page = snapshotPage(after)
            changes += page.changes
            rev = maxOf(rev, page.rev)
            if (!page.more) break
            if (page.next <= after) throw SyncError.BadPaging
            after = page.next
        }
        return SyncPullReply(rev, changes)
    }

    override suspend fun blobPart(sha: String, range: IntRange?): ByteArray {
        // sha приходит из ответа сервера и идёт в путь: слэш или точки увели бы запрос на другой адрес
        if (!isSafeBlobName(sha)) throw ApiError.badResponse
        val headers = range?.let { mapOf("Range" to "bytes=${it.first}-${it.last}") } ?: emptyMap()
        return client.data("GET", "sync/blob/$sha", headers = headers)
    }

    companion object {
        /** Сколько страниц забрать за один обмен; остальное — в следующий (курсор уже сдвинут). */
        const val MAX_PAGES = 200

        /**
         * Порция pull — как у ПК (`sync.rs` `PULL_BYTES`): после gzip сервера влезает в ~16 КБ, после которых российские сети
         * рвут соединение с зарубежным хостингом (2026-12). Старый сервер параметр не знает и отдаёт до 1 МБ.
         */
        const val PULL_BYTES = 32 * 1024
    }
}

private val SAFE_BLOB_NAME = Regex("[A-Za-z0-9_-]{1,128}")

/** Имя тела крупного значения (sha256 в hex) годится для пути и имени файла: только буквы, цифры, `_`, `-`. */
internal fun isSafeBlobName(sha: String): Boolean = SAFE_BLOB_NAME.matches(sha)

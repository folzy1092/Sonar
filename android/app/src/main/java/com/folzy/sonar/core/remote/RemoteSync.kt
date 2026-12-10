package com.folzy.sonar.core.remote

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.sync.SyncChange
import com.folzy.sonar.core.sync.SyncOp
import com.folzy.sonar.core.sync.SyncPullReply
import com.folzy.sonar.core.sync.SyncPushReply
import java.util.Base64
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

// Синк с ПК по Wi‑Fi без входа в аккаунт Sonar (docs/API.md «Пульт» → «Синк по Wi‑Fi») и перенос скачанного. ПК отвечает как
// сервер §6, но по связи пульта: `sync_push` / `sync_pull` и ответ тем же типом с `re`. Здесь — чистая часть: сообщения, выбор
// стороны, какой ПК помним, тексты ошибок. Связь — `LANSyncTransport`. Порт `ios/Sonar/Core/Remote/RemoteSync.swift`;
// **менять во всех местах: ПК (windows/src-tauri/src/remote), iPhone, Android.**

object RemoteSync {
    /** Ответ `sync_pull` ПК режет по ~512 КБ; берём с запасом, но не больше `MAX_SYNC_MESSAGE` ПК. */
    const val MAX_MESSAGE = 1024 * 1024

    /** Защита от бесконечного `more`: столько страниц `sync_pull` за один обмен. */
    const val MAX_PAGES = 200

    // MARK: - Телефон → ПК

    fun push(ops: List<SyncOp>, id: String): String = RemoteProtocol.encode(
        "sync_push",
        id,
        buildJsonObject { put("ops", SonarJson.encodeToJsonElement(ListSerializer(SyncOp.serializer()), ops)) },
    )

    fun pull(since: Long, id: String): String = RemoteProtocol.encode("sync_pull", id, buildJsonObject { put("since", since) })

    /** Что скачано на ПК, с номера `from` (перенос скачанного, `PCFileTransfer`). */
    fun fileList(from: Int, id: String): String = RemoteProtocol.encode("file_list", id, buildJsonObject { put("from", from) })

    /** Кусок файла с байта `offset`. */
    fun fileGet(ref: String, offset: Long, id: String): String =
        RemoteProtocol.encode("file_get", id, buildJsonObject { put("ref", ref); put("offset", offset) })

    /**
     * `sync_pull` страницами: пока ПК отвечает `more`, просим дальше с нового `rev`; всё складываем в один ответ, как у сервера.
     * ПК, который не двигает `rev`, не держит нас в цикле.
     */
    suspend fun pullAll(since: Long, page: suspend (Long) -> Pair<SyncPullReply, Boolean>): SyncPullReply {
        var rev = since
        val changes = mutableListOf<SyncChange>()
        repeat(MAX_PAGES) {
            val (reply, more) = page(rev)
            changes += reply.changes
            val moved = reply.rev > rev
            rev = maxOf(rev, reply.rev)
            if (!more || !moved) return SyncPullReply(rev, changes)
        }
        return SyncPullReply(rev, changes)
    }

    // MARK: - ПК → телефон

    sealed interface Reply {
        data class Pushed(val reply: SyncPushReply) : Reply

        /** [more] — ПК отдал не всё (предел по размеру), просим ещё с нового `rev`. */
        data class Pulled(val reply: SyncPullReply, val more: Boolean) : Reply

        /** Страница скачанного на ПК; [next] — с какого номера просить дальше (`null` — всё). */
        data class FileList(val files: List<PCFile>, val next: Int?) : Reply

        data class FileChunk(val chunk: PCFileChunk) : Reply

        data class Error(val code: String) : Reply

        /** `welcome`, `state`, `pong`… — их разбирает `RemoteProtocol.decode`. */
        data class Other(val type: String) : Reply
    }

    class Decoded(val re: String?, val reply: Reply)

    /** Ответ ПК → `(re, что пришло)`; не JSON / другая версия / битое тело — [RemoteDecodeError]. */
    fun decode(text: String): Decoded {
        val envelope = RemoteProtocol.envelope(text)
        val body = envelope.body
        val reply = try {
            when (envelope.type) {
                "sync_push" -> Reply.Pushed(SonarJson.decodeFromJsonElement(SyncPushReply.serializer(), body))
                "sync_pull" -> pulled(body)
                "file_list" -> fileList(body)
                "file_chunk" -> Reply.FileChunk(chunk(body))
                "error" -> Reply.Error((body["code"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "unknown")
                else -> Reply.Other(envelope.type.take(32))
            }
        } catch (error: RemoteDecodeError) {
            throw error
        } catch (error: Exception) {
            throw RemoteDecodeError.BadBody(envelope.type)
        }
        return Decoded(envelope.re, reply)
    }

    private fun pulled(body: JsonObject): Reply.Pulled {
        val rev = (body["rev"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: throw RemoteDecodeError.BadBody("sync_pull")
        val changes = SonarJson.decodeFromJsonElement(ListSerializer(SyncChange.serializer()), body["changes"] ?: JsonArray(emptyList()))
        return Reply.Pulled(SyncPullReply(rev, changes), more = body.bool("more") ?: false)
    }

    private fun fileList(body: JsonObject): Reply.FileList {
        val files = SonarJson.decodeFromJsonElement(ListSerializer(PCFile.serializer()), body["files"] ?: JsonArray(emptyList()))
        val next = (body["next"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.toInt()
        return Reply.FileList(files, next)
    }

    private fun chunk(body: JsonObject): PCFileChunk {
        fun long(key: String) = (body[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: throw RemoteDecodeError.BadBody("file_chunk")
        fun text(key: String) = (body[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw RemoteDecodeError.BadBody("file_chunk")
        val data = runCatching { Base64.getDecoder().decode(text("data")) }.getOrNull() ?: throw RemoteDecodeError.BadBody("file_chunk")
        return PCFileChunk(
            ref = text("ref"),
            offset = long("offset"),
            size = long("size"),
            mime = text("mime"),
            data = data,
            done = body.bool("done") ?: throw RemoteDecodeError.BadBody("file_chunk"),
            stamp = (body["stamp"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull,
        )
    }
}

/** Файл из скачанного на ПК (`file_list`). [stamp] — время изменения на ПК (мс): вместе с [size] — отпечаток версии файла. */
@kotlinx.serialization.Serializable
data class PCFile(val ref: String, val size: Long, val mime: String, val track: Track, val stamp: Long? = null)

/** Кусок файла (`file_chunk`): [data] — уже расшифрованный из base64, [done] — последний кусок. */
class PCFileChunk(
    val ref: String,
    val offset: Long,
    val size: Long,
    val mime: String,
    val data: ByteArray,
    val done: Boolean,
    val stamp: Long? = null,
)

// MARK: - С кем синкаться

/** Куда идёт синк: сервер Sonar главнее; без него — ПК, к которому телефон привязан пультом; иначе никуда. */
sealed interface SyncTarget {
    data object Server : SyncTarget

    data class Lan(val pcId: String) : SyncTarget

    data object None : SyncTarget

    /** Метка в журнале (`SyncTransport.target`): сменилась — курсоры обнуляются (как `sync_target` на ПК). */
    val tag: String?
        get() = when (this) {
            Server -> "server"
            is Lan -> "lan:$pcId"
            None -> null
        }

    companion object {
        /**
         * [offline] — офлайн-режим: ни сервера, ни ПК. Связь с ПК идёт мимо сторожа `OfflineGuard` (она не по HTTP через `Http.client`),
         * поэтому офлайн проверяем здесь сами — как `SyncTarget.choose` на iPhone.
         */
        fun choose(serverReady: Boolean, offline: Boolean, pc: RemoteSyncPC?, hasKey: (String) -> Boolean): SyncTarget {
            if (offline) return None
            if (serverReady) return Server
            if (pc == null || !hasKey(pc.id)) return None
            return Lan(pc.id)
        }
    }
}

/** Ошибка синка по Wi‑Fi / переноса файлов; текст по-русски — [message] (экран переводит через `t()`). */
sealed class RemoteSyncError(message: String) : Exception(message) {
    data object NotFound : RemoteSyncError("ПК не найден в этой сети")

    data object Timeout : RemoteSyncError("ПК не ответил")

    data object Closed : RemoteSyncError("Связь с ПК оборвалась")

    data object BadReply : RemoteSyncError("ПК ответил непонятно — обнови Sonar на ПК")

    /** ПК отказал: [code] — из `error.code` (`not_paired`, `offline`, `server_sync`, `too_big`, `not_found`, `files_failed`…). */
    data class Refused(val code: String) : RemoteSyncError(refusedText(code))

    companion object {
        private fun refusedText(code: String): String = when (code) {
            "not_paired" -> "ПК не узнал этот телефон — привяжи его заново в «Где играть»"
            "offline" -> "На ПК включён офлайн-режим"
            "server_sync" -> "ПК синхронизируется с сервером Sonar"
            "too_big" -> "Слишком большая пачка изменений"
            "not_found" -> "Файла больше нет на ПК"
            "files_failed" -> "ПК не смог прочитать скачанное"
            else -> "ПК не принял синхронизацию"
        }
    }
}

package com.folzy.sonar.core.remote

import com.folzy.sonar.core.sync.SyncPullReply
import com.folzy.sonar.core.sync.SyncOp
import com.folzy.sonar.core.sync.SyncPushReply
import com.folzy.sonar.core.sync.SyncTransport
import com.folzy.sonar.core.sync.PlayUpload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

// Синк с ПК по Wi‑Fi, пока не вошли в аккаунт Sonar (и перенос скачанного — `PCFileTransfer`): отдельная короткая связь пульта
// (`RemoteConnection`) на один обмен. Находит ПК по id через `RemoteBrowser` (или берёт адрес, по которому уже подключён пульт),
// входит ключом пульта (`hello` → `welcome`) и шлёт `sync_push` / `sync_pull` (docs/API.md «Синк по Wi‑Fi»). Прослушивания не
// шлёт: телефон отдаёт их только серверу Sonar, иначе они попали бы туда дважды. После обмена — `close()` (его зовёт `SyncService`).
// Порт `ios/Sonar/Core/Remote/LANSyncTransport.swift`.
//
// Отмена: корутина, ждущая ответа, снимается сразу (и закрывает связь, а не оставляет её висеть до таймаута); `close()` с любого
// потока обрывает всё, что ждёт, ошибкой `Closed`. Офлайн-режим — не здесь: сторону выбирает `SyncTarget.choose`.

interface PCFileSource {
    suspend fun fileList(from: Int): PCFilePage

    suspend fun fileChunk(ref: String, offset: Long): PCFileChunk

    fun close()
}

class PCFilePage(val files: List<PCFile>, val next: Int?)

class LANSyncTransport(
    private val pcId: String,
    private val key: String,
    private val device: RemoteDevice,
    known: RemotePC?,
    private val connector: RemoteConnector,
    private val browserFactory: RemoteBrowserFactory,
    /** Ключ больше не подходит (`not_paired`) — забыть его и «ПК для синка»; зовёт `endsSyncing`. */
    private val onUnpaired: () -> Unit = {},
    private val findTimeoutMs: Long = FIND_TIMEOUT_MS,
    private val replyTimeoutMs: Long = REPLY_TIMEOUT_MS,
) : SyncTransport, PCFileSource {
    /** ПК, к которому пульт уже подключён: искать его в сети не нужно. */
    private val known: RemotePC? = known?.takeIf { it.id == pcId }

    private val lock = Any()
    private val opening = Mutex()
    private var connection: RemoteConnection? = null
    private var browser: RemoteBrowser? = null
    private var finding: CompletableDeferred<RemotePC>? = null
    private val pending = HashMap<String, CompletableDeferred<RemoteSync.Reply>>()
    private var helloId = ""
    private var loggedIn = false
    private var nextId = 0

    override val target: String get() = "lan:$pcId"

    override val sendsPlays: Boolean get() = false

    override suspend fun plays(plays: List<PlayUpload>): Int = 0

    override suspend fun push(ops: List<SyncOp>): SyncPushReply {
        val reply = request { RemoteSync.push(ops, it) }
        return (reply as? RemoteSync.Reply.Pushed)?.reply ?: throw RemoteSyncError.BadReply
    }

    override suspend fun pull(since: Long): SyncPullReply = RemoteSync.pullAll(since) { from ->
        val reply = request { RemoteSync.pull(from, it) } as? RemoteSync.Reply.Pulled ?: throw RemoteSyncError.BadReply
        reply.reply to reply.more
    }

    /** Страница скачанного на ПК (перенос файлов, docs/API.md «Перенос скачанного»). */
    override suspend fun fileList(from: Int): PCFilePage {
        val reply = request { RemoteSync.fileList(from, it) } as? RemoteSync.Reply.FileList ?: throw RemoteSyncError.BadReply
        return PCFilePage(reply.files, reply.next)
    }

    /** Кусок файла с байта [offset]. */
    override suspend fun fileChunk(ref: String, offset: Long): PCFileChunk {
        val reply = request { RemoteSync.fileGet(ref, offset, it) } as? RemoteSync.Reply.FileChunk ?: throw RemoteSyncError.BadReply
        return reply.chunk
    }

    override fun endsSyncing(error: Exception): Boolean {
        if (error != RemoteSyncError.Refused("not_paired")) return false
        onUnpaired()
        return true
    }

    /** Закрыть связь; всё, что ещё ждёт ответа, — ошибкой. Можно звать с любого потока и повторно. */
    override fun close() {
        val (old, waiting, finder) = synchronized(lock) {
            val snapshot = Triple(connection, pending.values.toList(), finding)
            connection = null
            loggedIn = false
            pending.clear()
            finding = null
            snapshot
        }
        finder?.completeExceptionally(RemoteSyncError.Closed)
        old?.cancel()
        waiting.forEach { it.completeExceptionally(RemoteSyncError.Closed) }
    }

    // MARK: - Вход

    private suspend fun open() {
        opening.withLock {
            if (synchronized(lock) { loggedIn && connection != null }) return
            val pc = locate()
            val hello = CompletableDeferred<RemoteSync.Reply>()
            val created = connector.create(pc, RemoteSync.MAX_MESSAGE, ::handle)
            synchronized(lock) {
                connection = created
                helloId = makeId()
                pending[helloId] = hello
            }
            created.start()
            try {
                await(hello, helloId)
            } catch (error: Throwable) {
                // вход не удался (отказ, тишина, отмена): связь с ПК не держим, следующий запрос откроет новую
                synchronized(lock) { if (connection === created) connection = null }
                created.cancel()
                throw error
            }
            synchronized(lock) { loggedIn = true }
        }
    }

    private suspend fun locate(): RemotePC {
        known?.let { return it }
        val found = CompletableDeferred<RemotePC>()
        val search = browserFactory.create()
        synchronized(lock) {
            browser = search
            finding = found
        }
        try {
            search.start(
                onChange = { list -> list.firstOrNull { it.id == pcId }?.let(found::complete) },
                onFail = { found.completeExceptionally(RemoteSyncError.NotFound) },
            )
            return withTimeoutOrNull(findTimeoutMs) { found.await() } ?: throw RemoteSyncError.NotFound
        } finally {
            search.stop()
            synchronized(lock) {
                browser = null
                finding = null
            }
        }
    }

    // MARK: - Запросы

    private suspend fun request(make: (String) -> String): RemoteSync.Reply {
        try {
            open()
            val (connection, deferred, id) = synchronized(lock) {
                val current = connection
                if (!loggedIn || current == null) throw RemoteSyncError.Closed
                val id = makeId()
                val waiting = CompletableDeferred<RemoteSync.Reply>()
                pending[id] = waiting
                Triple(current, waiting, id)
            }
            connection.send(make(id))
            return await(deferred, id)
        } catch (cancel: CancellationException) {
            close() // ответ уже никому не нужен — связь не держим
            throw cancel
        }
    }

    private suspend fun await(deferred: CompletableDeferred<RemoteSync.Reply>, id: String): RemoteSync.Reply {
        try {
            return withTimeoutOrNull(replyTimeoutMs) { deferred.await() } ?: throw RemoteSyncError.Timeout
        } finally {
            synchronized(lock) { pending.remove(id) }
        }
    }

    private fun resolve(id: String, result: Result<RemoteSync.Reply>) {
        val waiting = synchronized(lock) { pending.remove(id) } ?: return
        result.fold({ waiting.complete(it) }, { waiting.completeExceptionally(it) })
    }

    private fun failAll(error: Throwable) {
        val waiting = synchronized(lock) { pending.values.toList().also { pending.clear() } }
        waiting.forEach { it.completeExceptionally(error) }
    }

    private fun makeId(): String = "s${++nextId}"

    // MARK: - Связь

    private fun handle(event: RemoteEvent) {
        when (event) {
            RemoteEvent.Ready -> {
                val (current, id) = synchronized(lock) { connection to helloId }
                current?.send(RemoteOutgoing.Hello(device, key).encoded(id))
            }
            is RemoteEvent.Message -> received(event.text)
            is RemoteEvent.Closed -> {
                synchronized(lock) {
                    connection = null
                    loggedIn = false
                }
                failAll(RemoteSyncError.Closed)
            }
        }
    }

    private fun received(text: String) {
        val decoded = try {
            RemoteSync.decode(text)
        } catch (_: RemoteDecodeError) {
            return
        }
        val reply = decoded.reply
        val hello = synchronized(lock) { helloId }
        when {
            reply is RemoteSync.Reply.Other && reply.type == "welcome" -> {
                val welcome = runCatching { RemoteProtocol.decode(text).message }.getOrNull() as? RemoteIncoming.Welcome
                if (welcome?.pc?.id == pcId) resolve(hello, Result.success(reply)) else resolve(hello, Result.failure(RemoteSyncError.Refused("wrong_pc")))
            }
            reply is RemoteSync.Reply.Other && reply.type == "bye" -> {
                val unpaired = (runCatching { RemoteProtocol.decode(text).message }.getOrNull() as? RemoteIncoming.Bye)?.reason == "unpaired"
                failAll(if (unpaired) RemoteSyncError.Refused("not_paired") else RemoteSyncError.Closed)
            }
            // `state` приходит сразу после входа, `pong` — на чужой ping: синку не нужны
            reply is RemoteSync.Reply.Other -> Unit
            reply is RemoteSync.Reply.Error -> {
                val re = decoded.re
                val refused = RemoteSyncError.Refused(reply.code)
                when {
                    re == null -> failAll(refused) // ошибка не на наш запрос — отказ всей связи
                    synchronized(lock) { pending.containsKey(re) } -> resolve(re, Result.failure(refused))
                    // иначе ответ на запрос, который уже не ждут (таймаут): остальные запросы не трогаем
                }
            }
            else -> decoded.re?.let { resolve(it, Result.success(reply)) }
        }
    }

    companion object {
        const val FIND_TIMEOUT_MS = 6_000L
        const val REPLY_TIMEOUT_MS = 20_000L
    }
}

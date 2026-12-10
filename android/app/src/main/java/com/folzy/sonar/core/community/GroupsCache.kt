package com.folzy.sonar.core.community

import com.folzy.sonar.core.model.SonarJson
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable

// Последний удачный ответ `GET /groups` на диске, по аккаунту — порт iPhone `ios/Sonar/Core/Community/GroupsCache.swift`.
// Сервер не ответил (мобильная сеть, 5xx, таймаут, офлайн-режим) — «Сообщество» показывает чаты и последние сообщения
// отсюда с пометкой «нет связи», а не пустой список. Хранится сырой JSON сервера: тот же [GroupsCore.parse] читает и свежий
// ответ, и кэш, поэтому второго формата нет. Файл — `filesDir/groups-cache.json` (как прочие данные приложения, а не
// `cacheDir`: система не должна стирать его при нехватке места, иначе офлайн-вид пропадёт). Выход из аккаунта —
// [GroupsCache.clear]. **Менять во всех местах: iPhone, Android** (тесты `GroupsCacheTest` / `GroupsCacheTests`).

@Serializable
data class GroupsCacheFile(
    /** Ник, чей ответ сохранён: у другого аккаунта чужие чаты не показываем. */
    val owner: String,
    /** Когда сохранено (мс Unix). */
    val savedAt: Long,
    /** Тело ответа сервера как есть. */
    val payload: String,
)

class GroupsCache(private val file: File) {
    /** Что показываем после попытки загрузки. */
    class Pick(
        val payload: String,
        val state: GroupsState,
        /** Взято из кэша: сервер не ответил. */
        val stale: Boolean,
    )

    /** Тело ответа из файла кэша; `null` — файла нет, он битый, чужой аккаунт или внутри не список чатов. */
    fun read(owner: String): String? {
        val text = try {
            file.readText()
        } catch (_: IOException) {
            return null
        }
        return decode(text, owner)
    }

    /** Записать ответ: сначала во временный файл, потом подмена — оборванная запись не портит прежний кэш. Не вышло — молча. */
    fun write(owner: String, payload: String, now: Long) {
        val text = encode(owner, payload, now) ?: return
        try {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
            try {
                temp.writeText(text)
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                temp.delete()
                throw e
            }
        } catch (_: IOException) {
            // кэш необязателен: не записался — в офлайне чатов не будет, только и всего
        }
    }

    /** Выход из аккаунта: чужие чаты на диске не оставляем. */
    fun clear() {
        file.delete()
    }

    companion object {
        const val FILE_NAME = "groups-cache.json"

        fun encode(owner: String, payload: String, now: Long): String? {
            if (owner.isEmpty()) return null
            return SonarJson.encodeToString(GroupsCacheFile.serializer(), GroupsCacheFile(owner, now, payload))
        }

        /** Тело ответа из текста файла; `null` — битый, чужой аккаунт или внутри не список чатов. */
        fun decode(text: String, owner: String): String? {
            if (owner.isEmpty()) return null
            val file = try {
                SonarJson.decodeFromString(GroupsCacheFile.serializer(), text)
            } catch (_: SerializationException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (file.owner != owner || GroupsCore.parse(file.payload) == null) return null
            return file.payload
        }

        /** Свежий ответ главнее; не пришёл или не разобрался — кэш с пометкой `stale`; нет ничего — `null`. */
        fun resolve(fresh: String?, cached: String?): Pick? {
            fresh?.let { raw -> GroupsCore.parse(raw)?.let { return Pick(raw, it, stale = false) } }
            cached?.let { raw -> GroupsCore.parse(raw)?.let { return Pick(raw, it, stale = true) } }
            return null
        }
    }
}

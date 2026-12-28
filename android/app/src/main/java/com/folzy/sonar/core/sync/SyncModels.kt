package com.folzy.sonar.core.sync

import com.folzy.sonar.core.model.SonarJson
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.serializer

// Синхронизация (docs/API.md §6, SPEC §3.10) — порт `ios/Sonar/Core/Sync/SyncModels.swift` и Windows
// `windows/src-tauri/src/store/sync.rs` + `sync.rs`. Тот же формат операций и те же правила: `op_id`
// детерминирован, `value: null` — удалено (tombstone), своё неотправленное важнее пришедшего, настройки — «побеждает
// позднее» по `client_ts` (решает сервер). **Формат операций и `SyncPolicy` — общие для ПК, iPhone и Android: менять
// во всех местах сразу.** Значение строки — `JsonElement` (на iPhone `JSONValue`); `JsonNull` — удалено.
// Серверные `rev` — счётчик, на iPhone `Int` (64 бита), здесь `Long`.

/** Строка синка — (тип, ключ): `like` / `sc:1`, `setting` / `appearance.cover_theme`. */
@Serializable
data class SyncKey(val type: String, val key: String) : Comparable<SyncKey> {
    override fun compareTo(other: SyncKey): Int =
        compareValuesBy(this, other, SyncKey::type, SyncKey::key)
}

/** Операция `POST /sync/push`. `value == JsonNull` — удалено (tombstone). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class SyncOp(
    /** `<device_id>:<type>:<key>:<локальный rev>` — повтор после сбоя сети сервер не применит дважды. */
    @SerialName("op_id") val opId: String,
    val type: String,
    val key: String,
    /** `null` пишется явно: без поля сервер не поймёт, что строка удалена. */
    @EncodeDefault val value: JsonElement = JsonNull,
    @SerialName("client_ts") val clientTs: Long,
    /** Локальный rev строки — для сдвига `pushedRev`; на сервер не едет. */
    @Transient val rev: Long = 0,
)

/** Изменение из `GET /sync/pull`. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class SyncChange(
    val type: String,
    val key: String,
    @EncodeDefault val value: JsonElement = JsonNull,
    val rev: Long,
)

@Serializable
data class SyncPushReply(val applied: List<String>)

@Serializable
data class SyncPullReply(val rev: Long, val changes: List<SyncChange>)

/** Тело `POST /sync/push`; `allow_mass_delete` — только явное действие человека («Отправить на сервер»). */
@Serializable
data class SyncPushBody(
    val ops: List<SyncOp>,
    @SerialName("allow_mass_delete") val allowMassDelete: Boolean? = null,
)

/** Страница `GET /sync/pull`: `more` — есть ещё, просить с полученного `rev` (до 200 страниц за обмен). */
@Serializable
data class SyncPullPage(
    val rev: Long,
    val changes: List<SyncChange>,
    val more: Boolean? = null,
)

/** Страница `GET /sync/snapshot?after=&max_bytes=` как её отдаёт сервер: старый сервер не шлёт `next` и `more`. */
@Serializable
data class SyncSnapshotBody(
    val rev: Long,
    val changes: List<SyncChange>,
    val next: Long? = null,
    val more: Boolean? = null,
) {
    /** `next` нет в ответе — самый большой rev страницы, а пустая страница — `after`. */
    fun toPage(after: Long): SnapshotPage = SnapshotPage(
        rev = rev,
        changes = changes,
        next = next ?: changes.maxOfOrNull { it.rev } ?: after,
        more = more == true,
    )
}

/** Страница снимка: `next` — rev последней строки (подставить в `after`), `more` — есть ли ещё. */
data class SnapshotPage(
    val rev: Long,
    val changes: List<SyncChange>,
    val next: Long,
    val more: Boolean,
)

/** Прослушивание для `POST /plays`. */
@Serializable
data class PlayUpload(
    val ref: String,
    @SerialName("played_at") val playedAt: Long,
    @SerialName("listened_ms") val listenedMs: Int,
    val context: String? = null,
)

/** Что отправить: операции по возрастанию rev и до какого rev они покрывают всё. */
data class PushPlan(val ops: List<SyncOp>, val upto: Long)

/** Итог одного обмена. */
data class SyncReport(val pushed: Int = 0, val pulled: Int = 0, val plays: Int = 0)

/** Ошибки обмена (тексты — как на iPhone `SyncError`; в экран — через `t(message)`). */
sealed class SyncError(message: String) : Exception(message) {
    /** Сервер подтвердил не все операции — курсор не сдвигаем, повторим. */
    data class Partial(val applied: Int, val sent: Int) :
        SyncError("Сервер принял не все изменения ($applied из $sent)")

    /** «Отправить / Получить» целиком умеет только сервер, не ПК по Wi‑Fi. */
    object SnapshotUnsupported :
        SyncError("Отправить или получить всё целиком можно только с сервером Sonar")

    /** Страница снимка говорит «есть ещё», а курсор не сдвинулся — иначе зациклимся. */
    object BadPaging : SyncError("Сервер отдал снимок страницами неверно")
}

/**
 * Какие настройки едут (SETTINGS.md, колонка sync): всё, кроме устройства — как `setting_syncs` на ПК
 * (`windows/src-tauri/src/store/sync.rs`) и `SyncPolicy` на iPhone. **Менять во всех местах сразу.**
 */
object SyncPolicy {
    val localSettings: Set<String> = setOf(
        "general.language",
        "general.offline",
        "audio.sc_via_yandex",
        "audio.output_device",
        "appearance.scale_window",
        "appearance.scale_fullscreen",
        "player.volume",
        "player.surface_material",
        "player.surface_opacity",
        "audio.eq",
        "player.speed_mode",
        "player.tempo",
        "player.pitch_linked",
        "player.pitch",
        "player.reverb",
        "audio.space",
        // наушники у телефона и ПК обычно разные — коррекция AutoEq своя (PACK_2 §2)
        "audio.headphones",
        "audio.headphones_on",
        "obs.token",
        "lyrics.view",
    ) + com.folzy.sonar.core.share.SettingsFileV2.retiredAudioKeys

    /**
     * `server.` и `account.` — адрес и флаг сервера на этом телефоне. `onboarding.` — первый запуск у каждого устройства
     * свой (ПК: `src-tauri/src/store/sync.rs` `LOCAL_PREFIXES`, iPhone: `SyncModels.swift`) — менять во всех местах.
     */
    val localPrefixes: List<String> = listOf("system.", "update.", "storage.", "sync.", "server.", "account.", "onboarding.")

    fun settingSyncs(key: String): Boolean =
        key !in localSettings && localPrefixes.none { key.startsWith(it) }
}

/** Из любого `@Serializable` (карточка трека в лайке) в значение строки; не получилось — `JsonNull`. */
inline fun <reified T> syncValueOf(value: T): JsonElement =
    runCatching { SonarJson.encodeToJsonElement(serializer<T>(), value) }.getOrDefault(JsonNull)

/** Значение строки как `T`; `JsonNull` и не тот вид — null. */
inline fun <reified T> JsonElement.decodeOrNull(): T? = decodeOrNull(serializer<T>())

fun <T> JsonElement.decodeOrNull(serializer: KSerializer<T>): T? {
    if (this is JsonNull) return null
    return runCatching { SonarJson.decodeFromJsonElement(serializer, this) }.getOrNull()
}

/** Целое из числа JSON (и дробного, как `int64` на iPhone); строка и прочее — null. */
val JsonElement.longValue: Long?
    get() {
        val primitive = this as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.longOrNull ?: primitive.doubleOrNull?.toLong()
    }

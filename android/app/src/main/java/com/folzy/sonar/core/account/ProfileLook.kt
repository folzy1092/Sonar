package com.folzy.sonar.core.account

import com.folzy.sonar.core.history.SnapshotFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.util.concurrent.Executor

// Общие настройки профиля телефона и ПК. Изображения хранятся в файле и едут синком как setting
// (`core/sync/ProfileLookSync.kt`). Картинка — data URL на сотни КБ, поэтому не `SharedPreferences`, а файл.
// **Цвета — как `PROFILE_COLORS` в `windows/src/lib/profile-look.ts` и `ProfileLook.colors` iPhone: менять во всех местах.**

object ProfileLookKey {
    const val BACKGROUND = "profile.background"
    const val COLOR = "profile.color"
    const val AVATAR = "profile.avatar"
    const val NAME = "profile.name"
    const val USERNAME = "profile.username"
    val all: Set<String> = setOf(BACKGROUND, COLOR, AVATAR, NAME, USERNAME)
}

/** Цвета профиля по id (ARGB без прозрачности). */
object ProfileLook {
    internal val colors: Map<String, Long> = mapOf(
        "red" to 0xFFFF5A5F, "orange" to 0xFFFF9F43, "yellow" to 0xFFFFD23F, "lime" to 0xFFA3E635, "green" to 0xFF2ECC71,
        "teal" to 0xFF22D3C5, "blue" to 0xFF4C8DFF, "violet" to 0xFF8B5CF6, "pink" to 0xFFF472B6, "white" to 0xFFF4F4F5,
    )

    /** ARGB по id; пусто или неизвестное — null (берётся цвет темы). */
    fun argb(id: String?): Long? = id?.let { colors[it] }

    /** Байты картинки из `data:image/…;base64,…`; не data URL или битое — null. */
    fun imageBytes(dataUrl: String?): ByteArray? {
        if (dataUrl.isNullOrEmpty() || dataUrl.length > 1_500_000 || !dataUrl.startsWith("data:")) return null
        val comma = dataUrl.indexOf(',')
        if (comma < 0 || !dataUrl.substring(0, comma).contains(";base64")) return null
        return runCatching { java.util.Base64.getMimeDecoder().decode(dataUrl.substring(comma + 1)) }.getOrNull()
    }
}

/** Строки оформления и имени профиля в формате ПК и iPhone. */
class ProfileLookStore(file: File, private val writer: Executor = SnapshotFile.defaultWriter) {
    private val storage = SnapshotFile(file, MapSerializer(String.serializer(), String.serializer()), writer)
    private val lock = Any()
    private val flow = MutableStateFlow<Map<String, String>>(emptyMap())
    private var loaded = false
    @Volatile var onChange: (() -> Unit)? = null

    /** Неполная правка не откатывает не связанные с ней изменения с другого устройства. */
    fun update(edits: Map<String, String>) {
        require(edits.keys.all { it in ProfileLookKey.all })
        synchronized(lock) {
            load()
            val next = flow.value + edits
            if (next == flow.value) return
            flow.value = next
            storage.write(next)
        }
        onChange?.invoke()
    }

    internal fun snapshot(): Map<String, String> = synchronized(lock) {
        load()
        flow.value
    }

    init {
        // чтение — на потоке записи: конструктор диск не трогает, а правка до конца чтения дочитывает файл сама
        writer.execute { synchronized(lock) { load() } }
    }

    val values: StateFlow<Map<String, String>> = flow.asStateFlow()

    private fun load() {
        if (loaded) return
        flow.value = storage.read().orEmpty().filterKeys { it in ProfileLookKey.all }
        loaded = true
    }

    /** Пришло с сервера (`null` — удалено). Не своя правка: синку об этом знать не надо. */
    fun applySynced(key: String, value: String?) {
        if (key !in ProfileLookKey.all) return
        synchronized(lock) {
            load()
            val next = if (value == null) flow.value - key else flow.value + (key to value)
            if (next != flow.value) {
                flow.value = next
                storage.write(next)
            }
        }
    }

    /** Выход из аккаунта: оформление — копия настроек аккаунта. */
    fun clear() {
        synchronized(lock) {
            load()
            if (flow.value.isNotEmpty()) {
                flow.value = emptyMap()
                storage.delete()
            }
        }
    }
}

package com.folzy.sonar.core.community

import java.text.Normalizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Public catalog wire format v1. The ID, not the name, identifies a snapshot. */
@Serializable
internal data class CommunityEqPreset(
    val id: String,
    val name: String,
    val gains: List<Double>,
    val version: Int,
    @SerialName("author_display_name") val author: String,
    @SerialName("is_mine") val mine: Boolean,
    @SerialName("created_at") val createdAt: Long,
) {
    fun snapshot(): CommunityEqSnapshot? = CommunityEqSnapshot(id, name, gains).takeIf { version == 1 && it.valid() }
}

@Serializable
internal data class CommunityEqPage(
    val items: List<CommunityEqPreset>,
    @SerialName("next_before") val nextBefore: String?,
)

@Serializable
internal data class CommunityEqPublish(val name: String, val gains: List<Double>) {
    companion object {
        fun create(name: String, gains: List<Double>): CommunityEqPublish? {
            val clean = CommunityEqRules.name(name) ?: return null
            return if (CommunityEqRules.gains(gains)) CommunityEqPublish(clean, gains.toList()) else null
        }
    }
}

/** Copying a publication does not keep a user identity or require the live catalog on restart. */
@Serializable
internal data class CommunityEqSnapshot(val id: String, val name: String, val gains: List<Double>) {
    fun valid(): Boolean = CommunityEqRules.id(id) && CommunityEqRules.name(name) == name && CommunityEqRules.gains(gains)
}

internal object CommunityEqRules {
    private val idPattern = Regex("[0-9a-f]{32}")
    private val bidi = setOf(0x061C, 0x200E, 0x200F, 0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x2066, 0x2067, 0x2068, 0x2069)

    fun id(id: String): Boolean = idPattern.matches(id)

    fun name(raw: String): String? {
        val nfc = Normalizer.normalize(raw.trim { it.isWhitespace() || it == '\u0085' }, Normalizer.Form.NFC)
        if (nfc.codePointCount(0, nfc.length) !in 1..24) return null
        if (nfc.codePoints().anyMatch { ch ->
                ch in bidi || when (Character.getType(ch)) {
                    Character.CONTROL.toInt(), Character.SURROGATE.toInt(),
                    Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt() -> true
                    else -> false
                }
            }) return null
        return nfc
    }

    fun gains(values: List<Double>): Boolean = values.size == 12 && values.all { it.isFinite() && it in -12.0..12.0 }
}

internal data class CommunityEqOwner(val server: String, val accountId: String, val generation: Long) {
    // Character count prevents multiple (server, id) pairs mapping to the same storage key.
    val shelfKey: String get() = "${server.length}:${server}$accountId"
}

/** Private account/installation shelf: no hooks to personal presets, syncing or playback. */
internal class CommunityEqShelf(
    private val read: (String) -> String?,
    private val write: (String, String) -> Unit,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()

    @Synchronized fun list(owner: CommunityEqOwner): List<CommunityEqSnapshot> {
        val raw = read(owner.shelfKey) ?: return emptyList()
        return try {
            json.decodeFromString<List<CommunityEqSnapshot>>(raw).filter { it.valid() }.distinctBy { it.id }
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    /** Keeps the first saved copy even if a stale server response presents the same ID again. */
    @Synchronized fun add(owner: CommunityEqOwner, snapshot: CommunityEqSnapshot): Boolean {
        if (!snapshot.valid()) return false
        val items = list(owner)
        if (items.any { it.id == snapshot.id }) return false
        write(owner.shelfKey, json.encodeToString(listOf(snapshot) + items))
        _revision.value += 1
        return true
    }
}

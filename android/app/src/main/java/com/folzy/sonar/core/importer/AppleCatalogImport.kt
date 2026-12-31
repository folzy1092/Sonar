package com.folzy.sonar.core.importer

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.CatalogBrand
import com.folzy.sonar.core.providers.CatalogLink
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val CATALOG_LOGIN = "Для импорта войди в аккаунт Sonar."
internal const val CATALOG_UNAVAILABLE = "Импорт этого каталога сейчас недоступен."
internal const val CATALOG_INVALID = "Каталог вернул некорректный список."
internal const val CATALOG_EXTERNAL = "Ссылка открывается в сервисе. Импорт и воспроизведение в Sonar недоступны."
internal const val CATALOG_GUIDE = "Открой Медиатеку → Перенести по ссылке."

@Serializable
internal data class CatalogEntry(
    val id: String, val title: String, val artist: String,
    @SerialName("duration_ms") val durationMs: Int,
    @SerialName("cover_url") val coverUrl: String? = null,
    // The provider page URL, if supplied, is never a stream or a playable ref.
)

@Serializable
internal data class CatalogResponse(
    val provider: String, val source: String, val album: Boolean, val title: String, val owner: String,
    @SerialName("cover_url") val coverUrl: String? = null, val total: Int, val complete: Boolean,
    val tracks: List<CatalogEntry>,
) {
    fun asSource(requested: CatalogLink): ImportSource {
        val canonical = CatalogLink.parse(source)
        val expected = if (requested.brand == CatalogBrand.Deezer) "deezer" else "apple"
        if (!requested.importable || provider != expected || canonical?.sourceRef != requested.sourceRef || album != (requested.kind == "album") ||
            title.isBlank() || total < tracks.size || tracks.size > 2000 || (complete && total != tracks.size)
        ) throw ServiceError(CATALOG_INVALID)
        val rows = tracks.map {
            if (!ID.matches(it.id) || it.title.isBlank() || it.durationMs < 0) throw ServiceError(CATALOG_INVALID)
            Track(ref = "catalog:$provider:${it.id}", title = it.title, artist = it.artist,
                durationMs = it.durationMs, coverUrl = safeArtwork(it.coverUrl), available = false)
        }
        // Rows are *only* matching input. Only independently found, playable refs can get saved.
        return ImportSource(ImportHead(null, album, title, owner, safeArtwork(coverUrl), total, requested.sourceRef,
            catalog = requested.brand, complete = complete), rows)
    }

    companion object {
        private val ID = Regex("[0-9]{1,24}")
        private val CDN = Regex("[a-zA-Z0-9-]+\\.mzstatic\\.com")
        private fun safeArtwork(raw: String?): String? {
            if (raw == null || raw.length > 2048) return null
            val uri = try { URI(raw) } catch (_: java.net.URISyntaxException) { return null }
            return raw.takeIf { uri.scheme == "https" && CDN.matches(uri.rawAuthority.orEmpty()) }
        }
    }
}

/** Fixed first-party route: no credentials are ever sent to the pasted URL. */
internal suspend fun importAppleCatalog(link: CatalogLink, api: ApiClient, tokenForOwner: () -> String?): ImportSource {
    if (!link.importable) throw ServiceError(CATALOG_EXTERNAL)
    if (OfflineFlag.isOn) throw ServiceError(ApiError.OFFLINE_HINT)
    val token = tokenForOwner() ?: throw ServiceError(CATALOG_LOGIN)
    val payload = try {
        api.sendForSession("POST", "catalog/import", CatalogResponse.serializer(), token,
            buildJsonObject { put("url", link.url) })
    } catch (e: ApiError) {
        throw ServiceError(when (e.code) {
            "auth_required", "http_401" -> CATALOG_LOGIN
            "catalog_unavailable" -> CATALOG_UNAVAILABLE
            "invalid_link" -> PlaylistImport.NOT_A_LINK
            "invalid_response" -> CATALOG_INVALID
            else -> e.message
        })
    }
    if (tokenForOwner() != token) throw CancellationException("Import owner changed")
    return payload.asSource(link)
}

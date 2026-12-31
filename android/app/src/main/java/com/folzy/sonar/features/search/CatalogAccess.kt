package com.folzy.sonar.features.search

import androidx.annotation.DrawableRes
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.CatalogBrand
import com.folzy.sonar.core.providers.CatalogLink
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Server capabilities are metadata-only, never an account or a playback source. */
@Serializable
internal data class CatalogProviderAccess(
    val itunes: Boolean = false,
    val search: Boolean = false,
    @SerialName("playlist_import") val playlistImport: Boolean = false,
    @SerialName("external_link") val externalLink: Boolean = false,
    val login: Boolean = false,
    val playback: Boolean = false,
    val reason: String? = null,
)

@Serializable
internal data class CatalogAccess(val providers: Map<String, CatalogProviderAccess> = emptyMap()) {
    private fun forBrand(brand: CatalogBrand) = providers[when (brand) {
        CatalogBrand.Apple -> "apple"
        CatalogBrand.Deezer -> "deezer"
        CatalogBrand.VK -> "vk"
    }]
    fun canSearch(brand: CatalogBrand): Boolean = when (brand) {
        CatalogBrand.Apple -> forBrand(brand)?.itunes == true
        CatalogBrand.Deezer -> forBrand(brand)?.search == true
        CatalogBrand.VK -> false
    }

    /** Apple song/album has public iTunes fallback; a playlist needs MusicKit catalog access. */
    fun canImport(brand: CatalogBrand, kind: CatalogKind): Boolean = when (brand) {
        CatalogBrand.Apple -> when (kind) {
            CatalogKind.Track, CatalogKind.Album -> forBrand(brand)?.itunes == true
            CatalogKind.Playlist -> forBrand(brand)?.playlistImport == true
            CatalogKind.Artist -> false
        }
        CatalogBrand.Deezer -> kind != CatalogKind.Artist && forBrand(brand)?.playlistImport == true
        CatalogBrand.VK -> false
    }
}

internal fun catalogKinds(brand: CatalogBrand): List<CatalogKind> = when (brand) {
    CatalogBrand.Apple -> listOf(CatalogKind.Track, CatalogKind.Album, CatalogKind.Artist)
    CatalogBrand.Deezer -> CatalogKind.entries
    CatalogBrand.VK -> emptyList()
}

internal fun catalogResultLink(brand: CatalogBrand, kind: CatalogKind, id: String, storefront: String): CatalogLink? {
    if (!id.matches(Regex("[0-9]{1,24}")) || !storefront.matches(Regex("[a-z]{2}"))) return null
    val link = when (brand) {
        CatalogBrand.Apple -> {
            val path = when (kind) {
                CatalogKind.Track -> "song"
                CatalogKind.Album -> "album"
                CatalogKind.Artist -> "artist"
                CatalogKind.Playlist -> return null
            }
            "https://music.apple.com/$storefront/$path/-/$id"
        }
        CatalogBrand.Deezer -> "https://www.deezer.com/${kind.wire}/$id"
        CatalogBrand.VK -> return null
    }
    return CatalogLink.parse(link)
}

@DrawableRes
internal fun catalogIcon(brand: CatalogBrand): Int = when (brand) {
    CatalogBrand.Apple -> R.drawable.ic_catalog_apple_music
    CatalogBrand.Deezer -> R.drawable.ic_catalog_deezer
    CatalogBrand.VK -> R.drawable.ic_catalog_vk_music
}

internal data class CatalogAccessSnapshot(
    val access: CatalogAccess?,
    val checking: Boolean,
    val signedIn: Boolean,
    val offline: Boolean,
)

@Composable
internal fun rememberCatalogAccess(): CatalogAccessSnapshot {
    val app = LocalContext.current.applicationContext as SonarApp
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    val token = SonarApp.account.sessionToken
    var access by remember(owner, token, offline) { mutableStateOf<CatalogAccess?>(null) }
    var checking by remember(owner, token, offline) { mutableStateOf(token != null && !offline) }
    LaunchedEffect(owner, token, offline) {
        if (token == null || offline || OfflineFlag.isOn) { checking = false; return@LaunchedEffect }
        val generation = owner
        try {
            val reply = app.apiClient.sendForSession("GET", "catalog/capabilities", CatalogAccess.serializer(), token)
            if (generation == SonarApp.account.ownerGeneration.value &&
                token == SonarApp.account.sessionToken && !OfflineFlag.isOn) access = reply
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Unknown means unverified, never connected.
        } finally {
            checking = false
        }
    }
    return CatalogAccessSnapshot(access, checking, token != null, offline)
}

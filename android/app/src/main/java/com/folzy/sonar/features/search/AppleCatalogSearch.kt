package com.folzy.sonar.features.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.CatalogBrand
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.ListenCapsule
import com.folzy.sonar.ui.theme.Sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private enum class AppleKind(val label: String) {
    track("Треки"), album("Альбомы"), artist("Артисты"), playlist("Плейлисты"),
}

@Serializable
private data class AppleEntry(val id: String, val title: String, val artist: String)

@Serializable
private data class AppleArtistPage(val title: String, val albums: List<AppleEntry>)

@Serializable
private data class AppleReply(val items: List<AppleEntry>? = null, val item: AppleArtistPage? = null)

@Composable
internal fun AppleCatalogSearch(
    provider: CatalogBrand = CatalogBrand.Apple,
    query: String? = null,
    artistId: String? = null,
    storefront: String = "us",
    onImport: (String) -> Unit,
) {
    val app = LocalContext.current.applicationContext as SonarApp
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    val scope = rememberCoroutineScope()
    var expanded by remember(query, artistId, owner) { mutableStateOf(false) }
    var kind by remember(query, artistId, owner) { mutableStateOf(AppleKind.track) }
    var rows by remember(query, artistId, owner) { mutableStateOf(emptyList<AppleEntry>()) }
    var busy by remember(query, artistId, owner) { mutableStateOf(false) }
    var message by remember(query, artistId, owner) { mutableStateOf("") }

    fun load(next: AppleKind, id: String? = null) {
        if (busy || OfflineFlag.isOn) return
        expanded = true
        kind = next
        rows = emptyList()
        message = ""
        val token = SonarApp.account.sessionToken
        if (token == null) {
            message = t("Для импорта войди в аккаунт Sonar")
            return
        }
        val generation = owner
        fun current() = generation == SonarApp.account.ownerGeneration.value &&
            token == SonarApp.account.sessionToken && !OfflineFlag.isOn
        busy = true
        scope.launch {
            try {
                val path = if (provider == CatalogBrand.Deezer) "catalog/deezer" else "catalog/itunes"
                val reply = app.apiClient.sendForSession("POST", path, AppleReply.serializer(), token,
                    buildJsonObject {
                        put("kind", if (id == null) next.name else "artist")
                        if (provider == CatalogBrand.Apple) put("storefront", storefront)
                        if (id != null) put("id", id) else put("query", query.orEmpty())
                    })
                if (!current()) return@launch
                rows = reply.items ?: reply.item?.albums.orEmpty()
                if (rows.isEmpty()) message = t("Ничего не нашлось")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (current()) message = t(if (provider == CatalogBrand.Apple) "Каталог Apple Music недоступен на сервере Sonar" else "Импорт этого каталога сейчас недоступен.")
            } finally {
                busy = false
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        if (!expanded) {
            ListenCapsule(provider.label, R.drawable.ic_search, onClick = {
                load(if (artistId == null) AppleKind.track else AppleKind.album, artistId)
            })
        } else {
            if (query != null) Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                for (choice in AppleKind.entries.filter { provider == CatalogBrand.Deezer || it != AppleKind.playlist }) {
                    ListenCapsule(t(choice.label), R.drawable.ic_search, onClick = { load(choice) },
                        modifier = Modifier.weight(1f).widthIn(min = 60.dp), enabled = !busy, wrapLabel = true)
                }
            }
            if (busy || message.isNotEmpty()) HintCard(R.drawable.ic_info, if (busy) t("Загрузка…") else message)
            for (row in rows) {
                val title = if (row.artist.isBlank()) row.title else "${row.title} · ${row.artist}"
                ListenCapsule(title, R.drawable.ic_transfer, onClick = {
                    if (!OfflineFlag.isOn && row.id.matches(Regex("[0-9]{1,24}"))) {
                        if (kind == AppleKind.artist) load(AppleKind.album, row.id)
                        else if (provider == CatalogBrand.Deezer) onImport("https://www.deezer.com/${kind.name}/${row.id}")
                        else {
                            val path = if (kind == AppleKind.track) "song" else "album"
                            onImport("https://music.apple.com/$storefront/$path/-/${row.id}")
                        }
                    }
                }, modifier = Modifier.fillMaxWidth(), wrapLabel = true)
            }
        }
    }
}

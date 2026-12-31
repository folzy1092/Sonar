package com.folzy.sonar.features.search

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.CatalogBrand
import com.folzy.sonar.features.account.openExternal
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
private data class AppleEntry(val id: String, val title: String, val artist: String)

@Serializable
private data class AppleArtistPage(val title: String, val albums: List<AppleEntry>)

@Serializable
private data class AppleReply(val items: List<AppleEntry>? = null, val item: AppleArtistPage? = null)

/** One current catalog results view. Kind/source navigation is owned by SearchScreen. */
@Composable
internal fun AppleCatalogSearch(
    provider: CatalogBrand = CatalogBrand.Apple,
    query: String? = null,
    artistId: String? = null,
    storefront: String = "us",
    selectedKind: CatalogKind = CatalogKind.Track,
    availability: CatalogAccessSnapshot,
    isCurrent: () -> Boolean,
    onImport: (String) -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as SonarApp
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    val token = SonarApp.account.sessionToken
    var openedArtist by remember(provider, query, artistId, selectedKind, owner, token) { mutableStateOf(artistId) }
    val artist = openedArtist
    val kind = if (artist != null) CatalogKind.Album else selectedKind
    val access = availability.access
    val enabled = access?.canSearch(provider) == true
    val requestable = enabled && !offline && token != null && (artist != null || !query.isNullOrBlank())
    var rows by remember(provider, query, artist, kind, owner, token, offline, enabled) { mutableStateOf(emptyList<AppleEntry>()) }
    var busy by remember(provider, query, artist, kind, owner, token, offline, enabled) { mutableStateOf(requestable) }
    var message by remember(provider, query, artist, kind, owner, token, offline, enabled) { mutableStateOf("") }
    val generation = owner
    fun current() = generation == SonarApp.account.ownerGeneration.value &&
        token == SonarApp.account.sessionToken && !OfflineFlag.isOn && !offline &&
        openedArtist == artist && isCurrent()

    LaunchedEffect(provider, query, artist, kind, storefront, owner, token, offline, enabled) {
        if (!requestable || token == null) return@LaunchedEffect
        try {
            // A typed query uses the same debounce as ordinary Sonar search.
            if (artist == null) delay(350)
            ensureActive()
            if (!current()) return@LaunchedEffect
            val path = if (provider == CatalogBrand.Deezer) "catalog/deezer" else "catalog/itunes"
            val reply = app.apiClient.sendForSession("POST", path, AppleReply.serializer(), token,
                buildJsonObject {
                    put("kind", if (artist == null) kind.wire else "artist")
                    if (provider == CatalogBrand.Apple) put("storefront", storefront)
                    if (artist != null) put("id", artist) else put("query", query.orEmpty())
                })
            ensureActive()
            if (!current()) return@LaunchedEffect
            rows = (reply.items ?: reply.item?.albums.orEmpty()).asSequence().filter {
                it.title.isNotBlank() && catalogResultLink(provider, kind, it.id, storefront) != null
            }.distinctBy { it.id }.take(200).toList()
            if (rows.isEmpty()) message = t("Ничего не нашлось")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (current()) message = t(if (provider == CatalogBrand.Apple) "Каталог Apple Music недоступен на сервере Sonar" else "Импорт этого каталога сейчас недоступен.")
        } finally {
            busy = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        if (query != null && artist != null) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).pressable { openedArtist = null },
                horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_back), null, tint = Theme.accent, modifier = Modifier.size(20.dp))
                Text(t("Назад"), color = Theme.accent, style = TypeScale.body.style())
            }
        }
        when {
            token == null -> HintCard(R.drawable.ic_info, t("Для импорта войди в аккаунт Sonar."))
            offline -> HintCard(R.drawable.ic_info, t("Выйди из офлайна, чтобы продолжить поиск."))
            availability.checking -> HintCard(R.drawable.ic_info, t("Загрузка…"))
            access == null -> HintCard(R.drawable.ic_info, t("Не удалось проверить каталог"))
            !enabled -> HintCard(R.drawable.ic_info, t("Импорт этого каталога сейчас недоступен."))
            query.isNullOrBlank() && artist == null -> Text(t("Поиск"), color = Theme.textSecondary, style = TypeScale.small.style())
            busy -> HintCard(R.drawable.ic_info, t("Загрузка…"))
            message.isNotEmpty() -> HintCard(R.drawable.ic_info, message)
        }
        for (row in rows) {
            val link = catalogResultLink(provider, kind, row.id, storefront) ?: continue
            val canImport = access?.canImport(provider, kind) == true && link.importable
            val action = when {
                kind == CatalogKind.Artist -> t("Альбомы")
                canImport -> t("Проверить и перенести")
                else -> t("Открыть в {service}", mapOf("service" to provider.label))
            }
            Row(
                Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    .pressable(enabled = current() && enabled) {
                        if (current() && enabled) {
                            if (kind == CatalogKind.Artist) openedArtist = row.id
                            else if (canImport) onImport(link.url)
                            else openExternal(context, link.url)
                        }
                    }.padding(vertical = Sp.s1),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Sp.s3),
            ) {
                // Both metadata APIs currently return no trusted cover; use the native provider mark.
                Box(Modifier.size(44.dp).background(Theme.raised, RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center) {
                    Icon(painterResource(catalogIcon(provider)), null, tint = Theme.textSecondary, modifier = Modifier.size(24.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(row.title, color = Theme.text, style = TypeScale.body.style(FontWeight.Medium),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(listOf(row.artist, provider.label, action).filter { it.isNotBlank() }.joinToString(" · "),
                        color = Theme.textSecondary, style = TypeScale.small.style(), maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                }
                Icon(painterResource(if (kind == CatalogKind.Artist) R.drawable.ic_chevron_right
                    else if (canImport) R.drawable.ic_transfer else R.drawable.ic_external_link),
                    null, tint = Theme.textSecondary, modifier = Modifier.size(19.dp))
            }
        }
    }
}

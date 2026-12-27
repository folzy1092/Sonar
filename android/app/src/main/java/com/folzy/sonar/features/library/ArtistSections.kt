package com.folzy.sonar.features.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.SkeletonHost
import com.folzy.sonar.ui.components.SquareArtistCard
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.theme.LocalLibraryDensity
import com.folzy.sonar.ui.components.TrackRowsSkeleton
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Разделы страницы исполнителя: «Все треки · N ›», «Репосты», «Похожие», каркас загрузки (`ArtistScreen.kt`).

private const val SKELETON_ROWS = 5
private val ChevronSide = 14.dp
private val RepostIconSide = 13.dp
private val LinkGap = Sp.s2

/** «Все треки · N ›» — открывает экран со всеми треками и сортировкой; пока число не пришло — просто «Все треки». */
@Composable
fun AllTracksLink(count: Int?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().height(Ctl.l).pressable(scale = 0.98f, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(LinkGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = count?.let { t("Все треки · {n}", mapOf("n" to it.toString())) } ?: t("Все треки"),
            style = TypeScale.body.style(FontWeight.Medium),
            color = Theme.textSecondary,
            maxLines = 1,
        )
        Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(ChevronSide))
    }
}

/** «Репосты» (SoundCloud): 3 строки и «Все» / «Свернуть»; рядом значок репоста с ником исполнителя. */
fun LazyListScope.repostsSection(
    reposts: List<Track>,
    artistName: String,
    open: Boolean,
    onToggle: () -> Unit,
    playing: String?,
    onPlay: (List<Track>, Int, String) -> Unit,
) {
    val context = t("Репосты {name}", mapOf("name" to artistName))
    item(key = "reposts-title") {
        RepostsTitle(artistName, context, canToggle = reposts.size > RepostRows.COLLAPSED, open = open, onToggle = onToggle)
    }
    val shown = RepostRows.shown(reposts, open)
    items(shown.size, key = { "repost-${shown[it].ref}" }) { index ->
        val prefContext = androidx.compose.ui.platform.LocalContext.current
        TrackRow(
            shown[index],
            onClick = { com.folzy.sonar.features.settings.MobilePlaybackRules.row(reposts, index, com.folzy.sonar.features.settings.followRows(prefContext), { pick, at -> onPlay(pick, at, context) }) },
            playing = shown[index].ref == playing,
            libraryDensity = LocalLibraryDensity.current.choice,
            modifier = Modifier.padding(horizontal = PageGutter),
        )
    }
}

@Composable
private fun RepostsTitle(artistName: String, description: String, canToggle: Boolean, open: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = PageGutter).padding(top = Sp.s5, bottom = Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = t("Репосты"), style = TypeScale.sub.style(), color = Theme.text, maxLines = 1)
        Row(
            Modifier.weight(1f).semantics { contentDescription = description },
            horizontalArrangement = Arrangement.spacedBy(Sp.s1),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_repeat_all), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(RepostIconSide))
            Text(
                text = artistName,
                style = TypeScale.meta.style(FontWeight.SemiBold),
                color = Theme.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (canToggle) {
            Text(
                text = if (open) t("Свернуть") else t("Все"),
                style = TypeScale.small.style(),
                color = Theme.textSecondary,
                maxLines = 1,
                modifier = Modifier.pressable(scale = 0.95f, onClick = onToggle),
            )
        }
    }
}

/** «Похожие»: квадратные аватары 132 с ником и числом подписчиков. */
@Composable
fun SimilarShelf(list: List<Artist>, onOpen: (Artist) -> Unit) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = PageGutter),
        horizontalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        itemsIndexed(list, key = { index, it -> "${it.ref}-$index" }) { _, other ->
            val caption = other.followers?.takeIf { it > 0 }?.let { PageText.followers(it, I18n.lang) { key -> I18n.translate(key) } }
            SquareArtistCard(other.name, other.avatarUrl, caption, onClick = { onOpen(other) })
        }
    }
}

/** Каркас под шапкой, пока страница грузится: строки «Популярного». */
@Composable
fun ArtistSkeleton() {
    SkeletonHost(Modifier.padding(horizontal = PageGutter).padding(top = Sp.s5)) {
        TrackRowsSkeleton(rows = SKELETON_ROWS)
    }
}

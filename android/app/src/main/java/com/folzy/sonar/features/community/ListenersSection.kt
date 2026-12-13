package com.folzy.sonar.features.community

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.core.community.CommunityCore
import com.folzy.sonar.core.community.CommunityPeriod
import com.folzy.sonar.core.community.CommunityScope
import com.folzy.sonar.core.community.CommunityStore
import com.folzy.sonar.core.community.ListenerRow
import com.folzy.sonar.core.community.Listeners
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.social.FriendMember
import com.folzy.sonar.features.friends.FriendAvatar
import com.folzy.sonar.ui.components.ChipPill
import com.folzy.sonar.ui.components.TrackRowsSkeleton
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.util.Locale

// Таблица «Слушатели» экрана «Сообщество» (`listenersSection` iPhone): период и круг, строки с полосой доли часов от лидера,
// своя строка внизу, «Показать до 50».

private val RankWidth = Sp.s5
private val RowRadius = Sp.s3
private const val PLATE_ALPHA = 0.06f
private const val BAR_ALPHA = 0.55f
private val BarThickness = 3.dp
private const val MINE_BORDER_ALPHA = 0.45f
private const val SKELETON_ROWS = 3

@Composable
internal fun ListenersSection(
    period: CommunityPeriod,
    onPeriod: (CommunityPeriod) -> Unit,
    scope: CommunityScope,
    onScope: (CommunityScope) -> Unit,
    shown: CommunityStore.Loaded?,
    limit: Int,
    more: Boolean,
    onMore: () -> Unit,
    me: String,
    onOpenUser: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        SectionHead(t("Слушатели"))
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            for (item in CommunityPeriod.entries) ChipPill(t(item.title), item == period, { onPeriod(item) }, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            for (item in CommunityScope.entries) ChipPill(t(item.title), item == scope, { onScope(item) }, Modifier.weight(1f))
        }
        val data = shown?.data
        when {
            data != null && data.items.isNotEmpty() -> Table(data.items.take(limit), data, limit, more, onMore, me, onOpenUser)
            shown?.failed == true -> Note(t("Сервер не ответил, попробуй позже."))
            shown != null -> Note(CommunityLogic.emptyListeners(scope))
            else -> TrackRowsSkeleton(rows = SKELETON_ROWS)
        }
    }
}

@Composable
private fun Table(
    rows: List<ListenerRow>,
    data: Listeners,
    limit: Int,
    more: Boolean,
    onMore: () -> Unit,
    me: String,
    onOpenUser: (String) -> Unit,
) {
    val locale = Locale.forLanguageTag(I18n.lang.code)
    val top = rows.firstOrNull()?.hours ?: 0.0
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
        for (row in rows) {
            ListenerLine(
                pos = row.pos,
                name = row.user.displayName,
                member = FriendMember(row.user.username, row.user.displayName, row.user.avatarUrl),
                deep = row.user.deep,
                hours = CommunityLogic.hours(row.hours, locale),
                plays = CommunityLogic.plays(row.plays),
                share = CommunityCore.share(row.hours, top),
                mine = row.user.username == me,
                modifier = Modifier.pressable(scale = 0.99f) { onOpenUser(row.user.username) },
            )
        }
    }
    CommunityCore.ownFooter(data, me, limit)?.let { mine ->
        HorizontalDivider(color = Theme.textTertiary.copy(alpha = 0.3f))
        ListenerLine(
            pos = mine.pos,
            name = t("Ты"),
            member = FriendMember(me, t("Ты")),
            deep = false,
            hours = CommunityLogic.hours(mine.hours, locale),
            plays = CommunityLogic.plays(mine.plays),
            share = null,
            mine = true,
        )
    }
    if (CommunityLogic.canShowMore(data.items.size, more)) {
        Text(
            t("Показать до {n}", mapOf("n" to "${CommunityCore.TOP_MORE}")),
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = Theme.textSecondary,
            modifier = Modifier.pressable(scale = 0.97f, onClick = onMore).padding(vertical = Sp.s2),
        )
    }
}

/** Строка таблицы: место, аватар, имя (и «Deep»), часы и прослушивания; за строкой — полоса доли от лидера. */
@Composable
private fun ListenerLine(
    pos: Int,
    name: String,
    member: FriendMember,
    deep: Boolean,
    hours: String,
    plays: String,
    share: Double?,
    mine: Boolean,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(RowRadius)
    val plate = Theme.accent.copy(alpha = PLATE_ALPHA)
    val bar = Theme.accent.copy(alpha = BAR_ALPHA)
    // плашка строки рисуется целиком (без clip), доля — отдельная тонкая скруглённая полоса внизу с теми же боковыми
    // отступами; у короткой доли ширина не меньше двух радиусов (= толщины), поэтому не обрубок и не «капля».
    // У своей строки внизу (share == null) плашки и полосы нет — как на ПК.
    Row(
        modifier
            .fillMaxWidth()
            .drawBehind {
                if (share == null) return@drawBehind
                drawRoundRect(plate, cornerRadius = CornerRadius(RowRadius.toPx()))
                val thickness = BarThickness.toPx()
                val inset = Sp.s2.toPx()
                val width = CommunityCore.barWidth(share, (size.width - 2 * inset).toDouble(), thickness.toDouble()).toFloat()
                drawRoundRect(
                    bar,
                    topLeft = Offset(inset, size.height - 2 * thickness),
                    size = Size(width, thickness),
                    cornerRadius = CornerRadius(thickness / 2),
                )
            }
            .then(if (mine) Modifier.border(Line.hair, Theme.accent.copy(alpha = MINE_BORDER_ALPHA), shape) else Modifier)
            .padding(Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "$pos",
            style = TypeScale.small.style(FontWeight.Bold, mono = true),
            color = if (pos <= 3) Theme.accent else Theme.textSecondary,
            textAlign = TextAlign.End,
            modifier = Modifier.width(RankWidth),
        )
        FriendAvatar(member, Ctl.s)
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(Sp.s1), verticalAlignment = Alignment.CenterVertically) {
            Text(name, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (deep) DeepTag()
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(hours, style = TypeScale.small.style(FontWeight.Bold, mono = true), color = Theme.text, maxLines = 1)
            Text(plays, style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1)
        }
    }
}

@Composable
private fun DeepTag() {
    Text(
        "Deep",
        style = TypeScale.meta.style(FontWeight.Bold),
        color = Theme.accent,
        maxLines = 1,
        modifier = Modifier
            .border(Line.hair, Theme.accent.copy(alpha = 0.5f), RoundedCornerShape(Sp.s1))
            .padding(horizontal = Sp.s1),
    )
}

package com.folzy.sonar.features.stats

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.history.PlayLog
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.stats.RecapEngine
import com.folzy.sonar.core.stats.RecapKind
import com.folzy.sonar.core.stats.RecapPeriods
import com.folzy.sonar.core.stats.RecapRef
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Вход в «Итоги» — порт `ios/Sonar/Features/Stats/RecapEntry.swift` (как ПК `RecapInvite.svelte` и `StatsRecaps.svelte`):
// приглашение на Главной (первая неделя месяца — итоги прошлого месяца, декабрь и первая неделя января — итоги года;
// «Открыть» и крестик запоминают показанные итоги в `stats.recap_seen`, второй раз то же приглашение не приходит) и
// «Итоги» внизу «Статистики» (годы и месяцы с прослушиваниями, свежие первыми). Сами итоги — `RecapScreen`, он открывается
// отдельным маршрутом (`Route.Recap`), поэтому здесь только колбэк `onOpen`. Периоды считаются на `Dispatchers.Default`
// на каждую запись журнала.

private const val SETTINGS_PREFS = "settings"
private val InviteRadius = 24.dp
private val InviteIcon = 46.dp
private val ChipHeight = 36.dp

/** Периоды с прослушиваниями — пересчёт вне главного потока. */
suspend fun loadRecapPeriods(log: PlayLog, now: Long = System.currentTimeMillis()): RecapPeriods =
    withContext(Dispatchers.Default) { RecapEngine.periods(log.rows, now) }

/** Периоды, обновляемые с каждой записью журнала; пока считаются — пустые. */
@Composable
private fun rememberRecapPeriods(): RecapPeriods {
    val log = SonarApp.playLog
    val revision by log.revision.collectAsState()
    val periods by produceState(RecapPeriods(), revision) { value = loadRecapPeriods(log) }
    return periods
}

/** Запомнить [id] в `stats.recap_seen` и вернуть новое значение. */
internal fun markSeen(context: Context, id: String): String {
    val prefs = context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
    val next = RecapEngine.markSeen(prefs.getString(RecapEngine.SEEN_KEY, null), id)
    prefs.edit().putString(RecapEngine.SEEN_KEY, next).apply()
    return next
}

/** Приглашение на Главной; [onOpen] открывает итоги. Нет повода — места не занимает. */
@Composable
fun RecapInvite(onOpen: (RecapRef) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val periods = rememberRecapPeriods()
    var seen by remember { mutableStateOf(context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE).getString(RecapEngine.SEEN_KEY, null)) }
    val invite = remember(periods, seen) { RecapEngine.invite(System.currentTimeMillis(), periods, seen?.ifEmpty { null }) }
    var shown by remember { mutableStateOf<RecapRef?>(null) }
    // карточка уходит с анимацией: пока она гаснет, держим последнюю показанную
    if (invite != null) shown = invite
    AnimatedVisibility(
        visible = invite != null,
        modifier = modifier,
        enter = fadeIn() + scaleIn(initialScale = 0.97f),
        exit = fadeOut() + scaleOut(targetScale = 0.97f),
    ) {
        shown?.let { ref ->
            InviteCard(
                ref = ref,
                onOpen = {
                    seen = markSeen(context, ref.id)
                    onOpen(ref)
                },
                onHide = { seen = markSeen(context, ref.id) },
                modifier = Modifier.padding(top = 22.dp),
            )
        }
    }
}

@Composable
private fun InviteCard(ref: RecapRef, onOpen: () -> Unit, onHide: () -> Unit, modifier: Modifier = Modifier) {
    val hide = t("Скрыть")
    Row(
        modifier
            .fillMaxWidth()
            .background(Theme.card, RoundedCornerShape(InviteRadius))
            .padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(InviteIcon).background(Theme.accent, CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_chart_fill), contentDescription = null, tint = Theme.accentInk, modifier = Modifier.size(22.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = "${RecapText.kindTitle(ref)} · ${RecapText.periodTitle(ref)}",
                style = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Bold),
                color = Theme.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = RecapText.introLine(ref),
                style = TextStyle(fontSize = 13.sp),
                color = Theme.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            Modifier
                .height(ChipHeight)
                .pressable(onClick = onOpen)
                .background(Theme.accent, CircleShape)
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(t("Открыть"), style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold), color = Theme.accentInk, maxLines = 1)
        }
        Box(
            Modifier
                .size(30.dp)
                .pressable(onClick = onHide)
                .semantics { contentDescription = hide },
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_close), contentDescription = null, tint = Theme.textTertiary, modifier = Modifier.size(16.dp))
        }
    }
}

/** «Итоги» внизу «Статистики»: годы и месяцы с прослушиваниями, свежие первыми; нет периодов — ничего. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecapSection(onOpen: (RecapRef) -> Unit, modifier: Modifier = Modifier) {
    val periods = rememberRecapPeriods()
    if (periods.isEmpty) return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Text(t("Итоги"), style = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.ExtraBold), color = Theme.text)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            for (ref in StatsLogic.recapChips(periods)) RecapChip(ref, onClick = { onOpen(ref) })
        }
    }
}

@Composable
private fun RecapChip(ref: RecapRef, onClick: () -> Unit) {
    val year = ref.kind == RecapKind.Year
    Row(
        Modifier
            .height(ChipHeight)
            .pressable(scale = 0.96f, onClick = onClick)
            .background(if (year) Theme.accentSoft else Theme.card, CircleShape)
            .padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val title = if (year) "${t("Итоги года")} · ${RecapText.periodTitle(ref)}" else RecapText.periodTitle(ref)
        if (year) Icon(painterResource(R.drawable.ic_chart_fill), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(15.dp))
        Text(title, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1)
    }
}

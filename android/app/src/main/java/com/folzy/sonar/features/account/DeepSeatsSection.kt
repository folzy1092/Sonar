package com.folzy.sonar.features.account

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.account.DeepSeatMember
import com.folzy.sonar.core.account.DeepSeats
import com.folzy.sonar.core.account.DeepSeatsCore
import com.folzy.sonar.core.account.DeepSeatsStore
import com.folzy.sonar.core.account.DeepSubscriptionState
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.settings.RowDivider
import com.folzy.sonar.features.settings.SettingsCard
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.util.Locale

// Своя подписка и места в ней на экране «Подписка» — порт `ios/Sonar/Features/Account/DeepSeatsSection.swift` (ПК —
// `pages/settings/DeepStatus.svelte`, **менять в обоих местах**): владельцу — занятые места с «Забрать» и «Пригласить в
// подписку» (друзья без Deep) с «Отдать место»; кому отдали место — «Место в подписке @{u}» и «Уйти с места». Состояние и
// запросы — `DeepSeatsStore`, правила — `DeepSeatsCore`. Список друзей на Android появится с друзьями (A9): до тех пор
// пустой список кандидатов подписан «Здесь появятся друзья без Sonar Deep».

private val RowMinHeight = 54.dp
private val AvatarSide = 36.dp
private val TextGap = 2.dp
private const val ACCENT_BORDER_ALPHA = 0.4f
private const val INACTIVE_ALPHA = 0.6f
private const val BUSY_ALPHA = 0.5f
private const val REMOVE_PRESS_SCALE = 0.9f
private const val CHIP_PRESS_SCALE = 0.95f

/**
 * Запуск действия с местом: `work` вернул `true` — сервер ответил, показываем «готово»; `false` — пропущено (идёт другое),
 * тоста нет; ошибка — её текст. Запускает scope экрана, а не строки: строка исчезает из композиции сразу после ответа
 * сервера, и корутина строки отменилась бы до `refreshMe` и тоста.
 */
internal typealias SeatAction = (work: suspend () -> Boolean, done: String) -> Unit

@Composable
internal fun DeepSeatsSection(state: DeepSubscriptionState, store: DeepSeatsStore, run: SeatAction) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s5)) {
        SeatsHeader(state, store, run)
        val seats = state.seats
        if (seats != null && seats.total > 0) SeatsBlock(seats, store, run)
    }
}

@Composable
private fun SeatsHeader(state: DeepSubscriptionState, store: DeepSeatsStore, run: SeatAction) {
    val planName = SonarDeep.plan(state.plan)?.name.orEmpty()
    val timeline = DeepSeatsCore.timeline(state)
    fun dateText(date: Long) = SonarDeep.dateText(date, Locale.forLanguageTag(I18n.lang.code))
    val current = timeline.planEndsAt?.let { t("Текущий тариф до {date}", mapOf("date" to dateText(it))) }
    val next = timeline.nextPlan?.let { SonarDeep.plan(it)?.name }?.let { name ->
        timeline.nextStartsAt?.let { t("Затем {plan} с {date}", mapOf("plan" to name, "date" to dateText(it))) }
    }
    val total = timeline.totalEndsAt?.takeIf { it != timeline.planEndsAt }
        ?.let { t("Общий срок подписки до {date}", mapOf("date" to dateText(it))) }
    val owner = state.owner
    val shape = RoundedCornerShape(Theme.cardRadius)
    Row(
        Modifier
            .fillMaxWidth()
            .background(Theme.card, shape)
            .border(BorderStroke(Line.hair, Theme.accent.copy(alpha = ACCENT_BORDER_ALPHA)), shape)
            .padding(Sp.s4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        DeepBadgeIcon()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
            if (state.isSeat && owner != null) {
                Title(t("Место в подписке @{u}", mapOf("u" to owner.username)))
                Caption(listOf("${SonarDeep.NAME} $planName".trim()))
            } else {
                Title("${SonarDeep.NAME} $planName".trim())
            }
            for (line in listOfNotNull(current, next, total)) Caption(listOf(line))
            if (!state.isSeat) Caption(listOf(t("продлишь раньше, дни прибавятся")))
        }
        if (state.isSeat) {
            val busy by store.busy.collectAsState()
            SeatChip(t("Уйти с места"), busy) { run({ store.leave() }, t("Ты ушёл с места")) }
        }
    }
}

@Composable
private fun Title(text: String) {
    Text(text, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun Caption(parts: List<String?>) {
    Text(parts.filterNotNull().joinToString(" · "), style = TypeScale.meta.style(), color = Theme.textSecondary)
}

@Composable
private fun SeatsBlock(seats: DeepSeats, store: DeepSeatsStore, run: SeatAction) {
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s5)) {
        Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            SectionLabel(t("Места: занято {n} из {total}", mapOf("n" to "${seats.members.size}", "total" to "${seats.total}")))
            if (seats.members.isNotEmpty()) {
                SettingsCard {
                    seats.members.forEachIndexed { index, member ->
                        if (index > 0) RowDivider()
                        MemberRow(member, store, run)
                    }
                }
            }
        }
        if (seats.free > 0) InviteBlock(seats, store, run)
    }
}

@Composable
private fun MemberRow(member: DeepSeatMember, store: DeepSeatsStore, run: SeatAction) {
    val busy by store.busy.collectAsState()
    Row(
        Modifier.fillMaxWidth().heightIn(min = RowMinHeight).padding(start = Sp.s4, end = Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Column(Modifier.weight(1f).alpha(if (member.active == false) INACTIVE_ALPHA else 1f), verticalArrangement = Arrangement.spacedBy(TextGap)) {
            Text("@${member.username}", style = TypeScale.body.style(FontWeight.Medium), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (member.active == false) {
                Text(t("не действует: мест в тарифе меньше"), style = TypeScale.meta.style(), color = Theme.textSecondary)
            }
        }
        val label = t("Забрать место у @{u}", mapOf("u" to member.username))
        Box(
            Modifier
                .size(Ctl.m)
                .alpha(if (busy) BUSY_ALPHA else 1f)
                .pressable(scale = REMOVE_PRESS_SCALE, enabled = !busy) { run({ store.take(member.username) }, t("Место освобождено")) },
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_close), contentDescription = label, tint = Theme.textSecondary, modifier = Modifier.size(IconSize.s))
        }
    }
}

/** «Пригласить в подписку»: друзья без Deep. Список приходит с сервера; пустая подпись — по списку друзей (его на Android пока нет). */
@Composable
private fun InviteBlock(seats: DeepSeats, store: DeepSeatsStore, run: SeatAction) {
    val list = DeepSeatsCore.candidates(seats)
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        SectionLabel(t("Пригласить в подписку"))
        if (list.isEmpty()) {
            Text(emptyText(), style = TypeScale.small.style(), color = Theme.textSecondary, modifier = Modifier.padding(horizontal = Sp.s1))
        } else {
            SettingsCard {
                list.forEachIndexed { index, candidate ->
                    if (index > 0) RowDivider()
                    CandidateRow(candidate, store, run)
                }
            }
        }
    }
}

private fun emptyText(): String = when (DeepSeatsCore.emptyNote(friendsCount = null)) {
    DeepSeatsCore.Empty.NoFriends -> t("Места можно отдать только друзьям. Добавь друзей в «Сообществе»")
    DeepSeatsCore.Empty.AllDeep -> t("У всех друзей уже есть Sonar Deep")
    DeepSeatsCore.Empty.Unknown -> t("Здесь появятся друзья без Sonar Deep")
}

@Composable
private fun CandidateRow(candidate: DeepSeatMember, store: DeepSeatsStore, run: SeatAction) {
    val busy by store.busy.collectAsState()
    Row(
        Modifier.fillMaxWidth().heightIn(min = RowMinHeight).padding(horizontal = Sp.s4, vertical = Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        CandidateAvatar(candidate)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TextGap)) {
            Text("@${candidate.username}", style = TypeScale.body.style(FontWeight.Medium), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (candidate.displayName.isNotEmpty() && candidate.displayName != candidate.username) {
                Text(candidate.displayName, style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        SeatChip(t("Отдать место"), busy) {
            run({ store.give(candidate.username) }, t("Место отдано @{u}", mapOf("u" to candidate.username)))
        }
    }
}

/** Круг с первой буквой имени (картинки профиля нет: аватар друга на Android появится с друзьями). */
@Composable
private fun CandidateAvatar(candidate: DeepSeatMember) {
    val source = candidate.displayName.ifEmpty { candidate.username }
    Box(Modifier.size(AvatarSide).background(Theme.raised, CircleShape), contentAlignment = Alignment.Center) {
        Text(
            source.take(1).uppercase(Locale.forLanguageTag(I18n.lang.code)),
            style = TypeScale.body.style(FontWeight.Bold),
            color = Theme.textSecondary,
        )
    }
}

@Composable
private fun SeatChip(title: String, busy: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .heightIn(min = Ctl.s)
            .alpha(if (busy) BUSY_ALPHA else 1f)
            .background(Theme.raised, CircleShape)
            .pressable(scale = CHIP_PRESS_SCALE, enabled = !busy, onClick = onClick)
            .padding(horizontal = Sp.s3),
        contentAlignment = Alignment.Center,
    ) {
        Text(title, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1)
    }
}

package com.folzy.sonar.features.account

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.ApiDeepSeats
import com.folzy.sonar.core.account.DeepAccess
import com.folzy.sonar.core.account.DeepSeatsStore
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.features.offline.toast
import com.folzy.sonar.features.settings.AccountSettingsText
import com.folzy.sonar.features.settings.Segments
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

// Аккаунт → Подписка Sonar Deep — порт `ios/Sonar/Features/Account/SonarDeepView.swift` (на ПК —
// `pages/settings/Subscription.svelte`): тариф, срок, что даёт, итог и «Перейти к оплате» — оплата на сайте `try-sonar.ru/pay`
// (внутри приложения не платим). Цены и правила — `core/account/SonarDeep.kt`, места в подписке — `DeepSeatsSection.kt`.
// У разработчика Sonar сверху карточка «Sonar Deep · Dev · без срока».

private val CheckTopGap = 2.dp
private val DevBadgeGap = 2.dp
private const val DEV_GRADIENT_ALPHA = 0.16f
private const val ACCENT_BORDER_ALPHA = 0.4f
private const val SELECTED_SUB_ALPHA = 0.8f
private const val BADGE_RADIUS_RATIO = 0.3f
private const val PERIOD_PRESS_SCALE = 0.97f
private const val NOTE_SHOWN = 1f
private const val NOTE_HIDDEN = 0f
private const val DISABLED_PAY_ALPHA = 0.45f

@Composable
fun SonarDeepScreen(contentPadding: PaddingValues, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accountState by SonarApp.account.state.collectAsState()
    val generation by SonarApp.account.ownerGeneration.collectAsState()
    val store = remember(generation) { newSeatsStore(context.applicationContext as SonarApp, generation) }
    val info = key(generation) { store.info.collectAsState().value }
    val user = (accountState as? AccountState.SignedIn)?.user
    // настоящая подписка: карточка Dev остаётся и в режиме «Тест Free»
    val subscription = SonarDeep.mineReal(user)
    val testOwner by FreeTestMode.owner.collectAsState()
    val testing = DeepAccess.testFreeActive(subscription, user != null, testOwner != null && testOwner == user?.id)
    val payOpen = DeepAccess.paymentsOpen(subscription, user != null)
    var planId by rememberSaveable { mutableStateOf(SonarDeep.plans.first().id) }
    var periodId by rememberSaveable { mutableStateOf(SonarDeep.periods.first().id) }
    val plan = SonarDeep.plan(planId) ?: SonarDeep.plans.first()
    val period = SonarDeep.periods.firstOrNull { it.id == periodId } ?: SonarDeep.periods.first()

    // открыли экран или вернулись с сайта после оплаты — подтянуть подписку (как iPhone по scenePhase, ПК по фокусу окна);
    // ON_RESUME приходит и при открытии, отдельный запрос на старте не нужен
    key(generation) { ResumeEffect { scope.launch { store.load() } } }
    val runSeatAction: SeatAction = { work, done -> scope.launch { runSeat(context, work, done) } }

    val direction = LocalLayoutDirection.current
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Theme.gutter + contentPadding.calculateStartPadding(direction),
            end = Theme.gutter + contentPadding.calculateEndPadding(direction),
            top = Sp.s2 + contentPadding.calculateTopPadding(),
            bottom = Sp.s5 + contentPadding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(Sp.s5),
    ) {
        if (subscription.tier == SonarDeep.Tier.Dev) item { DevCard(subscription) }
        item { DeepAccessCard(user, testing) }
        info?.takeIf { it.deep }?.let { state -> item { DeepSeatsSection(state, store, runSeatAction) } }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
                SectionLabel(t("Тариф"))
                Segments(
                    options = SonarDeep.plans.map { it.id to it.name },
                    selected = plan.id,
                    onSelect = { planId = it },
                )
                SeatsNote(selectedId = plan.id)
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
                SectionLabel(t("Срок"))
                PeriodGrid(plan, period, onSelect = { periodId = it })
            }
        }
        item {
            Summary(plan, period, payOpen, onPay = { openInBrowser(context, SonarDeep.payUrl(plan.id, period.id, user?.username)) })
        }
    }
}

/** Места подписки — отдельное хранилище на экран; общий `ApiClient` и сессия аккаунта. */
private fun newSeatsStore(app: SonarApp, generation: Long): DeepSeatsStore = DeepSeatsStore(
    api = ApiDeepSeats(app.apiClient, expectedSession = {
        app.accountStore.user?.id?.let { app.accountStore.sessionForOwner(generation, it) }
    }),
    isOffline = { OfflineFlag.isOn },
    hasSession = { app.accountStore.sessionToken != null },
    myUsername = { app.accountStore.user?.username },
    refreshMe = { app.accountStore.refreshMe() },
    isCurrentOwner = { app.accountStore.ownerGeneration.value == generation },
)

/** Ответ сервера на действие с местом — тост «готово» (если действие выполнено) или текст ошибки. */
private suspend fun runSeat(context: Context, work: suspend () -> Boolean, done: String) {
    try {
        if (work()) toast(context, done)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        toast(context, AccountSettingsText.errorText(error))
    }
}

@Composable
private fun ResumeEffect(onResume: () -> Unit) {
    val latest by rememberUpdatedState(onResume)
    DisposableEffect(Unit) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) latest() }
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
}

@Composable
internal fun SectionLabel(text: String) {
    Text(text, style = TypeScale.small.style(FontWeight.Medium), color = Theme.textSecondary, modifier = Modifier.padding(start = Sp.s1))
}

/** Значок подписки — акцентная плитка с волной (`SystemBadgeIcon(.waveLine)` iPhone). */
@Composable
internal fun DeepBadgeIcon() {
    Box(Modifier.size(Ctl.m).background(Theme.accent, RoundedCornerShape(Ctl.m * BADGE_RADIUS_RATIO)), contentAlignment = Alignment.Center) {
        Icon(painterResource(R.drawable.ic_wave_line), contentDescription = null, tint = Theme.accentInk, modifier = Modifier.size(IconSize.m))
    }
}

/** «Sonar Deep · Dev · без срока»: всё открыто, тарифы ниже — для остальных. */
@Composable
private fun DevCard(subscription: SonarDeep.Subscription) {
    val shape = RoundedCornerShape(Theme.cardRadius)
    val until = subscription.until?.let { SonarDeep.dateText(it, Locale.forLanguageTag(I18n.lang.code)) } ?: t("без срока")
    Row(
        Modifier
            .fillMaxWidth()
            .background(Brush.linearGradient(listOf(Theme.accent.copy(alpha = DEV_GRADIENT_ALPHA), Theme.card)), shape)
            .border(BorderStroke(Line.hair, Theme.accent.copy(alpha = ACCENT_BORDER_ALPHA)), shape)
            .padding(Sp.s4),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        DeepBadgeIcon()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                Text(SonarDeep.NAME, style = TypeScale.body.style(FontWeight.Bold), color = Theme.text)
                DevBadge()
                Text("· $until", style = TypeScale.small.style(), color = Theme.textSecondary)
            }
            Text(
                t("Ты разработчик Sonar: всё Sonar Deep открыто, лимитов нет. Тарифы ниже — для остальных."),
                style = TypeScale.small.style(),
                color = Theme.textSecondary,
            )
        }
    }
}

/** Метка «Dev» (имена и тарифы не переводятся). Анимации значка iPhone (`DevBadge`) на Android нет. */
@Composable
private fun DevBadge() {
    Text(
        "Dev",
        style = TypeScale.meta.style(FontWeight.Bold),
        color = Theme.accentInk,
        modifier = Modifier.background(Theme.accent, CircleShape).padding(horizontal = Sp.s2, vertical = DevBadgeGap),
    )
}

/**
 * Кому достаётся Deep у выбранного тарифа. Все четыре строки лежат друг на друге, видна одна: высота — по самой длинной,
 * поэтому при смене тарифа текст не прыгает.
 */
@Composable
private fun SeatsNote(selectedId: String) {
    Box(Modifier.fillMaxWidth().padding(horizontal = Sp.s1)) {
        SonarDeep.plans.forEach { option ->
            Text(
                SonarDeep.seatsNote(option.seats),
                style = TypeScale.meta.style(),
                color = Theme.textTertiary,
                modifier = Modifier.alpha(if (option.id == selectedId) NOTE_SHOWN else NOTE_HIDDEN),
            )
        }
    }
}

@Composable
private fun PeriodGrid(plan: SonarDeep.Plan, selected: SonarDeep.Period, onSelect: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        SonarDeep.periods.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
                pair.forEach { option ->
                    PeriodCard(plan, option, on = option.id == selected.id, onSelect = onSelect, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun PeriodCard(plan: SonarDeep.Plan, option: SonarDeep.Period, on: Boolean, onSelect: (String) -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(Theme.cardRadius)
    val saved = SonarDeep.savedPercent(plan, option)
    val subColor = if (on) Theme.accentInk.copy(alpha = SELECTED_SUB_ALPHA) else Theme.textSecondary
    Column(
        modifier
            .pressable(scale = PERIOD_PRESS_SCALE) { if (!on) onSelect(option.id) }
            .background(if (on) Theme.accent else Theme.card, shape)
            .border(BorderStroke(Line.hair, if (on) Theme.accent else Theme.line), shape)
            .padding(Sp.s4),
        verticalArrangement = Arrangement.spacedBy(Sp.s1),
    ) {
        Text(
            SonarDeep.periodLabel(option.months),
            style = TypeScale.body.style(FontWeight.SemiBold),
            color = if (on) Theme.accentInk else Theme.text,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            Text(SonarDeep.rub(SonarDeep.price(plan, option)), style = TypeScale.small.style(mono = true), color = subColor, maxLines = 1)
            if (saved > 0) {
                Text("−$saved %", style = TypeScale.meta.style(FontWeight.SemiBold, mono = true), color = subColor, maxLines = 1)
            }
        }
    }
}

@Composable
private fun Summary(plan: SonarDeep.Plan, period: SonarDeep.Period, payOpen: Boolean, onPay: () -> Unit) {
    val shape = RoundedCornerShape(Theme.cardRadius)
    Column(
        Modifier
            .fillMaxWidth()
            .background(Theme.card, shape)
            .border(BorderStroke(Line.hair, Theme.line), shape)
            .padding(Sp.s4),
        verticalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
            Text(
                t("Подписка на {period}", mapOf("period" to SonarDeep.periodLabel(period.months))),
                style = TypeScale.small.style(),
                color = Theme.textTertiary,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
                DeepBadgeIcon()
                Text("${SonarDeep.NAME} ${plan.name}", style = TypeScale.sub.style(FontWeight.Bold), color = Theme.text)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            SonarDeep.perks.forEach { perk ->
                Row(horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
                    Icon(
                        painterResource(R.drawable.ic_check),
                        contentDescription = null,
                        tint = Theme.accent,
                        modifier = Modifier.padding(top = CheckTopGap).size(IconSize.s),
                    )
                    Text(t(perk), style = TypeScale.small.style(), color = Theme.text)
                }
            }
        }
        Text(
            t("Музыка, лайки, плейлисты, синхронизация и скачивание треков: бесплатно."),
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.SpaceBetween) {
            Text(t("Итого"), style = TypeScale.body.style(FontWeight.Medium), color = Theme.textSecondary)
            Text(SonarDeep.rub(SonarDeep.price(plan, period)), style = TypeScale.h2.style(FontWeight.Bold, mono = true), color = Theme.text)
        }
        // оплата на сервере выключена — покупать нечего: кнопка неактивна, ниже — почему
        PayButton(enabled = payOpen, onClick = onPay)
        Text(
            if (payOpen) t("Оплата откроется на сайте Sonar. Подписка придёт на аккаунт, с которого ты её оформил.")
            else t("Оплата сейчас выключена: покупать нечего, ограничений бесплатного нет."),
            style = TypeScale.meta.style(),
            color = Theme.textTertiary,
        )
    }
}

@Composable
private fun PayButton(enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(Ctl.l)
            .alpha(if (enabled) 1f else DISABLED_PAY_ALPHA)
            .pressable(scale = PERIOD_PRESS_SCALE, onClick = { if (enabled) onClick() })
            .background(Theme.accent, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(t("Перейти к оплате"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.accentInk, maxLines = 1)
    }
}

/** Страница оплаты — в браузере. Браузера нет — показываем адрес, его можно набрать руками. */
private fun openInBrowser(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        toast(context, url)
    }
}

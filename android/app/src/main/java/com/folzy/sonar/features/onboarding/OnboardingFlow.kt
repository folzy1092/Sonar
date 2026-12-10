package com.folzy.sonar.features.onboarding

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.onboarding.OnboardingCore.Step
import com.folzy.sonar.core.onboarding.OnboardingStore
import com.folzy.sonar.features.account.AuthPrimaryButton
import com.folzy.sonar.features.account.AuthSecondaryButton
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.delay

// Первый запуск на Android (docs/ONBOARDING.md §2 шаги 1–2, §3) — порт `ios/Sonar/Features/Onboarding/OnboardingView.swift`:
// поток вместо прежних ворот входа. `RootScreen` показывает его, пока `OnboardingStore.step` — «аккаунт», «сервис» или «считаю»
// (`OnboardingFlowLogic.isOpen`); на остальных шагах — обычное приложение. Какой шаг и показывать ли вообще, решает ядро.
// Подсказки (шаг 3) здесь не рисуются: на них поток просто закрывается. Предложение «Показать, что где?» для старого аккаунта —
// `OnboardingOffer`, плашка над нижней панелью.
// Отличия от iPhone: поток не лежит поверх приложения, а заменяет его (приложение под ним не нужно и не должно ходить в сеть до
// входа); «считаю» без приложения за спиной.

internal val ContentMaxWidth = 520.dp
private val OfferMaxWidth = 420.dp
private val DotSize = Sp.s2
private val DotWide = Sp.s5
private val DotGap = Sp.s2
private val DotsTop = Sp.s3
private val DotsBottom = Sp.s1
private const val DOT_PAST_ALPHA = 0.5f
private const val DOT_FUTURE_ALPHA = 0.2f
private const val STEP_SLIDE_DIVISOR = 4

/** Поток первого запуска на весь экран: точки прогресса и экран шага. [step] — `OnboardingStore.step` (шаг 1, 2 или `null`). */
@Composable
fun OnboardingFlow(store: OnboardingStore, step: Step?, modifier: Modifier = Modifier) {
    val state by store.state.collectAsState()
    val screen = OnboardingFlowLogic.screen(step, state.waitingSync)
    Column(modifier.fillMaxSize().background(Theme.background).safeDrawingPadding()) {
        OnboardingDots(screen.dot)
        AnimatedContent(
            targetState = screen,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            transitionSpec = {
                // шаг уходит влево, следующий приходит справа
                (fadeIn() + slideInHorizontally { it / STEP_SLIDE_DIVISOR }) togetherWith
                    (fadeOut() + slideOutHorizontally { -it / STEP_SLIDE_DIVISOR })
            },
            label = "onboarding-step",
        ) { shown ->
            when (shown) {
                OnboardingScreen.Account -> OnboardingAccountStep()
                OnboardingScreen.Service -> OnboardingServiceStep(store)
                OnboardingScreen.Checking -> OnboardingChecking()
            }
        }
    }
}

/** Три точки сверху: текущая вытянута в капсулу, пройденные светлее будущих. */
@Composable
private fun OnboardingDots(current: Int) {
    val label = t("Шаг {n} из {total}", mapOf("n" to "${current + 1}", "total" to "${OnboardingFlowLogic.DOT_COUNT}"))
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = DotsTop, bottom = DotsBottom)
            .semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(DotGap, Alignment.CenterHorizontally),
    ) {
        repeat(OnboardingFlowLogic.DOT_COUNT) { index ->
            val width by animateDpAsState(if (index == current) DotWide else DotSize, label = "dot-width")
            val alpha = when {
                index == current -> 1f
                index < current -> DOT_PAST_ALPHA
                else -> DOT_FUTURE_ALPHA
            }
            Box(Modifier.size(width = width, height = DotSize).background(Theme.text.copy(alpha = alpha), CircleShape))
        }
    }
}

/** «Проверяю входы…»: входы с другого устройства приезжают первым обменом. Надпись — через 0,4 с: быстрый ответ не мигает. */
@Composable
private fun OnboardingChecking() {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(OnboardingFlowLogic.CHECKING_DELAY_MS)
        visible = true
    }
    val alpha by animateFloatAsState(if (visible) 1f else 0f, label = "checking-alpha")
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.alpha(alpha),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Sp.s3),
        ) {
            CircularProgressIndicator(Modifier.size(IconSize.l), color = Theme.textSecondary, strokeWidth = Line.strong)
            Text(t("Проверяю входы…"), style = TypeScale.small.style(), color = Theme.textSecondary)
        }
    }
}

/**
 * Перечитывает сервисы в `OnboardingStore` по одному запросу за раз ([OnboardingRefresher]): при появлении и после входа,
 * когда сервисы поменялись (подключил сам или пришёл вход с другого устройства), когда выключили офлайн-режим. Бан и проверка
 * сервера остаются в `AccountStore` / `SonarApp`.
 */
@Composable
fun OnboardingRefreshEffect(store: OnboardingStore) {
    val refresher = remember(store) { OnboardingRefresher(store::refresh) }
    LaunchedEffect(refresher) { refresher.run() }
    val signedIn = SonarApp.account.state.collectAsState().value is AccountState.SignedIn
    val offline by OfflineFlag.state.collectAsState()
    val status by SonarApp.music.status.collectAsState()
    // офлайн-режим сеть не трогает — читать входы не нужно, вернёмся к этому при выходе из него
    LaunchedEffect(signedIn, offline, status) { if (signedIn && !offline) refresher.kick() }
}

/**
 * Старому аккаунту, у которого сервис уже есть: «Показать, что где?» — «Не надо» (поток пройден) / «Показать». Плашка над нижней
 * панелью, появляется не сразу: шаг 2 ещё закрывается. «Показать» — шаг «подсказки» (`OnboardingTips`): корень сам переводит на
 * Главную. Пока поверх приложения плеер, клавиатура, лист меню или всплывашка обновления, плашки нет (`tipsBlocked` корня).
 */
@Composable
fun OnboardingOffer(store: OnboardingStore, modifier: Modifier = Modifier) {
    var ready by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(OnboardingFlowLogic.OFFER_DELAY_MS)
        ready = true
    }
    AnimatedVisibility(ready, modifier = modifier, enter = fadeIn() + slideInVertically { it }, exit = fadeOut()) {
        val shape = RoundedCornerShape(Theme.cardRadius)
        Column(
            Modifier
                .widthIn(max = OfferMaxWidth)
                .fillMaxWidth()
                .background(Theme.background, shape)
                .background(Theme.plate, shape)
                .border(Line.hair, Theme.line, shape)
                .padding(Sp.s4),
            verticalArrangement = Arrangement.spacedBy(Sp.s3),
        ) {
            Text(t("Показать, что где?"), style = TypeScale.sub.style(), color = Theme.text)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                AuthSecondaryButton(t("Не надо"), onClick = store::declineOffer, modifier = Modifier.weight(1f))
                AuthPrimaryButton(t("Показать"), onClick = store::acceptOffer, modifier = Modifier.weight(1f))
            }
        }
    }
}

/** Текстовая ссылка под кнопками («Слушать офлайн без входа», «Позже»); слева необязательный значок. */
@Composable
internal fun OnboardingTextLink(title: String, onClick: () -> Unit, modifier: Modifier = Modifier, @DrawableRes icon: Int? = null) {
    Row(
        modifier
            .heightIn(min = Ctl.l)
            .pressable(scale = 0.95f, onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(painterResource(icon), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(IconSize.m))
            Box(Modifier.size(Sp.s2))
        }
        Text(
            text = title,
            style = TypeScale.small.style(FontWeight.Medium),
            color = Theme.textSecondary,
            textAlign = TextAlign.Center,
        )
    }
}

/** Выход из потока, пока не вошёл: офлайн-режим сам прячет поток (правило ядра `startStep`). */
internal fun listenOffline() {
    SonarApp.offline.set(true)
}

/** Высота полосы между краем экрана и контентом шага — общая для шагов 1 и 2. */
internal val StepTop: Dp = Sp.s5

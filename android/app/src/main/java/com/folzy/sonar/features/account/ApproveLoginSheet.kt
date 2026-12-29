package com.folzy.sonar.features.account

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.AccountStore
import com.folzy.sonar.core.account.AuthLinkInfo
import com.folzy.sonar.core.account.DevicePlatform
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.settings.AccountSettingsText
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Окно «Авторизация в аккаунт» — порт `ApproveLoginSheet.swift` (BOT.md §3, «Окно подтверждения»): кто-то открыл быструю
// ссылку `sonar://auth/<code>` — бот или новое устройство просит доступ. По центру, мимо не закрывается (ни касанием, ни
// «Назад») — только кнопками. «Разрешить» первые 3 секунды неактивна: отсчёт и заливка слева направо до белого. Логика —
// `ApproveLoginLogic.kt`. Показывать поверх всего, пока `AccountStore.pendingApproval != null` — `ApproveLoginHost`.

private val CardRadius = 26.dp
private val CardPadding = 22.dp
private val CardMaxWidth = 440.dp
private val AllowHeight = 52.dp
private val RejectHeight = 50.dp
private val TitleIcon = 22.dp
private val RequesterIcon = 20.dp
private val SpinnerSide = 28.dp
private val LoadingHeight = 60.dp
private const val TICK_MS = 250L
private const val EXPIRED_ALPHA = 0.4f
private const val ALLOW_BASE_ALPHA = 0.6f
private const val WARNING_TEXT = "Если тебе прислали эту ссылку и просят нажать — не разрешай. Так получают доступ к чужим аккаунтам."

/** Окно подтверждения поверх экрана: есть код в `pendingApproval` — показываем. Код сменился — окно новое (свой отсчёт). */
@Composable
fun ApproveLoginHost(account: AccountStore = SonarApp.account) {
    val code by account.pendingApproval.collectAsState()
    code?.let { current -> key(current) { ApproveLoginSheet(current, account) } }
}

@Composable
fun ApproveLoginSheet(code: String, account: AccountStore) {
    var info by remember(code) { mutableStateOf<AuthLinkInfo?>(null) }
    var loadError by remember(code) { mutableStateOf<String?>(null) }
    var shownAt by remember(code) { mutableLongStateOf(System.currentTimeMillis()) }
    var now by remember(code) { mutableLongStateOf(System.currentTimeMillis()) }
    var busy by remember(code) { mutableStateOf(false) }
    var actionError by remember(code) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val state by account.state.collectAsState()
    val username = (state as? AccountState.SignedIn)?.user?.username.orEmpty()

    LaunchedEffect(code) {
        try {
            info = account.linkInfo(code)
            shownAt = System.currentTimeMillis()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            loadError = AccountSettingsText.errorText(error)
        }
    }
    // отсчёт и срок ссылки — по часам, раз в четверть секунды, как `TimelineView` на iPhone
    LaunchedEffect(code) {
        while (true) {
            now = System.currentTimeMillis()
            delay(TICK_MS)
        }
    }

    val view = ApproveView(info = info, shownAt = shownAt, now = now, busy = busy)

    fun decide(approve: Boolean) {
        // ошибка загрузки или ссылка истекла — «Отклонить» просто закрывает окно, без запроса
        if (!approve && view.rejectJustCloses) {
            account.dismissApproval()
            return
        }
        busy = true
        actionError = null
        scope.launch {
            try {
                if (approve) account.approve(code) else account.reject(code)
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                actionError = AccountSettingsText.errorText(error)
                if (!approve) account.dismissApproval()
            } finally {
                busy = false
            }
        }
    }

    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false),
    ) {
        // касания сквозь чужое окно (оверлей поверх) не принимаем: иначе «Разрешить» можно нажать вслепую (tapjacking)
        LocalView.current.filterTouchesWhenObscured = true
        ApproveCard(
            view = view,
            username = username,
            loadError = loadError,
            actionError = actionError,
            onAllow = { decide(approve = true) },
            onReject = { decide(approve = false) },
        )
    }
}

@Composable
private fun ApproveCard(
    view: ApproveView,
    username: String,
    loadError: String?,
    actionError: String?,
    onAllow: () -> Unit,
    onReject: () -> Unit,
) {
    val shape = RoundedCornerShape(CardRadius)
    Column(
        Modifier
            .padding(horizontal = Sp.gutter)
            .widthIn(max = CardMaxWidth)
            .fillMaxWidth()
            .clip(shape)
            .background(Theme.raised, shape)
            .border(1.dp, Theme.line, shape)
            .padding(CardPadding),
        verticalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            Icon(painterResource(R.drawable.ic_user_security_fill), contentDescription = null, tint = Theme.danger, modifier = Modifier.size(TitleIcon))
            Text(t("Авторизация в аккаунт"), style = TypeScale.sub.style(FontWeight.Bold), color = Theme.danger)
        }
        val info = view.info
        when {
            info != null -> RequesterBlock(view, info, username)
            loadError != null -> AuthError(loadError)
            else -> Box(Modifier.fillMaxWidth().height(LoadingHeight), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Theme.textSecondary, strokeWidth = 2.dp, modifier = Modifier.size(SpinnerSide))
            }
        }
        Text(t(WARNING_TEXT), style = TypeScale.meta.style(), color = Theme.textTertiary)
        if (actionError != null) AuthError(actionError)
        Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
            AllowButton(view, onAllow)
            RejectButton(view, onReject)
        }
    }
}

/** Кто просит доступ и сколько ссылке жить. */
@Composable
private fun RequesterBlock(view: ApproveView, info: AuthLinkInfo, username: String) {
    val account = t("Разрешить доступ к аккаунту")
    val forWord = t("для:")
    Text(
        text = buildAnnotatedString {
            append("$account ")
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("@$username") }
            append(" $forWord")
        },
        style = TypeScale.body.style(),
        color = Theme.text,
    )
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Icon(painterResource(requesterIcon(info.requester)), contentDescription = null, tint = Theme.text, modifier = Modifier.size(RequesterIcon))
        Text(info.requester.name, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
    }
    val locale = Locale.forLanguageTag(I18n.lang.code)
    Text(
        text = ApproveLoginLogic.statusLine(view, locale) { key, params -> t(key, params) },
        style = TypeScale.small.style(mono = true),
        color = if (view.expired) Theme.danger else Theme.textSecondary,
    )
}

@DrawableRes
private fun requesterIcon(requester: AuthLinkInfo.Requester): Int = when {
    requester.kind == AuthLinkInfo.Requester.Kind.Telegram -> R.drawable.ic_telegram_fill
    requester.platform == DevicePlatform.Windows || requester.platform == DevicePlatform.MacOS -> R.drawable.ic_computer_fill
    requester.platform == DevicePlatform.Browser -> R.drawable.ic_globe_fill
    else -> R.drawable.ic_cellphone_fill
}

/** Чёрный текст на белом; до конца отсчёта — светлая (60 % белого) с заливкой слева направо. */
@Composable
private fun AllowButton(view: ApproveView, onClick: () -> Unit) {
    // заливка идёт ровно 3 секунды с момента, когда пришли сведения о запросе
    val fill by animateFloatAsState(
        targetValue = if (view.info != null) 1f else 0f,
        animationSpec = tween(durationMillis = ApproveLoginLogic.DELAY_MS.toInt(), easing = LinearEasing),
        label = "allowFill",
    )
    val hint = t("Станет активной через 3 секунды")
    Box(
        Modifier
            .fillMaxWidth()
            .height(AllowHeight)
            .graphicsLayer { alpha = if (view.expired) EXPIRED_ALPHA else 1f }
            .clip(CircleShape)
            .background(Color.White.copy(alpha = ALLOW_BASE_ALPHA))
            .pressable(scale = 0.97f, enabled = view.canAllow, onClick = onClick)
            .semantics { if (!view.canAllow) stateDescription = hint },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .fillMaxWidth(fill.coerceIn(0f, 1f))
                .height(AllowHeight)
                .background(Color.White),
        )
        Text(
            text = ApproveLoginLogic.allowTitle(view) { key, params -> t(key, params) },
            style = TypeScale.body.style(FontWeight.SemiBold, mono = true),
            color = Color.Black,
            maxLines = 1,
        )
    }
}

@Composable
private fun RejectButton(view: ApproveView, onClick: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(RejectHeight)
            .border(1.dp, Theme.text.copy(alpha = 0.35f), CircleShape)
            .pressable(scale = 0.97f, enabled = view.canReject, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(t("Отклонить"), style = TypeScale.body.style(FontWeight.Medium), color = Theme.text, maxLines = 1)
    }
}

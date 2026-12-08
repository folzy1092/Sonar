package com.folzy.sonar.features.account

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.account.BanInfo
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.util.Locale

// Детали ворот входа: поле с подписью, кнопки, плашка блокировки, ошибка. Вид — как остальные экраны Android
// (`Theme`, `Ctl`, `TypeScale`): плоские капсулы без градиентов и украшений.

private const val FIELD_ALPHA = 0.92f
private const val DISABLED_ALPHA = 0.4f
private const val BAN_FILL_ALPHA = 0.12f
private const val BAN_STROKE_ALPHA = 0.4f
private val FieldInset = 18.dp
private val BanRadius = 16.dp
private val BanPadding = 16.dp
private val SpinnerSize = 18.dp
private val SpinnerStroke = 2.dp

/**
 * Поле формы: подпись над полем (не плейсхолдер вместо подписи), под ним — [problem], если есть.
 * [onBlur] — фокус ушёл с поля (формы показывают ошибки поля после ухода, а не на каждой букве).
 */
@Composable
fun AccountField(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    secure: Boolean = false,
    problem: String? = null,
    imeAction: ImeAction = ImeAction.Next,
    onImeAction: () -> Unit = {},
    enabled: Boolean = true,
    focusRequester: FocusRequester? = null,
    onBlur: () -> Unit = {},
) {
    var hadFocus by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
        Text(title, style = TypeScale.small.style(FontWeight.Medium), color = Theme.textSecondary, maxLines = 1)
        Box(
            Modifier
                .fillMaxWidth()
                .height(Ctl.l)
                .background(Theme.raised.copy(alpha = if (enabled) FIELD_ALPHA else DISABLED_ALPHA), CircleShape)
                .then(if (problem != null) Modifier.border(BorderStroke(1.dp, Theme.danger.copy(alpha = BAN_STROKE_ALPHA)), CircleShape) else Modifier)
                .padding(horizontal = FieldInset),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                singleLine = true,
                textStyle = TypeScale.body.style().copy(color = Theme.text),
                cursorBrush = SolidColor(Theme.accent),
                visualTransformation = if (secure) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = if (secure) KeyboardType.Password else KeyboardType.Ascii,
                    imeAction = imeAction,
                ),
                keyboardActions = KeyboardActions(onNext = { onImeAction() }, onDone = { onImeAction() }, onGo = { onImeAction() }),
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                    .onFocusChanged {
                        if (it.isFocused) hadFocus = true else if (hadFocus) onBlur()
                    },
            )
        }
        if (problem != null) {
            Text(problem, style = TypeScale.meta.style(), color = Theme.danger, modifier = Modifier.padding(horizontal = Sp.s2))
        }
    }
}

/** Главная кнопка формы — капсула акцента; пока [busy], на ней индикатор. Неактивна — тусклая и не нажимается. */
@Composable
fun AuthPrimaryButton(title: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false) {
    Row(
        modifier
            .fillMaxWidth()
            .height(Ctl.l)
            .graphicsLayer { alpha = if (enabled || busy) 1f else DISABLED_ALPHA }
            .pressable(scale = 0.97f, enabled = enabled && !busy, onClick = onClick)
            .background(Theme.accent, CircleShape),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(SpinnerSize),
                color = Theme.accentInk,
                strokeWidth = SpinnerStroke,
            )
        }
        Text(
            text = title,
            style = TypeScale.body.style(FontWeight.SemiBold),
            color = Theme.accentInk,
            maxLines = 1,
            modifier = Modifier.padding(start = if (busy) Sp.s2 else 0.dp),
        )
    }
}

/** Вторая кнопка: поверхность с тонкой рамкой; слева необязательный значок. */
@Composable
fun AuthSecondaryButton(title: String, onClick: () -> Unit, modifier: Modifier = Modifier, @DrawableRes icon: Int? = null) {
    Row(
        modifier
            .fillMaxWidth()
            .height(Ctl.l)
            .pressable(scale = 0.97f, onClick = onClick)
            .background(Theme.card, CircleShape)
            .border(BorderStroke(1.dp, Theme.line), CircleShape),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(painterResource(icon), contentDescription = null, tint = Theme.text, modifier = Modifier.size(20.dp))
        }
        Text(
            text = title,
            style = TypeScale.body.style(FontWeight.Medium),
            color = Theme.text,
            maxLines = 1,
            modifier = Modifier.padding(start = if (icon != null) Sp.s2 else 0.dp),
        )
    }
}

/** Текстовая ссылка под формой («Назад», «Создать аккаунт»). */
@Composable
fun AuthTextLink(title: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Text(
        text = title,
        style = TypeScale.body.style(FontWeight.Medium),
        color = Theme.textSecondary,
        maxLines = 1,
        modifier = modifier.pressable(scale = 0.95f, onClick = onClick).padding(vertical = Sp.s3, horizontal = Sp.s1),
    )
}

/** Ошибка формы входа — красным текстом. */
@Composable
fun AuthError(text: String, modifier: Modifier = Modifier) {
    Text(text, style = TypeScale.small.style(), color = Theme.danger, modifier = modifier.fillMaxWidth())
}

/** «Учётная запись заблокирована»: срок и причина из ответа сервера; вход в другой аккаунт остаётся возможным. */
@Composable
fun BanNotice(ban: BanInfo, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(BanRadius)
    val locale: Locale = I18n.lang.locale()
    Column(
        modifier
            .fillMaxWidth()
            .background(Theme.danger.copy(alpha = BAN_FILL_ALPHA), shape)
            .border(BorderStroke(1.dp, Theme.danger.copy(alpha = BAN_STROKE_ALPHA)), shape)
            .padding(BanPadding),
        verticalArrangement = Arrangement.spacedBy(Sp.s1),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            Icon(painterResource(R.drawable.ic_shield_fill), contentDescription = null, tint = Theme.danger, modifier = Modifier.size(20.dp))
            Text(t(AuthGateText.BANNED), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.danger)
        }
        Text(AuthGateText.banTerm(ban, locale), style = TypeScale.small.style(), color = Theme.text)
        AuthGateText.banReason(ban)?.let { Text(it, style = TypeScale.small.style(), color = Theme.text) }
        Text(
            t("Если это ошибка — напиши в @SonarMusicApp."),
            style = TypeScale.meta.style(),
            color = Theme.textSecondary,
            modifier = Modifier.padding(top = Sp.s1),
        )
    }
}

private fun com.folzy.sonar.core.i18n.Lang.locale(): Locale = Locale.forLanguageTag(code)

/** Открыть адрес во внешнем приложении (Telegram, браузер); некому открыть — тихо ничего, ссылку можно скопировать. */
fun openExternal(context: Context, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
    }
}

fun copyToClipboard(context: Context, text: String) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    manager.setPrimaryClip(ClipData.newPlainText("Sonar", text))
}

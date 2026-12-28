package com.folzy.sonar.features.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Кирпичики экранов настроек — как `SettingsKit.swift` iPhone: раздел (серый заголовок над карточкой), строка-кнопка
// 52 pt, разделитель, строка-ссылка со значком и ›, подсказка. Свои, пока общих компонентов настроек на Android нет.

/** Высота строки-кнопки и поля: как `minHeight: 52` на iPhone. */
private val RowHeight = 52.dp
private val LinkRowHeight = 58.dp
private val IconSide = 24.dp
private const val DISABLED_ALPHA = 0.5f

/** Раздел: серый заголовок над карточкой, под ней — пояснение. */
@Composable
internal fun SettingsSection(
    title: String?,
    modifier: Modifier = Modifier,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        if (title != null) {
            Text(
                text = title,
                style = TypeScale.small.style(FontWeight.Medium),
                color = Theme.textSecondary,
                modifier = Modifier.padding(start = Sp.s1),
            )
        }
        SettingsCard(content = content)
        if (footer != null) {
            Text(
                text = footer,
                style = TypeScale.meta.style(),
                color = Theme.textTertiary,
                modifier = Modifier.padding(horizontal = Sp.s1),
            )
        }
    }
}

@Composable
internal fun SettingsCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(Theme.cardRadius)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Theme.card, shape)
            .border(BorderStroke(1.dp, Theme.line), shape),
        content = content,
    )
}

@Composable
internal fun RowDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = Sp.s4)
            .height(1.dp)
            .background(Theme.line),
    )
}

/** Строка-кнопка на всю ширину карточки: текст по центру, акцентом; `busy` — крутилка слева от текста. */
@Composable
internal fun ActionRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false,
    color: Color = Theme.accent,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = RowHeight)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = Sp.s4),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) {
            CircularProgressIndicator(color = color, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
            Box(Modifier.width(Sp.s2))
        }
        Text(
            text = title,
            style = TypeScale.body.style(FontWeight.SemiBold),
            color = if (enabled) color else Theme.textTertiary,
        )
    }
}

/** Строка раздела: значок, название, значение справа и ›. */
@Composable
internal fun LinkRow(
    @DrawableRes icon: Int,
    title: String,
    value: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = LinkRowHeight)
            .clickable(onClick = onClick)
            .padding(horizontal = Sp.s4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(IconSide))
        Text(
            text = title,
            style = TypeScale.body.style(),
            color = Theme.text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (value != null) Box(Modifier.weight(0.65f)) {
                Text(
                    text = value,
                    style = TypeScale.small.style(),
                    color = Theme.textTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
        }
        Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, tint = Theme.textTertiary, modifier = Modifier.size(IconSide))
    }
}

/** Одна строка ввода внутри карточки: моноширинный текст, подсказка серым; `secret` — точки вместо символов. */
@Composable
internal fun FieldRow(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    secret: Boolean = false,
    enabled: Boolean = true,
) {
    val style = TypeScale.body.style().copy(fontFamily = FontFamily.Monospace, color = Theme.text)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        textStyle = style,
        cursorBrush = SolidColor(Theme.accent),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        // ключи и токены: без заглавных, без подсказок и автоисправления; секрет — клавиатура «пароль» (не запоминает слова)
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = if (secret) KeyboardType.Password else KeyboardType.Ascii,
        ),
        modifier = modifier.fillMaxWidth(),
        decorationBox = { inner ->
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = RowHeight)
                    .padding(horizontal = Sp.s4),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) Text(placeholder, style = style.copy(color = Theme.textTertiary))
                inner()
            }
        },
    )
}

/** Подсказка в карточке: значок и текст (`HintCard` iPhone). */
@Composable
internal fun HintCard(@DrawableRes icon: Int, text: String, modifier: Modifier = Modifier) {
    SettingsCard(modifier = modifier) {
        Row(
            Modifier.padding(Sp.s4),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        ) {
            Icon(painterResource(icon), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(IconSide))
            Text(text, style = TypeScale.small.style(), color = Theme.textSecondary)
        }
    }
}

/** Недоступное (офлайн): половинная яркость, как `.opacity(0.5)` на iPhone. */
internal fun Modifier.dimmed(on: Boolean): Modifier = if (on) alpha(DISABLED_ALPHA) else this

@Composable
internal fun SearchLinkRow(@DrawableRes icon: Int, title: String, path: String, query: String, open: () -> Unit) {
    val label = androidx.compose.ui.text.buildAnnotatedString {
        append(title)
        for (range in highlightRanges(title, query)) {
            addStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.Bold), range.first, range.last + 1)
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = LinkRowHeight).clickable(onClick = open)
        .padding(horizontal = Sp.s4, vertical = Sp.s2), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s4)) {
        Icon(painterResource(icon), null, Modifier.size(IconSide), tint = Theme.textSecondary)
        Column(Modifier.weight(1f)) {
            Text(label, style = TypeScale.body.style(), color = Theme.text)
            Text(path, style = TypeScale.small.style(), color = Theme.textSecondary)
        }
        Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(IconSide), tint = Theme.textTertiary)
    }
}

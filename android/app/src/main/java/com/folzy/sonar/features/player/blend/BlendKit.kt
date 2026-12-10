package com.folzy.sonar.features.player.blend

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Общие детали листов сведения: карточка, плитка-выбор, подпись, переключатель с пояснением. Вид — как в `SoundSheet`
// (карточка светлее фона на 6 %, плитки-капсулы), iPhone — те же размеры в `BlendSheet.swift`.

private val CardRadius = 18.dp
private val PillHeight = 38.dp
private const val CARD_ALPHA = 0.06f
private const val PILL_ALPHA = 0.08f
private const val DISABLED_ALPHA = 0.4f

/** Карточка листа: тонкий светлый фон, внутри — столбец. */
@Composable
internal fun BlendCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .background(Theme.text.copy(alpha = CARD_ALPHA), RoundedCornerShape(CardRadius))
            .padding(Sp.s4),
        verticalArrangement = Arrangement.spacedBy(Sp.s3),
        content = content,
    )
}

@Composable
internal fun BlendLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.textSecondary, modifier = modifier)
}

/** Плитка-выбор: выбранная — светлая капсула, остальные — тусклые. */
@Composable
internal fun BlendPill(title: String, selected: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier
            .heightIn(min = PillHeight)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .pressable(scale = 0.92f, enabled = enabled, onClick = onClick)
            .background(if (selected) Theme.text else Theme.text.copy(alpha = PILL_ALPHA), CircleShape)
            .padding(horizontal = Sp.s2),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            title,
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = if (selected) Theme.accentInk else Theme.text,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}

/** Переключатель с названием и пояснением мелко. */
@Composable
internal fun BlendToggle(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text)
            Text(subtitle, style = TypeScale.meta.style(), color = Theme.textSecondary)
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Theme.accentInk,
                checkedTrackColor = Theme.accent,
                checkedBorderColor = Theme.accent,
                uncheckedThumbColor = Theme.textSecondary,
                uncheckedTrackColor = Theme.raisedHigh,
                uncheckedBorderColor = Theme.raisedHigh,
            ),
        )
    }
}

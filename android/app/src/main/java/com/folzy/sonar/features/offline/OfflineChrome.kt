package com.folzy.sonar.features.offline

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Плашки офлайна (`OfflineChrome.swift` iPhone): капсула «Офлайн» над нижней панелью, пока режим включён (тап выключает),
// и «Сеть пропала» с кнопкой включить режим (`general.offline_suggest`). Позицию задаёт корень приложения.

private val PillIcon = 14.dp
private val CloseBox = 28.dp
private val CloseIcon = 16.dp

/** Капсула «Офлайн»: видно, почему половины медиатеки нет. Тап выключает режим. */
@Composable
fun OfflinePill(modifier: Modifier = Modifier) {
    val label = t("Выключить офлайн-режим")
    Row(
        modifier
            .pressable(scale = 0.94f, onClick = { SonarApp.offline.set(false) })
            .semantics { contentDescription = label }
            .background(Theme.raisedHigh, CircleShape)
            .border(BorderStroke(1.dp, Theme.line), CircleShape)
            .padding(horizontal = Sp.s3, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_cloud_off), contentDescription = null, tint = Theme.text, modifier = Modifier.size(PillIcon))
        Text(t("Офлайн"), style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1)
    }
}

/** «Сеть пропала» с кнопкой «Включить офлайн-режим»; закрывается только крестиком. */
@Composable
fun OfflineSuggestBanner(modifier: Modifier = Modifier) {
    val close = t("Закрыть")
    Row(
        modifier
            .fillMaxWidth()
            .background(Theme.raisedHigh, CircleShape)
            .border(BorderStroke(1.dp, Theme.line), CircleShape)
            .padding(start = Sp.s4, end = Sp.s2, top = Sp.s2, bottom = Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            t("Сеть пропала"),
            style = TypeScale.small.style(FontWeight.Medium),
            color = Theme.text,
            maxLines = 2,
            modifier = Modifier.weight(1f),
        )
        Text(
            t("Включить офлайн-режим"),
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = Theme.accent,
            modifier = Modifier.pressable(scale = 0.95f, onClick = { SonarApp.offline.set(true) }),
        )
        Box(
            Modifier
                .size(CloseBox)
                .pressable(scale = 0.9f, onClick = { SonarApp.offline.dismissSuggestion() })
                .semantics { contentDescription = close },
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_close), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(CloseIcon))
        }
    }
}

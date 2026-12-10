package com.folzy.sonar.features.player

import androidx.compose.foundation.background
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.remote.RemoteSyncPC
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.launch

// «Где играть» → синк с ПК по Wi‑Fi, пока не вошёл в аккаунт Sonar — порт `LANSyncCard` iPhone
// (`ios/Sonar/Features/Player/LANSyncCard.swift`): с каким ПК, когда последний раз, ошибка и кнопка «Синхронизировать».
// Показывается, только когда синк идёт с этим ПК (`DevicePickerLogic.syncCardPc`). **Менять в обоих местах: iOS, Android.**

private val CardPadding = Sp.s4
private val ButtonHeight = 38.dp
private val ButtonSpinner = 18.dp
private const val DISABLED_ALPHA = 0.5f

/** Подложка карточки листа «Где играть»: заголовок 13, то, что внутри, и мелкая приписка. */
@Composable
internal fun DeviceCard(title: String, note: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .background(Theme.card, RoundedCornerShape(Theme.cardRadius))
            .padding(CardPadding),
        verticalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        Text(title, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.textSecondary)
        content()
        Text(note, style = TypeScale.meta.style(), color = Theme.textTertiary)
    }
}

/** Строка карточки: статус слева, кнопка-капсула справа ([busy] — вместо названия крутится колесо). */
@Composable
internal fun DeviceCardRow(status: String, isError: Boolean, buttonTitle: String, busy: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = status,
            style = TypeScale.small.style(if (isError) FontWeight.Medium else FontWeight.Normal),
            color = if (isError) Theme.danger else Theme.text,
            modifier = Modifier.weight(1f),
        )
        Box(
            Modifier
                .heightIn(min = ButtonHeight)
                .graphicsLayer { alpha = if (busy) DISABLED_ALPHA else 1f }
                .pressable(enabled = !busy, onClick = onClick)
                .background(Theme.accent, CircleShape)
                .padding(horizontal = Sp.s3 + 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(ButtonSpinner), color = Theme.accentInk, strokeWidth = 2.dp)
            } else {
                Text(buttonTitle, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.accentInk, maxLines = 1)
            }
        }
    }
}

@Composable
fun LANSyncCard(pc: RemoteSyncPC, modifier: Modifier = Modifier) {
    val status by SonarApp.sync.status.collectAsState()
    val scope = rememberCoroutineScope()
    // «5 мин назад» считаем от момента, когда статус сменился: как на iPhone, без собственных часов
    val text = remember(status) { SyncCardLogic.status(status, System.currentTimeMillis()) }
    DeviceCard(
        title = SyncCardLogic.title(pc),
        note = t("Без входа в аккаунт Sonar лайки и настройки синхронизируются с этим ПК по Wi‑Fi"),
        modifier = modifier,
    ) {
        DeviceCardRow(
            status = text,
            isError = SyncCardLogic.isError(status),
            buttonTitle = t("Синхронизировать"),
            busy = status.syncing,
            onClick = { scope.launch { SonarApp.sync.syncNow() } },
        )
    }
}

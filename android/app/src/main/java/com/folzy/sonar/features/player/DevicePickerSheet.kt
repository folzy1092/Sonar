package com.folzy.sonar.features.player

import com.folzy.sonar.playback.privateListening
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.RemoteGraph
import com.folzy.sonar.app.lanPcId
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.remote.RemotePhase
import com.folzy.sonar.core.remote.RemoteSyncPC
import com.folzy.sonar.core.remote.RemoteUiState
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// «Где играть» (значок устройства в плеере и пункт «Устройства» в меню трека) — порт `DevicePickerSheet` iPhone
// (`ios/Sonar/Features/Player/DevicePickerSheet.swift`): этот телефон или Sonar на ПК в той же сети Wi-Fi (пульт, `RemoteController`).
// ПК находятся сами (NSD); первый раз — код с экрана ПК («Система → Пульт → Привязать iPhone»). Звук остаётся на ПК, телефон только
// управляет. Ниже — карточки синка по Wi‑Fi и файлов с ПК. **Менять в обоих местах: iOS, Android.** Отличие: QR-ссылку системной
// камерой телефон не разбирает, поэтому подсказка про неё убрана; вставки QR в этом листе, как и на iPhone, нет.

private val RowIconSide = 44.dp
private val RowIcon = 22.dp
private val CodeFieldHeight = 56.dp
private val CodeCorner = 14.dp
private val CodeDigitsSp = 28.sp
private const val CODE_SPACING_SP = 6f
private const val DISABLED_ALPHA = 0.5f

/** Право на локальную сеть, runtime с Android 17 (API 37). */
private const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
private const val LOCAL_NETWORK_SDK = 37

/** Просить право надо только на Android 17+ и только если его ещё нет; ниже — локальная сеть открыта и так. */
internal fun mustAskLocalNetwork(sdk: Int, granted: Boolean): Boolean = sdk >= LOCAL_NETWORK_SDK && !granted

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicePickerSheet(onDismiss: () -> Unit) {
    val controller = RemoteGraph.controller
    val ui by controller.ui.collectAsState()
    val context = LocalContext.current
    // Android 17+: без права «локальная сеть» система режет поиск и подключение к ПК; отказ — ядро само покажет, что поиск не работает
    var localNetworkDenied by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        localNetworkDenied = !granted
        controller.startBrowsing()
        controller.reconnectIfNeeded()
    }
    // поиск ПК идёт, пока лист открыт; по закрытии — останавливаем (экономим радио)
    DisposableEffect(controller) {
        val granted = ContextCompat.checkSelfPermission(context, LOCAL_NETWORK_PERMISSION) == PackageManager.PERMISSION_GRANTED
        if (mustAskLocalNetwork(Build.VERSION.SDK_INT, granted)) {
            permission.launch(LOCAL_NETWORK_PERMISSION)
        } else {
            controller.startBrowsing()
            controller.reconnectIfNeeded()
        }
        onDispose { controller.stopBrowsing() }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = Sp.gutter)
                .padding(bottom = Sp.s5),
            verticalArrangement = Arrangement.spacedBy(Sp.s2),
        ) {
            Text(
                t("Где играть"),
                style = TypeScale.h2.style(FontWeight.Bold),
                color = Theme.text,
                modifier = Modifier.padding(bottom = Sp.s1),
            )
            DevicePickerBody(ui, localNetworkDenied)
        }
    }
}

@Composable
private fun DevicePickerBody(ui: RemoteUiState, localNetworkDenied: Boolean) {
    val controller = RemoteGraph.controller
    DeviceRowView(R.drawable.ic_cellphone, DevicePickerLogic.phoneRow(ui)) { controller.useThisPhone() }
    if (privateListening.state.collectAsState().value.active) {
        Text(t("Приватный сеанс"), style = TypeScale.small.style(), color = Theme.textSecondary)
        DevicePickerCards(ui.phase)
        return
    }
    Row(Modifier.padding(top = Sp.s3), horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.CenterVertically) {
        Text(t("Компьютеры в сети"), style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.textSecondary)
        if (!ui.browseFailed && !localNetworkDenied) {
            CircularProgressIndicator(Modifier.size(SearchSpinner), color = Theme.textSecondary, strokeWidth = 2.dp)
        }
    }
    val computers = DevicePickerLogic.computers(ui.target, ui.pcs)
    if (computers.isEmpty()) {
        Text(
            DevicePickerLogic.hint(ui.browseFailed, localNetworkDenied),
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
            modifier = Modifier.padding(vertical = Sp.s1),
        )
    }
    for (pc in computers) {
        DeviceRowView(R.drawable.ic_computer, DevicePickerLogic.pcRow(pc, ui)) { controller.choose(pc) }
    }
    if (DevicePickerLogic.showsCodeEntry(ui)) CodeEntry(ui)
    DevicePickerCards(ui.phase)
}

/** Что знает связка ключей про ПК: Keystore читаем на IO и заново, когда телефон привязался или обмен кончился. */
private data class VaultInfo(val syncPC: RemoteSyncPC?, val hasKey: Boolean, val lanPcId: String?)

@Composable
private fun rememberVaultInfo(phase: RemotePhase, syncing: Boolean): State<VaultInfo> =
    produceState(VaultInfo(null, false, null), phase, syncing) {
        value = withContext(Dispatchers.IO) {
            val vault = RemoteGraph.vault
            val pc = vault.syncPC()
            val account = SonarApp.account
            val serverReady = account.serverEnabled && account.sessionToken != null
            VaultInfo(pc, pc != null && vault.hasKey(pc.id), lanPcId(serverReady, OfflineFlag.isOn, vault::syncPC, vault::hasKey))
        }
    }

/** Карточки синка по Wi‑Fi и файлов с ПК: видны, пока телефон привязан к ПК (условия — `DevicePickerLogic`). */
@Composable
private fun DevicePickerCards(phase: RemotePhase) {
    val sync by SonarApp.sync.status.collectAsState()
    val info by rememberVaultInfo(phase, sync.syncing)
    val syncPc = DevicePickerLogic.syncCardPc(info.syncPC, info.lanPcId)
    val filesPc = DevicePickerLogic.filesCardPc(info.syncPC, info.hasKey, OfflineFlag.isOn)
    if (syncPc != null) LANSyncCard(syncPc, Modifier.padding(top = Sp.s3))
    if (filesPc != null) PCFilesCard(filesPc, Modifier.padding(top = Sp.s3))
}

private val SearchSpinner = 14.dp

/** Строка устройства: круг со значком (у выбранного — акцент), название, статус, справа колесо или галочка. */
@Composable
private fun DeviceRowView(icon: Int, row: DeviceRow, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Theme.cardRadius)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (row.selected) Theme.accentSoft else Theme.card, shape)
            .pressable(onClick = onClick)
            .semantics { selected = row.selected }
            .padding(Sp.s3),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3 + 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(RowIconSide).background(if (row.selected) Theme.accent else Theme.card, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                tint = if (row.selected) Theme.accentInk else Theme.text,
                modifier = Modifier.size(RowIcon),
            )
        }
        Column(Modifier.weight(1f)) {
            Text(row.title, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!row.subtitle.isNullOrEmpty()) {
                Text(
                    row.subtitle,
                    style = TypeScale.small.style(),
                    color = if (row.selected) Theme.accent else Theme.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        when {
            row.busy -> CircularProgressIndicator(Modifier.size(RowIcon), color = Theme.text, strokeWidth = 2.dp)
            row.selected -> Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(RowIcon))
        }
    }
}

/** Код с экрана ПК: шесть цифр; набран целиком — уходит сам (как на iPhone), кнопка «Привязать» — на случай, если не ушёл. */
@Composable
private fun CodeEntry(ui: RemoteUiState) {
    var code by remember(ui.target?.id) { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val controller = RemoteGraph.controller
    LaunchedEffect(ui.target?.id) { focus.requestFocus() }
    val canSubmit = DevicePickerLogic.canSubmit(code, ui.phase)
    Column(
        Modifier
            .padding(top = Sp.s1)
            .fillMaxWidth()
            .background(Theme.card, RoundedCornerShape(Theme.cardRadius))
            .padding(Sp.s4),
        verticalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Text(t("Код с экрана ПК"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
        Text(DevicePickerLogic.codeHint(), style = TypeScale.meta.style(), color = Theme.textSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .weight(1f)
                    .height(CodeFieldHeight)
                    .background(Theme.raised, RoundedCornerShape(CodeCorner))
                    .padding(horizontal = Sp.s4),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (code.isEmpty()) {
                    Text("000000", style = CodeStyle, color = Theme.textTertiary)
                }
                BasicTextField(
                    value = code,
                    onValueChange = { typed ->
                        code = DevicePickerLogic.cleanCode(typed)
                        if (ui.phase != RemotePhase.Connecting) DevicePickerLogic.autoSubmit(typed)?.let(controller::submit)
                    },
                    singleLine = true,
                    textStyle = CodeStyle.copy(color = Theme.text),
                    cursorBrush = SolidColor(Theme.accent),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
            }
            Box(
                Modifier
                    .height(CodeFieldHeight)
                    .graphicsLayer { alpha = if (canSubmit) 1f else DISABLED_ALPHA }
                    .pressable(enabled = canSubmit) { controller.submit(code) }
                    .background(Theme.accent, RoundedCornerShape(CodeCorner))
                    .padding(horizontal = Sp.s4 + 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(t("Привязать"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.accentInk, maxLines = 1)
            }
        }
        ui.codeError?.let { Text(it, style = TypeScale.meta.style(FontWeight.Medium), color = Theme.danger) }
    }
}

private val CodeStyle = TypeScale.display.style(FontWeight.Bold, mono = true).copy(fontSize = CodeDigitsSp, letterSpacing = CODE_SPACING_SP.sp)

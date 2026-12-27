package com.folzy.sonar.features.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import com.folzy.sonar.BuildConfig
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.update.ChangeKind
import com.folzy.sonar.core.update.InstallOutcome
import com.folzy.sonar.core.update.InstallStage
import com.folzy.sonar.core.update.MergedChanges
import com.folzy.sonar.core.update.UpdateCounts
import com.folzy.sonar.core.update.UpdateHistoryEntry
import com.folzy.sonar.core.update.UpdateRelease
import com.folzy.sonar.core.update.UpdateStatus
import com.folzy.sonar.core.update.UpdateWhatsNew
import com.folzy.sonar.features.account.AuthPrimaryButton
import com.folzy.sonar.features.account.AuthSecondaryButton
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.launch

// «Обновление» (`UpdateView.swift` iPhone): текущая → новая версия, сколько функций и исправлений, главная кнопка, прогресс
// скачивания и «Что нового» по пропущенным выпускам. Открывается из всплывашки и из «Обновлений» в профиле. Подписи IPA и
// сертификата нет: «Обновить» качает APK и открывает системный установщик Android.

// 22 — как у всплывашки обновления; Theme.cardRadius (18) отличается на 4dp
private val CardRadius = 22.dp
// 18 — поле карточки, как у iPhone (`UpdateView.swift`); у `Sp` такого шага нет (s4 = 16)
private val CardPadding = 18.dp
private val StatusIconSide = 22.dp // как `.frame(width: 22)` строки статуса на iPhone
private val ProgressHeight = 6.dp // высота полосы, не отступ

/** Отступы списка экрана под шапку и панель: поле экрана + то, что заняла оболочка. */
@Composable
internal fun updateListPadding(contentPadding: PaddingValues): PaddingValues {
    val direction = LocalLayoutDirection.current
    return PaddingValues(
        start = Theme.gutter + contentPadding.calculateStartPadding(direction),
        end = Theme.gutter + contentPadding.calculateEndPadding(direction),
        top = Sp.s2 + contentPadding.calculateTopPadding(),
        bottom = contentPadding.calculateBottomPadding(),
    )
}

@Composable
fun UpdateScreen(contentPadding: PaddingValues, modifier: Modifier = Modifier) {
    val checker = SonarApp.updates
    val installer = SonarApp.installer
    val status by checker.status.collectAsState()
    val stage by installer.stage.collectAsState()
    val release = (status as? UpdateStatus.Available)?.release
    val row = UpdateUiLogic.stageRow(stage)
    LaunchedEffect(Unit) { if (checker.status.value == null) checker.check() }
    ResumeEffect()
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = updateListPadding(contentPadding),
        verticalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        item { VersionHeader(release) }
        item {
            when {
                row != null && release != null -> ProgressCard(row, stage, release)
                release != null -> AuthPrimaryButton(
                    title = t("Обновить до {label}", mapOf("label" to release.label)),
                    onClick = { installer.start(release) },
                )
                else -> StatusBlock()
            }
        }
        val whatsNew = release?.whatsNew.orEmpty()
        if (whatsNew.isNotEmpty()) item { WhatsNewCard(whatsNew) }
    }
}

/**
 * Вернулись в приложение: выданное в настройках разрешение снова открывает «Обновить», а окно установщика, которое Android
 * не показал из фона, открывается теперь.
 */
@Composable
private fun ResumeEffect() {
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val observer = LifecycleEventObserver { _, event ->
            if (event != Lifecycle.Event.ON_RESUME) return@LifecycleEventObserver
            SonarApp.installer.refreshPermission()
            openInstallerWindow(context)
        }
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
}

/** «Текущая 0.1.0 (12) → Новая 0.1.1 (15)» и счётчики. */
@Composable
private fun VersionHeader(release: UpdateRelease?) {
    CardColumn(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
            VersionBlock(t("Текущая"), installedLabel(), accent = false)
            if (release != null) {
                Icon(painterResource(R.drawable.ic_arrow_right), contentDescription = null, tint = Theme.textTertiary, modifier = Modifier.size(IconSize.m))
                VersionBlock(t("Новая"), release.label, accent = true)
            }
        }
        if (release != null) {
            if (!release.manifest.hasRangeNotes) {
                Text(UpdateCounts.of(release).text(), style = TypeScale.small.style(), color = Theme.textSecondary)
            }
            if (release.isRequired) {
                Text(
                    t("ОБЯЗАТЕЛЬНОЕ ОБНОВЛЕНИЕ"),
                    style = TypeScale.meta.style(FontWeight.Bold),
                    color = Theme.accentInk,
                    modifier = Modifier.background(Theme.danger, CircleShape).padding(horizontal = Sp.s2, vertical = Sp.s1),
                )
            }
            release.manifest.title?.let { Text(it, style = TypeScale.h2.style(FontWeight.ExtraBold), color = Theme.text) }
        }
    }
}

internal fun installedLabel(): String = UpdateUiLogic.installedLabel(BuildConfig.VERSION_NAME, SonarApp.updates.installedBuild)

@Composable
private fun VersionBlock(caption: String, value: String, accent: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) { // 2 — как на iPhone, не шаг `Sp`
        Text(caption, style = TypeScale.meta.style(FontWeight.Medium), color = Theme.textTertiary)
        Text(value, style = TypeScale.sub.style(FontWeight.Bold, mono = true), color = if (accent) Theme.accent else Theme.text)
    }
}

/** Статус проверки, когда обновления нет: «Актуальная версия», «Проверяю…», ошибка — и кнопка проверки. */
@Composable
internal fun StatusBlock() {
    val checker = SonarApp.updates
    val status by checker.status.collectAsState()
    val checking by checker.isChecking.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    val notice by checker.notice.collectAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
            Box(Modifier.size(StatusIconSide), contentAlignment = Alignment.Center) {
                when {
                    checking -> CircularProgressIndicator(color = Theme.textSecondary, strokeWidth = Line.strong, modifier = Modifier.size(18.dp))
                    offline && status !is UpdateStatus.Available -> Icon(painterResource(R.drawable.ic_info), null, tint = Theme.textSecondary, modifier = Modifier.size(StatusIconSide))
                    status is UpdateStatus.Failed -> Icon(painterResource(R.drawable.ic_info), null, tint = Theme.danger, modifier = Modifier.size(StatusIconSide))
                    else -> Icon(painterResource(R.drawable.ic_check_fill), null, tint = Theme.success, modifier = Modifier.size(StatusIconSide))
                }
            }
            Text(UpdateUiLogic.statusText(status, checking, offline), style = TypeScale.body.style(FontWeight.Medium), color = Theme.text)
        }
        // выбрана бета без прав: проверялся «Для всех», сказать об этом прямо
        notice?.takeIf { !checking }?.let { Text(t(it), style = TypeScale.small.style(), color = Theme.textSecondary) }
        if (!checking) {
            AuthSecondaryButton(
                t("Проверить обновления"),
                onClick = { scope.launch { checker.check() } },
                icon = R.drawable.ic_refresh,
            )
        }
    }
}

/** Прогресс установки: стадия, доля и кнопки. */
@Composable
private fun ProgressCard(row: StageRow, stage: InstallStage, release: UpdateRelease) {
    val installer = SonarApp.installer
    val context = LocalContext.current
    CardColumn(Modifier.fillMaxWidth()) {
        Text(row.title, style = TypeScale.sub.style(FontWeight.SemiBold), color = Theme.text)
        if (stage is InstallStage.Downloading) ProgressLine(stage.fraction, indeterminate = stage.total <= 0)
        if (stage == InstallStage.Confirming) ProgressLine(1f, indeterminate = false)
        if (row.detail.isNotEmpty()) Text(row.detail, style = TypeScale.small.style(), color = Theme.textSecondary)
        when (stage) {
            InstallStage.NeedsPermission -> AuthPrimaryButton(t("Открыть настройки"), onClick = { openInstallPermission(context) })
            is InstallStage.AwaitingUser -> {
                AuthPrimaryButton(t("Открыть установщик"), onClick = { openInstallerWindow(context) })
                AuthSecondaryButton(t("Отменить"), onClick = installer::cancel)
            }
            is InstallStage.Failed -> AuthPrimaryButton(t("Повторить"), onClick = { installer.start(release) })
            is InstallStage.Downloading, InstallStage.Confirming -> AuthSecondaryButton(t("Отменить"), onClick = installer::cancel)
            InstallStage.Idle -> Unit
        }
    }
}

/** Окно установщика, которое ждало пользователя: открыть и забыть. Не открылось (сессию уже закрыли) — установка не удалась. */
private fun openInstallerWindow(context: Context) {
    val installer = SonarApp.installer
    val window = installer.takeConfirmation() ?: return
    try {
        window.open(context)
    } catch (_: ActivityNotFoundException) {
        installer.onOutcome(InstallOutcome.Failure("Установка не удалась"))
    } catch (_: SecurityException) {
        installer.onOutcome(InstallOutcome.Failure("Установка не удалась"))
    }
}

/** Системная страница «Установка неизвестных приложений» именно для Sonar. */
private fun openInstallPermission(context: Context) {
    val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

@Composable
private fun ProgressLine(fraction: Float, indeterminate: Boolean) {
    val shape = CircleShape
    Box(Modifier.fillMaxWidth().height(ProgressHeight).clip(shape).background(Theme.track)) {
        if (indeterminate) {
            Box(Modifier.fillMaxWidth(INDETERMINATE_SHARE).height(ProgressHeight).background(Theme.accent, shape))
        } else {
            Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(ProgressHeight).background(Theme.accent, shape))
        }
    }
}

private const val INDETERMINATE_SHARE = 0.25f

/** «Что нового» накопительно: Добавлено, Исправлено, Изменено, Удалено — пункты всех пропущенных сборок, новые выше. */
@Composable
internal fun WhatsNewCard(sections: List<MergedChanges>) {
    CardColumn(Modifier.fillMaxWidth(), spacing = Sp.s4) {
        ChangeGroups(UpdateWhatsNew.displayGroups(sections))
    }
}

/** Группы пунктов с метками разделов; порядок и пустые группы — забота вызывающего (`displayGroups`). */
@Composable
private fun ChangeGroups(groups: List<MergedChanges>) {
    groups.forEach { group ->
        Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            Badge(sectionTitle(group.kind), sectionTint(group.kind))
            group.items.forEach { Bullet(it) }
        }
    }
}

@Composable
private fun sectionTitle(kind: ChangeKind): String = when (kind) {
    ChangeKind.Added -> t("Добавлено")
    ChangeKind.Changed -> t("Изменено")
    ChangeKind.Fixed -> t("Исправлено")
    ChangeKind.Removed -> t("Удалено")
}

@Composable
private fun sectionTint(kind: ChangeKind): Color = when (kind) {
    ChangeKind.Added -> Theme.accent
    ChangeKind.Changed -> Theme.textSecondary
    ChangeKind.Fixed -> Theme.success
    ChangeKind.Removed -> Theme.danger
}

/** Выпуск из истории: шапка «СБОРКА 15 · 0.1.1 · дата» и пункты группами: Добавлено, Исправлено, Изменено, Удалено. */
@Composable
internal fun ReleaseCard(entry: UpdateHistoryEntry, installed: Boolean) {
    CardColumn(Modifier.fillMaxWidth(), spacing = Sp.s2) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            Text(
                UpdateUiLogic.cardHeader(entry, I18n.lang),
                style = TypeScale.meta.style(FontWeight.Bold),
                color = Theme.textTertiary,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (installed) {
                Text(
                    t("УСТАНОВЛЕНА"),
                    style = TypeScale.meta.style(FontWeight.Bold),
                    color = Theme.accentInk,
                    modifier = Modifier.background(Theme.accent, CircleShape).padding(horizontal = 6.dp, vertical = 2.dp) // 6/2 — как плашка «УСТАНОВЛЕНА» на iPhone,
                )
            }
        }
        ChangeGroups(entry.groups)
    }
}

@Composable
private fun Bullet(text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.Top) {
        Box(Modifier.padding(top = 8.dp).size(4.dp).background(Theme.textTertiary, CircleShape))
        Text(text, style = TypeScale.body.style(), color = Theme.text.copy(alpha = 0.88f), modifier = Modifier.weight(1f))
    }
}

@Composable
private fun Badge(text: String, tint: Color) {
    Text(
        text,
        style = TypeScale.meta.style(FontWeight.Bold),
        color = tint,
        modifier = Modifier.background(tint.copy(alpha = 0.14f), CircleShape).padding(horizontal = Sp.s2, vertical = 3.dp) // 3 — как на iPhone,
    )
}

/** Карточка: поверхность `Theme.card`, рамка, внутренние отступы. */
@Composable
internal fun CardColumn(
    modifier: Modifier = Modifier,
    spacing: androidx.compose.ui.unit.Dp = Sp.s3,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(CardRadius)
    Column(
        modifier
            .background(Theme.card, shape)
            .border(BorderStroke(Line.hair, Theme.line), shape)
            .padding(CardPadding),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

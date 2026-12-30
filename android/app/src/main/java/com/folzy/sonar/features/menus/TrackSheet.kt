package com.folzy.sonar.features.menus

import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.ArtistPrefs
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.features.offline.DownloadMenuLogic
import com.folzy.sonar.features.offline.DownloadRow
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Меню трека — порт `TrackSheet` iPhone (`Features/Menus/TrackSheet.swift`): шапка с обложкой, названием и исполнителем,
// ниже строки действий. Состав — `TrackMenuLogic` (только то, что уже работает на Android); состояние строки «Скачать» — `DownloadMenuLogic`. Лист показывает общий
// `TrackMenuHost`, экраны меню не держат.

private val HeaderCoverSide = 64.dp
private val HeaderCoverRadius = 12.dp
private val RowIconSide = 24.dp
private val RowMinHeight = 56.dp
private const val DISABLED_ALPHA = 0.5f

/** Что сделать по пункту; закрытие листа и тост — на стороне [TrackMenuHost]. */
class TrackSheetActions(
    val onToggleLike: () -> Unit,
    val onAddToPlaylist: () -> Unit,
    val onAddToQueue: () -> Unit,
    val onPlayNext: () -> Unit,
    val onOpenArtist: () -> Unit,
    val onOpenAlbum: () -> Unit,
    val onFindVersions: () -> Unit,
    val versionsUnavailable: String?,
    val onDownload: () -> Unit,
    val onRemoveDownload: () -> Unit,
    val onRemove: () -> Unit,
    val onShare: () -> Unit,
    val onCopyLink: () -> Unit,
    val onSaveCover: () -> Unit,
    val onSleepTimer: () -> Unit,
    val onDevices: () -> Unit,
    val onBlend: () -> Unit,
    val onTempo: () -> Unit,
    val onAfterAlbum: (() -> Unit)? = null,
    val onAfterManual: (() -> Unit)? = null,
    val repeatOne: Boolean = false,
    val onBookmarks: (() -> Unit)? = null,
    val roomPlaying: Boolean = false,
    val roomEdit: Boolean = false,
    val onRoom: (() -> Unit)? = null,
    val sourceRow: (@Composable () -> Unit)? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackSheet(
    track: Track,
    liked: Boolean,
    canRemove: Boolean,
    download: DownloadRow,
    storageLabel: String? = null,
    /** «Таймер сна»: `null` — строки нет (трек не играет или настройка выключена), иначе — идёт ли таймер. */
    sleepTimerOn: Boolean?,
    /** Трек играет сейчас — есть строка «Устройства» (куда играть: этот телефон или ПК). */
    isCurrent: Boolean,
    fromPlayer: Boolean = false,
    audioQuality: String? = null,
    audioSignal: com.folzy.sonar.playback.AudioSignal? = null,
    tempoPending: Boolean,
    tempoActive: Boolean,
    tempoBpm: Double?,
    actions: TrackSheetActions,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = Sp.gutter),
            verticalArrangement = Arrangement.spacedBy(Sp.s1),
        ) {
            Header(track, Modifier.padding(bottom = Sp.s3))
            actions.onBookmarks?.let { SheetMenuRow(R.drawable.ic_pin, t("Закладки трека"), it) }
            if (!fromPlayer) TempoMenuRow(tempoPending, tempoActive, tempoBpm, actions.onTempo)
            val menu = TrackMenuLogic.actions(
                track, canRemove, CoverSaveAction.available(track.coverUrl),
                sleepTimer = sleepTimerOn != null, devices = isCurrent, blend = isCurrent,
                audioQuality = fromPlayer && (audioSignal != null || !audioQuality.isNullOrBlank()), tempo = fromPlayer,
            )
            for (action in menu) {
                // «Чаще · Реже · Никогда» — перед «Удалить из плейлиста», как на iPhone
                if (action == TrackMenuAction.RemoveFromPlaylist) ArtistTaste(track, onDismiss)
                when (action) {
                    TrackMenuAction.Like -> SheetMenuRow(
                        icon = if (liked) R.drawable.ic_heart_fill else R.drawable.ic_heart,
                        title = if (liked) t("Убрать из Любимых") else t("В Любимые"),
                        iconTint = if (liked) Theme.accent else Theme.text,
                        onClick = actions.onToggleLike,
                    )
                    TrackMenuAction.AddToPlaylist -> {
                        SheetMenuRow(R.drawable.ic_plus, t("Добавить в плейлист"), actions.onAddToPlaylist)
                        actions.sourceRow?.invoke()
                    }
                    TrackMenuAction.AddToQueue -> {
                        actions.onRoom?.let { action ->
                            SheetMenuRow(R.drawable.ic_queue,
                                if (actions.roomEdit) t("В очередь комнаты") else t("Предложить в комнату"), action)
                        }
                        if (!actions.roomPlaying) SheetMenuRow(R.drawable.ic_queue, t("В очередь"), actions.onAddToQueue)
                    }
                    TrackMenuAction.PlayNext -> if (!actions.roomPlaying) {
                        val notice = if (actions.repeatOne) t("Повтор трека включён. Для перехода нажми «Далее».") else null
                        SheetMenuRow(R.drawable.ic_next, t("Следующим"), actions.onPlayNext,
                            subtitle = notice ?: t("Сыграет после текущего"))
                        actions.onAfterAlbum?.let { SheetMenuRow(R.drawable.ic_queue, t("После этого альбома"), it) }
                        actions.onAfterManual?.let { SheetMenuRow(R.drawable.ic_queue, t("После ручных"), it) }
                    }
                    TrackMenuAction.AudioQuality -> AudioSignalRow(track.ref, audioQuality, audioSignal)
                    TrackMenuAction.Tempo -> TempoMenuRow(tempoPending, tempoActive, tempoBpm, actions.onTempo)
                    TrackMenuAction.GoToArtist -> SheetMenuRow(
                        icon = R.drawable.ic_user,
                        title = t("Перейти к артисту"),
                        subtitle = TrackMenuLogic.artist(track)?.name,
                        onClick = actions.onOpenArtist,
                    )
                    TrackMenuAction.GoToAlbum -> SheetMenuRow(
                        icon = R.drawable.ic_album,
                        title = t("Открыть альбом"),
                        subtitle = TrackMenuLogic.album(track)?.title,
                        onClick = actions.onOpenAlbum,
                    )
                    TrackMenuAction.FindVersions -> SheetMenuRow(
                        R.drawable.ic_search, t("Найти другие версии"), actions.onFindVersions,
                        subtitle = actions.versionsUnavailable,
                        enabled = actions.versionsUnavailable == null,
                        subtitleLines = Int.MAX_VALUE,
                    )
                    TrackMenuAction.Download -> DownloadMenuRow(download, actions, storageLabel)
                    TrackMenuAction.SaveCover -> SheetMenuRow(
                        icon = R.drawable.ic_image_plus,
                        title = t("Скачать обложку"),
                        subtitle = t("В галерею"),
                        onClick = actions.onSaveCover,
                    )
                    TrackMenuAction.Devices -> SheetMenuRow(
                        icon = R.drawable.ic_computer,
                        title = t("Устройства"),
                        subtitle = t("Выбрать, где играет музыка"),
                        onClick = actions.onDevices,
                    )
                    TrackMenuAction.Blend -> SheetMenuRow(
                        icon = R.drawable.ic_crossfade,
                        title = t("Сведение"),
                        subtitle = t("Сведение и сет"),
                        onClick = actions.onBlend,
                    )
                    TrackMenuAction.SleepTimer -> SheetMenuRow(
                        icon = if (sleepTimerOn == true) R.drawable.ic_moon_fill else R.drawable.ic_moon,
                        title = t("Таймер сна"),
                        subtitle = if (sleepTimerOn == true) t("Включён — нажми, чтобы изменить") else t("Остановить музыку через заданное время"),
                        iconTint = if (sleepTimerOn == true) Theme.accent else Theme.text,
                        onClick = actions.onSleepTimer,
                    )
                    TrackMenuAction.RemoveFromPlaylist -> SheetMenuRow(
                        icon = R.drawable.ic_minus_circle,
                        title = t("Удалить из плейлиста"),
                        tint = Theme.danger,
                        onClick = actions.onRemove,
                    )
                    TrackMenuAction.Share -> SheetMenuRow(R.drawable.ic_share, t("Поделиться"), actions.onShare)
                    TrackMenuAction.CopyLink -> SheetMenuRow(R.drawable.ic_link, t("Копировать ссылку"), actions.onCopyLink)
                }
            }
            if (TrackMenuAction.RemoveFromPlaylist !in menu) ArtistTaste(track, onDismiss)
        }
    }
}

@Composable
private fun TempoMenuRow(pending: Boolean, active: Boolean, bpm: Double?, onClick: () -> Unit) {
    SheetMenuRow(
        icon = R.drawable.ic_crossfade,
        title = t(when {
            pending -> "Отменить подбор по темпу"
            active -> "Выйти из режима темпа"
            else -> "В темпе трека"
        }),
        subtitle = when {
            pending -> t("Ищу треки в этом темпе…")
            bpm != null -> t("От {bpm} BPM", mapOf("bpm" to kotlin.math.round(bpm).toInt().toString()))
            else -> t("Подбор по звучанию")
        },
        onClick = onClick,
    )
}

/** «Скачать» / «Скачивается… N %» / «Удалить загрузку» — `downloadRow` iPhone; в офлайне «Удалить загрузку» остаётся. */
@Composable
private fun DownloadMenuRow(row: DownloadRow, actions: TrackSheetActions, storageLabel: String?) {
    when (row) {
        DownloadRow.Hidden -> Unit
        DownloadRow.Download -> SheetMenuRow(
            icon = R.drawable.ic_download,
            title = t("Скачать"),
            subtitle = storageLabel ?: t("В файл на телефоне — играет без интернета"),
            onClick = actions.onDownload,
        )
        is DownloadRow.Retry -> SheetMenuRow(
            icon = R.drawable.ic_download,
            title = t("Повторить скачивание"),
            subtitle = listOfNotNull(storageLabel, row.reason).joinToString(" · "),
            onClick = actions.onDownload,
        )
        DownloadRow.Queued -> SheetMenuRow(
            icon = R.drawable.ic_download,
            title = t("В очереди на скачивание"),
            onClick = {},
            enabled = false,
        )
        is DownloadRow.Downloading -> SheetMenuRow(
            icon = R.drawable.ic_download,
            title = t("Скачивается…"),
            subtitle = DownloadMenuLogic.percentText(row.percent),
            onClick = {},
            enabled = false,
        )
        DownloadRow.Remove -> SheetMenuRow(
            icon = R.drawable.ic_trash,
            title = t("Удалить загрузку"),
            subtitle = storageLabel ?: t("Освободит место на телефоне"),
            onClick = actions.onRemoveDownload,
        )
    }
}

/** «{name} в Sonar Mix» и «Чаще · Реже · Никогда» для главного артиста; выбор закрывает лист и говорит тостом (`artistTaste` iPhone). */
@Composable
private fun ArtistTaste(track: Track, onDismiss: () -> Unit) {
    val name = track.mainArtistName
    if (ArtistPrefs.key(name).isEmpty()) return
    val context = LocalContext.current
    Column(Modifier.padding(vertical = Sp.s2), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text(
            text = t("{name} в Sonar Mix", mapOf("name" to name)),
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        ArtistTasteChips(name) { level ->
            onDismiss()
            Toast.makeText(context, artistTasteMessage(level, name), Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
private fun Header(track: Track, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s4), verticalAlignment = Alignment.CenterVertically) {
        CoverImage(track.coverUrl, HeaderCoverSide, HeaderCoverRadius)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
            Text(
                text = track.title,
                style = TypeScale.sub.style(),
                color = Theme.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = track.artist,
                style = TypeScale.body.style(),
                color = Theme.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Строка действия листа: значок, название, при нужде подпись (`SheetMenuRow` iPhone). */
@Composable
internal fun SheetMenuRow(
    @DrawableRes icon: Int,
    title: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    tint: Color = Theme.text,
    iconTint: Color = tint,
    enabled: Boolean = true,
    subtitleLines: Int = 1,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = RowMinHeight)
            .graphicsLayer { alpha = if (enabled) 1f else DISABLED_ALPHA }
            .then(
                if (onClick == null) Modifier.semantics(mergeDescendants = true) {}
                else Modifier.pressable(scale = 0.98f, enabled = enabled, onClick = onClick),
            ),
        horizontalArrangement = Arrangement.spacedBy(Sp.s4),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = iconTint, modifier = Modifier.size(RowIconSide))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = TypeScale.body.style(FontWeight.Medium),
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrEmpty()) {
                Text(
                    text = subtitle,
                    style = TypeScale.small.style(),
                    color = Theme.textSecondary,
                    maxLines = subtitleLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

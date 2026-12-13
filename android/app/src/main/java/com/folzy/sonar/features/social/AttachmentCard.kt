package com.folzy.sonar.features.social

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.dm.AttachmentAction
import com.folzy.sonar.core.dm.DMAttachment
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.LocalTrackMenu
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tn
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Вложение в сообщении — одна карточка для ЛС и групповых чатов (`AttachmentCard.swift` iPhone). Трек: тап — играет, долгое
// нажатие — «Меню трека». Плейлист: тап — общий плейлист по коду. Комната: тап — экран комнат (приглашение там же, в
// «Приглашения ко мне»). Что делает тап, решает `AttachmentAction` ядра.

private val CardMaxWidth = 260.dp
private val CoverSide = Ctl.l - Sp.s1
private const val CARD_PRESS = 0.97f

/**
 * @param context откуда играет трек (подпись очереди).
 * @param onOpenShared открыть общий плейлист по коду.
 * @param onOpenRooms открыть экран комнат (тап по приглашению в комнату).
 * @param onDelete «Удалить» своё сообщение: меню карточки заменяет меню пузыря, без него удалить сообщение из одного трека
 *   было бы нечем; `null` — удалять нельзя.
 */
@Composable
fun AttachmentCard(
    attachment: DMAttachment,
    context: String,
    player: PlayerController,
    onOpenShared: (String) -> Unit,
    onOpenRooms: () -> Unit,
    modifier: Modifier = Modifier,
    onDelete: (() -> Unit)? = null,
) {
    when (attachment) {
        is DMAttachment.Room -> RoomCard(attachment, onOpenRooms, modifier, onDelete)
        is DMAttachment.Track -> TrackCard(attachment, context, player, modifier, onDelete)
        is DMAttachment.Playlist -> PlaylistCard(attachment, onOpenShared, modifier, onDelete)
    }
}

@Composable
private fun TrackCard(attachment: DMAttachment.Track, context: String, player: PlayerController, modifier: Modifier, onDelete: (() -> Unit)?) {
    val track = remember(attachment) { SocialLogic.trackOf(attachment) }
    val trackMenu = LocalTrackMenu.current
    val clickable = AttachmentAction.of(attachment).isClickable
    val items = buildList {
        if (clickable && trackMenu != null) add(MenuItem(t("Меню трека"), onClick = { trackMenu.open(track, null) }))
        if (onDelete != null) add(MenuItem(t("Удалить"), onClick = onDelete, destructive = true))
    }
    CardBox(
        modifier = modifier.semantics { contentDescription = t("Играть «{title}»", mapOf("title" to attachment.title)) },
        clickable = clickable,
        items = items,
        onClick = { player.play(listOf(track), 0, context) },
    ) {
        CardRow(attachment.coverUrl, attachment.title, attachment.artist, R.drawable.ic_play)
    }
}

@Composable
private fun PlaylistCard(attachment: DMAttachment.Playlist, onOpenShared: (String) -> Unit, modifier: Modifier, onDelete: (() -> Unit)?) {
    val action = AttachmentAction.of(attachment)
    val items = if (onDelete != null) listOf(MenuItem(t("Удалить"), onClick = onDelete, destructive = true)) else emptyList()
    CardBox(
        modifier = modifier.semantics { contentDescription = t("Открыть плейлист") + ": " + attachment.title },
        clickable = action.isClickable,
        items = items,
        onClick = { if (action is AttachmentAction.OpenShared) onOpenShared(action.code) },
    ) {
        val count = attachment.count
        CardRow(attachment.coverUrl, attachment.title, "$count " + tn(count, "трек", "трека", "треков"), R.drawable.ic_chevron_right)
    }
}

@Composable
private fun RoomCard(attachment: DMAttachment.Room, onOpenRooms: () -> Unit, modifier: Modifier, onDelete: (() -> Unit)?) {
    val action = AttachmentAction.of(attachment)
    val items = if (onDelete != null) listOf(MenuItem(t("Удалить"), onClick = onDelete, destructive = true)) else emptyList()
    CardBox(
        modifier = modifier.semantics { contentDescription = t("Открыть комнату") + ": " + attachment.title },
        clickable = action.isClickable,
        items = items,
        onClick = { if (action is AttachmentAction.OpenRoom) onOpenRooms() },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
            Text(
                t("Приглашение в комнату: {title}", mapOf("title" to attachment.title)),
                style = TypeScale.small.style(),
                color = Theme.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, tint = Theme.text, modifier = Modifier.size(IconSize.s))
        }
    }
}

/** Плашка карточки: тап — [onClick], долгое нажатие — меню [items] (пустое — долгого нажатия нет). */
@Composable
private fun CardBox(modifier: Modifier, clickable: Boolean, items: List<MenuItem>, onClick: () -> Unit, content: @Composable () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val openMenu: (() -> Unit)? = if (items.isEmpty()) null else {
        {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            menu = true
        }
    }
    val shape = RoundedCornerShape(Sp.s3)
    Box(modifier.widthIn(max = CardMaxWidth)) {
        val base = Modifier.background(Theme.raised, shape).padding(Sp.s2)
        Box(
            if (clickable || openMenu != null) {
                Modifier.pressable(scale = CARD_PRESS, onLongClick = openMenu, onClick = if (clickable) onClick else ({})).then(base)
            } else {
                base
            },
        ) { content() }
        PopupMenu(expanded = menu, onDismiss = { menu = false }, items = items)
    }
}

@Composable
private fun CardRow(coverUrl: String?, title: String, sub: String, trailingIcon: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
        CoverImage(coverUrl, CoverSide, Sp.s2)
        Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(painterResource(trailingIcon), contentDescription = null, tint = Theme.text, modifier = Modifier.size(IconSize.s))
    }
}

package com.folzy.sonar.features.social

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.dm.DMMessage
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

// Общие части ленты ЛС и группового чата: прокрутка к последнему, пузырь, поле ввода, строка «писать нельзя». На iPhone это
// `bubble` / `composer` / `note`, продублированные в `MessagesScreens.swift` и `GroupChatScreen.swift`.

private val BubbleRadius = Sp.s4
private val ComposerRadius = 18.dp
private val ComposerPadV = 10.dp
private const val SEND_PRESS = 0.92f

/** Отправка, правка и удаление не должны обрываться, когда человек ушёл с экрана (как `Task {}` на iPhone). */
internal val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

/**
 * Нижний отступ экрана-чата: пока клавиатура закрыта — как у обычных страниц (панель и мини-плеер), открыта — по её верх.
 * Окно `adjustResize` на сквозном экране сам лист не сдвигает.
 */
@Composable
internal fun chatBottomInset(env: PageEnv): Dp {
    val keyboard = WindowInsets.ime.asPaddingValues().calculateBottomPadding()
    return if (keyboard > 0.dp) keyboard else env.padding.calculateBottomPadding()
}

/** Лента сообщений: открыта на последнем, новое — плавно к нему; клавиатура поднялась — тоже к последнему. */
@Composable
internal fun ChatFeed(
    feed: List<DMMessage>,
    modifier: Modifier = Modifier,
    onOlder: (() -> Unit)? = null,
    loadingOlder: Boolean = false,
    bubble: @Composable (DMMessage) -> Unit,
) {
    val state = rememberLazyListState()
    val imeInsets = WindowInsets.ime
    val density = LocalDensity.current
    val keyboardOpen by remember(imeInsets, density) { derivedStateOf { imeInsets.getBottom(density) > 0 } }
    var shownOnce by remember { mutableStateOf(false) }
    val lastId = feed.lastOrNull()?.id
    LaunchedEffect(lastId, keyboardOpen) {
        if (feed.isEmpty()) return@LaunchedEffect
        if (shownOnce) state.animateScrollToItem(feed.lastIndex) else state.scrollToItem(feed.lastIndex)
        shownOnce = true
    }
    Column(modifier) {
        if (onOlder != null) {
            androidx.compose.material3.TextButton(onClick = onOlder, enabled = !loadingOlder, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text(t("Загрузить предыдущие сообщения"))
            }
        }
        LazyColumn(
            state = state,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(Sp.s4),
            verticalArrangement = Arrangement.spacedBy(Sp.s2),
        ) {
            items(feed, key = { it.id }) { bubble(it) }
        }
    }
}

/**
 * Одно сообщение: подпись автора (в группе), цитата ответа (пришедшего с ПК), пузырь, карточки вложений. Долгое нажатие на
 * пузырь — «Удалить» ([canDelete]), как на iPhone; у сообщения без текста меню живёт на карточке вложения (`onDelete`).
 */
@Composable
internal fun MessageBubble(
    message: DMMessage,
    mine: Boolean,
    context: String,
    player: PlayerController,
    onOpenShared: (String) -> Unit,
    onOpenRooms: () -> Unit,
    modifier: Modifier = Modifier,
    author: String? = null,
    quote: String? = null,
    canDelete: Boolean = false,
    onDelete: () -> Unit = {},
) {
    Column(
        modifier.fillMaxWidth(),
        horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(Sp.s1),
    ) {
        if (!mine && author != null) {
            Text(author, style = TypeScale.meta.style(FontWeight.SemiBold), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (message.deleted) {
            Text(
                t("Сообщение удалено"),
                style = TypeScale.small.style().copy(fontStyle = FontStyle.Italic),
                color = Theme.textTertiary,
            )
            return@Column
        }
        if (quote != null) Quote(quote)
        if (message.text.isNotEmpty()) TextBubble(message, mine, canDelete, onDelete)
        for (attachment in message.attachments) {
            AttachmentCard(attachment, context, player, onOpenShared, onOpenRooms, onDelete = if (canDelete) onDelete else null)
        }
    }
}

@Composable
private fun Quote(text: String) {
    Text(
        text,
        style = TypeScale.meta.style(),
        color = Theme.textSecondary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.heightIn(min = Sp.s4).background(Theme.raised.copy(alpha = 0.6f), RoundedCornerShape(Sp.s2)).padding(horizontal = Sp.s2, vertical = Sp.s1),
    )
}

@Composable
private fun TextBubble(
    message: DMMessage,
    mine: Boolean,
    canDelete: Boolean,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val items = if (canDelete) listOf(MenuItem(t("Удалить"), onClick = onDelete, destructive = true)) else emptyList()
    val shape = RoundedCornerShape(BubbleRadius)
    Box {
        Column(
            Modifier
                .then(
                    if (items.isEmpty()) {
                        Modifier
                    } else {
                        Modifier.pressable(
                            scale = 0.99f,
                            onLongClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                menu = true
                            },
                            onClick = {},
                        )
                    },
                )
                .background(if (mine) Theme.accent else Theme.raised, shape)
                .padding(horizontal = Sp.s3, vertical = Sp.s2),
        ) {
            Text(message.text, style = TypeScale.body.style(), color = if (mine) Theme.accentInk else Theme.text)
            if (message.editedAt != null) {
                Text(t("изменено"), style = TypeScale.meta.style(), color = if (mine) Theme.accentInk.copy(alpha = 0.7f) else Theme.textTertiary)
            }
        }
        PopupMenu(expanded = menu, onDismiss = { menu = false }, items = items)
    }
}

/**
 * Поле ввода. [attachable] — играющий сейчас трек (скрепка), `null` — прикреплять нечего. Ошибка отправки —
 * красной строкой, как на iPhone.
 */
@Composable
internal fun Composer(
    draft: String,
    onDraft: (String) -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    error: String? = null,
    attachable: Track? = null,
    attached: Boolean = false,
    onToggleAttach: () -> Unit = {},
    sending: Boolean = false,
) {
    Column(modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s2), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        if (error != null) Text(error, style = TypeScale.meta.style(), color = Theme.danger)
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.Bottom) {
            if (attachable != null) AttachButton(attachable, attached, onToggleAttach)
            DraftField(draft, onDraft, Modifier.weight(1f))
            RoundButton(R.drawable.ic_arrow_up, t("Отправить"), filled = true, enabled = !sending, onClick = onSend)
        }
        Text(t(SocialLogic.PLAINTEXT_NOTE), style = TypeScale.meta.style(), color = Theme.textTertiary)
    }
}

@Composable
private fun AttachButton(track: Track, attached: Boolean, onToggle: () -> Unit) {
    RoundButton(
        icon = R.drawable.ic_music,
        description = t("Прикрепить «{title}»", mapOf("title" to track.title)),
        filled = attached,
        onClick = onToggle,
    )
}

/** Круглая кнопка 40 pt: залитая акцентом или на поверхности. */
@Composable
private fun RoundButton(icon: Int, description: String, filled: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier
            .size(Ctl.m)
            .pressable(scale = SEND_PRESS, enabled = enabled, onClick = onClick)
            .background(if (filled && enabled) Theme.accent else Theme.raised, CircleShape)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = if (!enabled) Theme.textSecondary else if (filled) Theme.accentInk else Theme.text, modifier = Modifier.size(IconSize.m))
    }
}

@Composable
private fun DraftField(draft: String, onDraft: (String) -> Unit, modifier: Modifier) {
    BasicTextField(
        value = draft,
        onValueChange = onDraft,
        maxLines = SocialLogic.DRAFT_MAX_LINES,
        textStyle = TypeScale.body.style().copy(color = Theme.text),
        cursorBrush = SolidColor(Theme.accent),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = modifier.heightIn(min = Ctl.m).background(Theme.raised, RoundedCornerShape(ComposerRadius)).padding(horizontal = Sp.s3, vertical = ComposerPadV),
        decorationBox = { inner ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (draft.isEmpty()) Text(t("Сообщение"), style = TypeScale.body.style(), color = Theme.textTertiary, maxLines = 1)
                inner()
            }
        },
    )
}

/** Вместо поля ввода: почему писать нельзя (только чтение, мут, чат пропал) — с замком, на поверхности. */
@Composable
internal fun LockNote(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s2).background(Theme.raised, RoundedCornerShape(Sp.s4)).padding(Sp.s3),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_lock), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(IconSize.s))
        Text(text, style = TypeScale.small.style(), color = Theme.textSecondary)
    }
}

/** Число непрочитанных капсулой акцента. */
@Composable
internal fun UnreadBadge(count: Int, modifier: Modifier = Modifier) {
    Box(
        modifier.heightIn(min = Sp.s5).background(Theme.accent, CircleShape).padding(horizontal = Sp.s2),
        contentAlignment = Alignment.Center,
    ) {
        Text("$count", style = TypeScale.meta.style(FontWeight.Bold, mono = true), color = Theme.accentInk, maxLines = 1)
    }
}

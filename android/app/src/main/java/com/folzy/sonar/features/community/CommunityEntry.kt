package com.folzy.sonar.features.community

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.community.GroupId
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.features.social.UnreadBadge
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Вход в «Сообщество» на Главной (`CommunityEntry` iPhone): таб-бар не раздуваем — карточка только с аккаунтом и сетью;
// непрочитанные чатов (групповых и личных) — счётчиком справа.

private const val ICON_BG_ALPHA = 0.16f

/** @param onOpen открыть экран «Сообщество». Нет аккаунта или офлайн — карточки нет. */
@Composable
fun CommunityEntry(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val account by SonarApp.account.state.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    val groups = SonarApp.groups
    // подписка на состояние групп: `groups.unread` читает его мимо compose, без неё счётчик не перерисуется
    groups.state.collectAsState().value
    groups.messages.collectAsState().value
    val dmState by SonarApp.dm.state.collectAsState()
    val visible = account is AccountState.SignedIn && !offline
    LaunchedEffect(visible) { if (visible) groups.load() }
    if (!visible) return

    val unread = CommunityLogic.totalUnread(
        groupUnread = GroupId.entries.sumOf { groups.unread(it) },
        threadsUnread = dmState.totalUnread,
    )
    Row(
        modifier
            .fillMaxWidth()
            .pressable(scale = 0.98f, onClick = onOpen)
            .background(Theme.raised, RoundedCornerShape(Sp.s4))
            .padding(Sp.s3)
            .semantics { contentDescription = t("Открыть «Сообщество»") },
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(Ctl.l).background(Theme.accent.copy(alpha = ICON_BG_ALPHA), CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_globe), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(IconSize.l))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(t("Сообщество"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1)
            Text(t("Друзья, чаты и то, что слушают в Sonar"), style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (unread > 0) UnreadBadge(unread)
        Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, tint = Theme.textTertiary, modifier = Modifier.size(IconSize.s))
    }
}

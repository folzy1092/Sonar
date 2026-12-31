package com.folzy.sonar.features.account

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import com.folzy.sonar.R
import com.folzy.sonar.core.account.AccountUser
import com.folzy.sonar.core.account.DeepAccess
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.account.SubscriptionSignature
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.settings.ToggleRow
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.util.Locale

// Экран «Подписка»: основание доступа к функциям, оплата, платежи на сервере и у Dev — «Тестировать как бесплатный
// пользователь» (ПК `pages/settings/AccessCard.svelte`, iPhone `DeepAccessCard.swift`). Режим — `FreeTestMode`, в памяти.

/** `testing` — режим действует (экран собирает его из `FreeTestMode.owner`, чтобы перерисоваться на смене). */
@Composable
internal fun DeepAccessCard(user: AccountUser?, testing: Boolean) {
    val real = SonarDeep.mineReal(user)
    val signedIn = user != null
    val basis = DeepAccess.basis(real, signedIn, testing)
    val shape = RoundedCornerShape(Theme.cardRadius)
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(Theme.card, shape)
                .border(BorderStroke(Line.hair, Theme.line), shape),
        ) {
            InfoLine(t("Доступ к функциям"), t(DeepAccess.basisKey(basis)))
            InfoLine(t("Оплата"), paidText(user))
            if (signedIn) {
                InfoLine(t("Платежи на сервере"), if (DeepAccess.paymentsOpen(real, signedIn)) t("Включены") else t("Выключены"))
            }
            if (DeepAccess.canTestFree(real, signedIn)) {
                ToggleRow(
                    icon = R.drawable.ic_lock,
                    title = t("Тестировать как бесплатный пользователь"),
                    subtitle = t("Только на этом устройстве и до перезапуска. Данные и настройки звука не меняются"),
                    checked = testing,
                    onChange = { on -> if (on) FreeTestMode.enable(user) else FreeTestMode.disable() },
                )
            }
        }
        if (testing) {
            Text(
                t(
                    "Сейчас действуют пределы бесплатного: до {playlists} своих плейлистов, перенос до {tracks} треков; сведение не звучит.",
                    mapOf("playlists" to DeepAccess.FREE_PLAYLISTS.toString(), "tracks" to DeepAccess.FREE_IMPORT_TRACKS.toString()),
                ),
                style = TypeScale.meta.style(),
                color = Theme.textSecondary,
                modifier = Modifier.padding(horizontal = Sp.s1),
            )
            Text(
                t("Сервер проверяет свои права сам: сборки, чаты, комнаты и админка остаются как у Dev."),
                style = TypeScale.meta.style(),
                color = Theme.textTertiary,
                modifier = Modifier.padding(horizontal = Sp.s1),
            )
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(Ctl.m)
                    .background(Theme.card, CircleShape)
                    .border(BorderStroke(Line.hair, Theme.line), CircleShape)
                    .clickable { FreeTestMode.disable() },
                contentAlignment = Alignment.Center,
            ) {
                Text(t("Выйти из режима тестирования"), style = TypeScale.small.style(FontWeight.Medium), color = Theme.text)
            }
        }
    }
}

/** Капсула теста Free над приложением: вся область нажимается для выхода из тестового режима. */
@Composable
fun FreeTestChip(modifier: Modifier = Modifier) {
    Box(
        modifier
            .sizeIn(minWidth = Ctl.l, minHeight = Ctl.l)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = t("Выйти из режима тестирования Free")) {
                FreeTestMode.disable()
            },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .background(Theme.accent, CircleShape)
                .padding(horizontal = Sp.s3, vertical = Sp.s1),
            horizontalArrangement = Arrangement.spacedBy(Sp.s1),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(t("Тест Free"), style = TypeScale.meta.style(FontWeight.SemiBold), color = Theme.accentInk)
            Icon(painterResource(R.drawable.ic_close), contentDescription = null, tint = Theme.accentInk,
                modifier = Modifier.size(IconSize.s))
        }
    }
}

@Composable
private fun InfoLine(title: String, value: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Sp.s4, vertical = Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Text(title, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text, modifier = Modifier.weight(1f))
        Text(value, style = TypeScale.small.style(), color = Theme.textSecondary, modifier = Modifier.weight(1f))
    }
}

/** Оплаченная подписка (или место в чужой) — без статуса Dev и без режима тестирования. */
private fun paidText(user: AccountUser?): String {
    val server = SubscriptionSignature.verified(user)?.copy(dev = false)
    val paid = SonarDeep.subscriptionOf(null, server)
    if (paid.tier != SonarDeep.Tier.Deep) return t("Нет оплаченной подписки")
    val plan = SonarDeep.plan(paid.plan)?.name ?: paid.plan.orEmpty()
    if (paid.seat) return t("Место в подписке {plan}", mapOf("plan" to plan))
    val until = paid.until ?: return t("Sonar Deep {plan}", mapOf("plan" to plan))
    return t("Sonar Deep {plan}", mapOf("plan" to plan)) + " · " +
        t("Общий срок подписки до {date}", mapOf("date" to SonarDeep.dateText(until, Locale.forLanguageTag(I18n.lang.code))))
}

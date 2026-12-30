package com.folzy.sonar.features.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.EqDevice
import com.folzy.sonar.playback.EqLayer
import com.folzy.sonar.playback.EqLayerState
import com.folzy.sonar.playback.EqProfiles
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileRow(content: @Composable () -> Unit) {
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = Sp.gutter),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalArrangement = Arrangement.spacedBy(Sp.s2)) { content() }
}

@Composable
private fun Caption(text: String) {
    Text(text, color = Theme.textSecondary, style = TypeScale.small.style(), modifier = Modifier.padding(horizontal = Sp.gutter))
}

@Composable
internal fun EqProfileActions(profiles: EqProfiles, shown: EqLayerState, name: String, enabled: Boolean) {
    var expanded by remember(shown.generation) { mutableStateOf(false) }
    val mix = shown.compare
    val layer = when (shown.layer) {
        EqLayer.Track -> t("Трек")
        EqLayer.Session -> t("Сессия")
        EqLayer.Device -> t(checkNotNull(shown.device).title)
        EqLayer.Global -> t("Для всех треков")
    }
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        if (mix == null) {
            Caption(t("Сейчас") + " · " + layer + " · " + name)
            ProfileRow {
                Chip(t("Сравнить пресеты"), false, enabled, { profiles.compare(name, shown) })
                Chip(t("Профили звука"), expanded, true, { expanded = !expanded })
            }
            if (expanded) Profiles(profiles, shown)
        } else {
            DisposableEffect(mix.token) {
                onDispose { profiles.finish(mix.token, false) }
            }
            val label = t("Баланс A/B")
            Caption(t("Выбери A или B, затем пресет"))
            ProfileRow {
                Chip("A · " + mix.a.name, !mix.pickB, true, { profiles.preview(mix.token) { it.copy(pickB = false, percent = 0) } })
                Chip("B · " + mix.b.name, mix.pickB, true, { profiles.preview(mix.token) { it.copy(pickB = true, percent = 100) } })
            }
            Caption(label + " · " + (100 - mix.percent) + " / " + mix.percent + " · " + layer)
            Slider(mix.percent.toFloat(), { amount -> profiles.preview(mix.token) { it.copy(percent = amount.roundToInt()) } },
                Modifier.padding(horizontal = Sp.gutter).semantics { contentDescription = label },
                valueRange = 0f..100f,
                colors = SliderDefaults.colors(thumbColor = Theme.text, activeTrackColor = Theme.text,
                    inactiveTrackColor = Theme.text.copy(alpha = 0.2f)))
            ProfileRow {
                Chip(t("Сохранить смесь"), true, enabled, { profiles.finish(mix.token, true) })
                Chip(t("Отмена"), false, true, { profiles.finish(mix.token, false) })
            }
        }
    }
}

private enum class EqConfirmation { Replace, Link, Forget }

@Composable
private fun Profiles(profiles: EqProfiles, shown: EqLayerState) {
    var target by remember(shown.generation, shown.device) { mutableStateOf(shown.device ?: EqDevice.Headphones) }
    var confirm by remember(shown, target) { mutableStateOf<EqConfirmation?>(null) }
    val output = shown.output
    val linked = shown.saved.links[output?.key]
    val hasCurve = target in shown.saved.profiles
    val label = t(target.title)
    val save = t("Сохранить в профиль «{name}»", mapOf("name" to label))
    val forget = t("Отвязать все выходы ({n})", mapOf("n" to shown.saved.links.size.toString()))
    val consent = t("При выборе этого выхода профиль включится автоматически. Привязка хранится на этом устройстве.")
    Caption(t("Сначала действует EQ трека, затем сессии, затем устройства."))
    ProfileRow {
        if (shown.ref != null) {
            val action = when {
                shown.track == null -> t("Сохранить для этого трека")
                shown.trackOn -> t("Снять EQ трека")
                else -> t("Использовать EQ трека")
            }
            Chip(action, shown.trackOn, true, { profiles.toggleTrack(shown) })
        }
        Chip(if (shown.session == null) t("Использовать до выхода") else t("Снять EQ сессии"),
            shown.session != null, true, { profiles.toggleSession(shown) })
        if (shown.device != null) Chip(t("Для всех треков"), false, true, { profiles.useDevice(null, shown) })
    }
    ProfileRow {
        for (device in EqDevice.entries) {
            Chip(t(device.title), device == target, true, { target = device })
        }
    }
    ProfileRow {
        if (hasCurve) Chip(t("Применить") + " · " + label, shown.device == target, true, { profiles.useDevice(target, shown) })
        Chip(save, false, true, {
            if (hasCurve) confirm = EqConfirmation.Replace else profiles.saveDevice(target, shown)
        })
    }
    if (output == null) Caption(t("Для привязки нужен активный аудиовыход с постоянным адресом."))
    else {
        Caption(listOfNotNull(t("Устройство вывода"), output.label.takeIf { it.isNotBlank() }, linked?.let { t(it.title) })
            .joinToString(" · "))
    }
    ProfileRow {
        if (output != null && linked != target && hasCurve) {
            Chip(t("Привязать к этому выходу"), false, true, { confirm = EqConfirmation.Link })
        }
        if (linked != null) Chip(t("Отвязать от этого выхода"), false, true, { profiles.link(null, shown) })
        if (shown.saved.links.isNotEmpty()) Chip(forget, false, true, { confirm = EqConfirmation.Forget })
    }
    confirm?.let { action ->
        val (title, message, apply) = when (action) {
            EqConfirmation.Replace -> Triple(t("Заменить профиль?"), save, t("Сохранить"))
            EqConfirmation.Link -> Triple(t("Привязать к этому выходу"), label + " · " + consent, t("Привязать"))
            EqConfirmation.Forget -> Triple(t("Удалить все привязки?"), forget, t("Удалить"))
        }
        ConfirmDialog(title, message, apply, onConfirm = {
            when (action) {
                EqConfirmation.Replace -> profiles.saveDevice(target, shown)
                EqConfirmation.Link -> profiles.link(target, shown)
                EqConfirmation.Forget -> profiles.unlinkAll(shown)
            }
            confirm = null
        }, onDismiss = { confirm = null }, destructive = action != EqConfirmation.Link)
    }
}

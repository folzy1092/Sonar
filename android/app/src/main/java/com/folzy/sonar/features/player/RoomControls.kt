package com.folzy.sonar.features.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.rooms.Room
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.core.rooms.RoomCore
import com.folzy.sonar.core.rooms.RoomLive
import com.folzy.sonar.core.rooms.RoomPlan
import com.folzy.sonar.playback.SoundMath
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.util.Locale

/** Комната, полный плеер и панель скорости читают один снимок. Поправка движка на экран не попадает. */
internal data class RoomControls(val room: Room?, val me: String, val localPaused: Boolean) {
    private val hasTrack = room != null && room.isMember(me) && RoomPlan.currentRef(room) != null
    val canSeek = hasTrack && room != null && RoomCore.canControl(room, me)
    val canNext = canSeek && room != null && room.pos < room.queue.lastIndex
    val canPrevious = canSeek && room != null && room.pos > 0
    val playing = hasTrack && room?.playing == true && !localPaused
    val canToggle = hasTrack && (room?.host == me || playing || localPaused)

    val pauseNote: String? get() = when {
        localPaused -> t("Пауза у тебя")
        hasTrack && room?.playing == false && room.host != me -> t("Хост поставил на паузу")
        else -> null
    }

    val toggleLabel: String get() = when {
        localPaused -> t("Вернуться в эфир")
        playing -> t("Пауза")
        else -> t("Играть")
    }

    val speedRestriction: String? get() = when {
        room == null || RoomCore.validSpeed(room.speed) == null -> t("Эта комната не поддерживает смену скорости")
        !RoomCore.canChangeSpeed(room, me) -> t("Скорость меняет хост или диджей")
        else -> null
    }

    fun speedLabel(preview: Double? = null): String {
        val speed = String.format(Locale.forLanguageTag(I18n.lang.code), "%.2f×", preview ?: room?.rate ?: 1.0)
        return t("В комнате {speed}", mapOf("speed" to speed))
    }
}

@Composable
internal fun roomControls(context: String?): RoomControls? {
    if (!RoomContext.isRoom(context)) return null
    val live = SonarApp.rooms
    val room by live.room.collectAsState()
    val paused by live.localPaused.collectAsState()
    return RoomControls(room?.takeIf { !it.closed && RoomContext.of(it.id) == context }, live.me, paused)
}

@Composable
internal fun RoomSpeedControl(controls: RoomControls, live: RoomLive) {
    val room = controls.room
    val session = live.session
    val waiting by live.awaitingConfirmation.collectAsState()
    key(session, room?.id, room?.rev, waiting) {
        var preview by remember { mutableStateOf<Double?>(null) }
        val reason = controls.speedRestriction ?: if (waiting) t("Ждём подтверждения") else null
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            Text(controls.speedLabel(preview), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
            if (reason != null) {
                Text(reason, style = TypeScale.small.style(), color = Theme.textSecondary)
            } else if (room != null) {
                DrumRuler(
                    value = room.rate,
                    range = SoundMath.RATE_MIN..SoundMath.RATE_MAX,
                    step = SoundSheetLogic.RATE_STEP,
                    description = t("Скорость"),
                    medium = SoundSheetLogic.RATE_MEDIUM,
                    major = SoundSheetLogic.RATE_MAJOR,
                    label = SoundSheetLogic::presetLabel,
                    reset = 1.0,
                    onPreview = { preview = it },
                    onChange = { live.changeSpeed(room.id, session, room.rev, SoundMath.clampRate(it)) },
                )
            }
        }
    }
}

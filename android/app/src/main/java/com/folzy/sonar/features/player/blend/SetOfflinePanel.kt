package com.folzy.sonar.features.player.blend

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.blend.SetTimingInputs
import com.folzy.sonar.core.blend.SetResult
import com.folzy.sonar.core.downloads.DownloadPlan
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.blend.BlendAnalysisFiles
import com.folzy.sonar.playback.blend.BlendSetOffline
import com.folzy.sonar.playback.blend.BlendSetState
import com.folzy.sonar.playback.blend.OfflineSetCheck
import com.folzy.sonar.playback.blend.SetIssue
import com.folzy.sonar.playback.blend.SetSwap
import com.folzy.sonar.playback.blend.issue
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Проверка живёт ровно столько, сколько показанный порядок и владелец. Файлы читаются вне UI. */
internal class SetFileReview(
    val snapshot: BlendSetState,
    private val result: SetResult,
    private val offline: Boolean,
    private val scope: CoroutineScope,
    private val local: BlendSetOffline,
    private val source: () -> List<Track>,
) {
    var report by mutableStateOf<OfflineSetCheck?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var failure by mutableStateOf<String?>(null)
        private set

    fun allows(ref: String): Boolean {
        val replacement = snapshot.replacedSlot?.let { snapshot.tracks[it].ref }
        if (!offline && ref != replacement) return true
        return report?.missing?.none { snapshot.tracks[it].ref == ref } == true
    }

    private fun current(): Boolean = snapshot === SonarApp.blendSets.state.value &&
        snapshot.ownerGeneration == SonarApp.account.ownerGeneration.value && offline == SonarApp.offline.isOn &&
        snapshot.issue(result, source(), false, false) { true } != SetIssue.ORDER

    private fun run(action: suspend () -> Unit) {
        if (busy || !current()) return
        busy = true
        failure = null
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                report = null
                failure = "Проверь файлы ещё раз."
            } finally {
                busy = false
            }
        }
    }

    fun check(play: (suspend () -> Unit)? = null) = run {
        val next = withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()
            local.check(snapshot, result) { job.ensureActive() }
        }
        if (!current()) return@run
        report = next
        if (next.missing.isEmpty() || (!offline && snapshot.replacedSlot !in next.missing)) play?.invoke()
    }

    fun beforePlay(onTimingChanged: () -> Unit, play: () -> Unit) {
        val intent = PlaybackCommands.intentGeneration
        suspend fun verify() {
            if (snapshot.minutes > 0) {
                val vocals = withContext(Dispatchers.Default) {
                    snapshot.tracks.map { track ->
                        currentCoroutineContext().ensureActive()
                        snapshot.found[track.ref]?.let { SonarApp.lyrics.blendVocals(track.ref, it.durationMs)?.timing }
                    }
                }
                if (!current() || intent != PlaybackCommands.intentGeneration) return
                val bridge = SonarApp.blendBridge
                val fresh = SetTimingInputs(bridge.settings(), bridge.crossfadeSec, bridge.pitchLinked, vocals)
                if (!SonarApp.blendSets.confirmTiming(snapshot, fresh)) {
                    onTimingChanged()
                    return
                }
            }
            if (current() && intent == PlaybackCommands.intentGeneration) play()
        }
        if (offline || snapshot.replacedSlot != null) check { verify() } else run { verify() }
    }

    fun swap(undo: Boolean) = run {
        val slot = if (undo) snapshot.replacedSlot else report?.missing?.singleOrNull()
        if (slot == null) return@run
        val alternative = if (undo) null else report?.alternative ?: return@run
        val bridge = SonarApp.blendBridge
        val outcome = SonarApp.blendSets.replaceOffline(
            snapshot, slot, alternative, local, bridge.settings(), bridge.crossfadeSec, bridge.pitchLinked,
            active = { current() && (alternative == null || source().none { it.ref == alternative.track.ref }) },
        ) { ref, duration -> SonarApp.lyrics.blendVocals(ref, duration)?.timing }
        failure = when (outcome) {
            SetSwap.APPLIED -> null
            SetSwap.PINNED -> "Сначала открепи этот трек."
            SetSwap.TOO_LONG -> "Замена не помещается в сет. Выбери другую длину."
            SetSwap.STALE -> {
                report = null
                "Проверь файлы ещё раз."
            }
        }
    }
}

@Composable
internal fun rememberSetFileReview(
    state: BlendSetState, result: SetResult?, offline: Boolean, source: () -> List<Track>,
): SetFileReview? {
    if (result == null) return null
    val currentSource by rememberUpdatedState(source)
    val files = rememberSetFiles()
    return key(state.session, state.revision, state.pins, offline) {
        val scope = rememberCoroutineScope()
        val review = remember(state) { SetFileReview(state, result, offline, scope, files) { currentSource() } }
        LaunchedEffect(review) {
            if (offline || state.replacedSlot != null) review.check()
        }
        review
    }
}

@Composable
internal fun rememberSetFiles(): BlendSetOffline {
    val context = LocalContext.current.applicationContext
    return remember(context) {
        BlendSetOffline(
            localFile = { ref -> SonarApp.downloads.localFile(ref) ?: SonarApp.waveCache.localFile(ref) },
            localTracks = {
                // Плеер сначала ищет полную загрузку. При обрыве остаётся карточка кэша волны.
                val wave = SonarApp.waveCache.tracks
                val refs = wave.mapTo(hashSetOf()) { it.ref }
                SonarApp.downloads.downloaded.value.filter { it.ref !in refs || SonarApp.downloads.localFile(it.ref) != null } + wave
            },
            savedAnalysis = { ref -> SonarApp.blend.peek(ref)
                ?: BlendAnalysisFiles.read(listOf(ref), BlendAnalysisFiles.directory(context.filesDir))[ref] },
        )
    }
}

@Composable
internal fun SetOfflinePanel(review: SetFileReview, actionWidth: Dp) {
    val report = review.report
    val slot = report?.missing?.singleOrNull()
    val undo = review.snapshot.replacedSlot
    val action = Modifier.widthIn(max = actionWidth).heightIn(min = 48.dp)
    if (report != null) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            Column(Modifier.weight(1f)) {
                Text(t("Офлайн: {ready} из {total} · {size}", mapOf("ready" to report.ready.toString(),
                    "total" to report.total.toString(), "size" to if (report.bytes == 0L) t("{n} МБ", mapOf("n" to "0"))
                    else DownloadPlan.bytesText(report.bytes))),
                    style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text)
                Text(t("С анализом: {count} из {total}", mapOf("count" to report.analyzed.toString(),
                    "total" to report.total.toString())), style = TypeScale.meta.style(), color = Theme.textSecondary)
            }
            BlendPill(t("Проверить офлайн"), false, action, enabled = !review.busy) { review.check() }
        }
    }
    if (slot != null || undo != null) {
        val pinned = (undo ?: slot) in review.snapshot.pins
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            Column(Modifier.weight(1f)) {
                if (undo != null) {
                    Text(requireNotNull(review.snapshot.offlineOriginal).second.title,
                        style = TypeScale.small.style(), color = Theme.text)
                } else if (slot != null) {
                    Text(t("Нет на устройстве: {title}", mapOf("title" to review.snapshot.tracks[slot].title)),
                        style = TypeScale.small.style(), color = Theme.text)
                }
                val candidate = if (undo != null) review.snapshot.tracks[undo] else report?.alternative?.track
                val note = when {
                    pinned -> t("Сначала открепи этот трек.")
                    candidate != null -> t("Вместо него: {title}", mapOf("title" to listOf(candidate.title, candidate.artist)
                        .filter { it.isNotBlank() }.joinToString(" · ")))
                    else -> t("На устройстве нет подходящей замены.")
                }
                Text(note, style = TypeScale.meta.style(), color = Theme.textSecondary)
            }
            if (!pinned && (undo != null || report?.alternative != null)) {
                BlendPill(if (undo != null) t("Отменить") else t("Заменить"), false, action, enabled = !review.busy) {
                    review.swap(undo != null)
                }
            }
        }
    }
    review.failure?.let { Text(t(it), style = TypeScale.small.style(), color = Theme.text) }
}

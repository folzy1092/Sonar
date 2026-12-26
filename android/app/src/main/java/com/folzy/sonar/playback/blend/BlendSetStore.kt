package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.SetBuilder
import com.folzy.sonar.core.blend.SetCurve
import com.folzy.sonar.core.blend.SetInput
import com.folzy.sonar.core.blend.SetResult
import com.folzy.sonar.core.blend.SetRow
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Сет-билдер на Android (docs/PACK_2.md §1) — порт `ios/Sonar/Playback/BlendSetStore.swift` ↔
// `windows/src/player/blend/set-builder.svelte.ts`; менять во всех местах: досчитать анализ сведения тем трекам, у кого
// его нет («Анализирую 7 из 23»), потом порядок `SetBuilder.build` под кривую. «Играть со сведением» — очередь в порядке
// сета и включённое Сведение, ⊕ «В мои плейлисты» — «Сет · <имя> (копия)».
// Ничего не пишет на диск (как и на iPhone, и на ПК): сет живёт, пока открыта шторка. Вместо `@Observable` — [state];
// порядок под текущую кривую считается один раз на состояние (шторка читает `result` несколько раз за кадр).
// Изоляция: ответы хаба приходят с потока его скоупа, поэтому всё состояние меняется под замком; `StateFlow` читают где угодно.

/** Кто играет очередь: плеер приложения (`PlaybackEngine` на iPhone). */
interface BlendSetPlayer {
    fun play(list: List<Track>, at: Int, context: String)
}

data class BlendSetState(
    val name: String = "",
    val tracks: List<Track> = emptyList(),
    val curve: SetCurve = SetCurve.WAVE,
    val done: Int = 0,
    /** Сколько треков не вошло в сет (больше `SetBuilder.MAX_TRACKS`). */
    val cut: Int = 0,
    /** Анализы по ref; значение null — не вышло. */
    val found: Map<String, BlendAnalysis?> = emptyMap(),
    /** Один запуск сборщика. Не повторяется после пересоздания процесса. */
    val session: String? = null,
) {
    val total: Int get() = tracks.size
    val analyzing: Boolean get() = tracks.isNotEmpty() && done < total
}

/** Строка сета с треком. */
data class BlendSetItem(val track: Track, val row: SetRow)

/** Готовый сет для ⊕ «В мои плейлисты»: название и треки по порядку. */
data class BlendSetTake(val name: String, val tracks: List<Track>)

class BlendSetStore(
    private val hub: BlendAnalysisAccess,
    /** Сведение отключено дистанционно (`core/flags/RemoteFlags.kt`): сет не запускается, настройка не пишется. */
    private val blendOff: () -> Boolean = { false },
    /**
     * Сведение — Sonar Deep: без подписки при включённых пределах (и в «Тест Free») сет не запускается, `audio.blend`
     * не пишется; причину показывает сам хук (тост). true — отказ (как `guard !SonarDeep.locked` на iPhone).
     */
    private val deepRefused: () -> Boolean = { false },
    /** Включить Сведение (`audio.blend = true`): сет играет со сведением, выключить можно у плеера. */
    private val enableBlend: () -> Unit,
) {
    private val lock = Any()
    private val stateFlow = MutableStateFlow(BlendSetState())
    private var seq = 0

    /** Порядок под текущую кривую, посчитанный для этого состояния. */
    private var cached: Pair<BlendSetState, SetResult>? = null

    val state: StateFlow<BlendSetState> = stateFlow.asStateFlow()

    /** Трек сета по ref — для загрузки файла анализа (`BlendAnalysisHub.trackOf`). */
    fun track(ref: String): Track? = stateFlow.value.tracks.firstOrNull { it.ref == ref }

    fun setCurve(curve: SetCurve) {
        synchronized(lock) { stateFlow.value = stateFlow.value.copy(curve = curve) }
    }

    /** Порядок сета; null — треков нет или анализ ещё идёт. */
    fun result(): SetResult? {
        val snapshot = stateFlow.value
        if (snapshot.tracks.isEmpty() || snapshot.analyzing) return null
        synchronized(lock) {
            cached?.let { (state, result) -> if (state === snapshot) return result }
            val input = snapshot.tracks.map { track ->
                val a = snapshot.found[track.ref] ?: return@map SetInput(track.ref, null, null, null)
                SetInput(track.ref, a.bpm, a.key, a.loudness)
            }
            return SetBuilder.build(input, snapshot.curve).also { cached = snapshot to it }
        }
    }

    /** Строки сета с треками, в порядке сета. */
    fun rows(result: SetResult): List<BlendSetItem> {
        val byRef = HashMap<String, Track>()
        for (track in stateFlow.value.tracks) byRef.putIfAbsent(track.ref, track)
        return result.rows.mapNotNull { row -> byRef[row.ref]?.let { BlendSetItem(it, row) } }
    }

    fun start(list: List<Track>, name: String) {
        val all = list.distinctBy { it.ref }
        if (all.isEmpty()) return
        close()
        // анализ качает каждый трек — сет не больше `MAX_TRACKS` (Любимые на 2000 — часы трафика)
        val unique = all.take(SetBuilder.MAX_TRACKS)
        val mine = synchronized(lock) {
            seq += 1
            stateFlow.value = BlendSetState(
                name = name, tracks = unique, curve = stateFlow.value.curve, cut = all.size - unique.size,
                session = UUID.randomUUID().toString(),
            )
            cached = null
            seq
        }
        for (track in unique) {
            val ref = track.ref
            hub.requestLow(ref) { analysis -> answered(mine, ref, analysis) }
        }
    }

    private fun answered(mine: Int, ref: String, analysis: BlendAnalysis?) {
        synchronized(lock) {
            if (mine != seq) return
            val now = stateFlow.value
            stateFlow.value = now.copy(found = now.found + (ref to analysis), done = now.done + 1)
        }
    }

    fun close(session: String? = null) {
        val refs = synchronized(lock) {
            if (session != null && session != stateFlow.value.session) return
            seq += 1
            val old = stateFlow.value.tracks.map { it.ref }
            stateFlow.value = BlendSetState(curve = stateFlow.value.curve)
            cached = null
            old
        }
        // ещё не начатые анализы этого сета больше не нужны (идущие доработают)
        if (refs.isNotEmpty()) hub.cancel(refs)
    }

    val title: String get() = t("Сет · {name}", mapOf("name" to stateFlow.value.name))

    /** Очередь в порядке сета со Сведением (Sonar Deep — как кнопка у плеера; выключить можно там же). */
    fun play(player: BlendSetPlayer) {
        if (blendOff()) return
        val result = result() ?: return
        // сет — сведение, Sonar Deep: без подписки настройку не пишем, сет не запускаем, причина — тостом
        if (deepRefused()) return
        val list = rows(result).map { it.track }
        if (list.isEmpty()) return
        val context = title
        enableBlend()
        close()
        player.play(list, 0, context)
    }

    /** Готовый сет для ⊕ «В мои плейлисты» (COMMUNITY Э10): название и треки по порядку; сборщик закрывается. */
    fun take(): BlendSetTake? {
        val result = result() ?: return null
        val list = rows(result).map { it.track }
        val name = title
        close()
        return BlendSetTake(name, list)
    }
}

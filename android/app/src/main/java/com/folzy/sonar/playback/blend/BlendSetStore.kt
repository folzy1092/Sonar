package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendSettings
import com.folzy.sonar.core.blend.BlendVocalTiming
import com.folzy.sonar.core.blend.SetBuilder
import com.folzy.sonar.core.blend.SetCurve
import com.folzy.sonar.core.blend.SetEnergy
import com.folzy.sonar.core.blend.SetInput
import com.folzy.sonar.core.blend.SetResult
import com.folzy.sonar.core.blend.SetRow
import com.folzy.sonar.core.blend.SetSlots
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Сет-билдер на Android (docs/PACK_2.md §1) — порт `ios/Sonar/Playback/BlendSetStore.swift` ↔
// `windows/src/player/blend/set-builder.svelte.ts`; менять во всех местах: досчитать анализ сведения тем трекам, у кого
// его нет («Анализирую 7 из 23»), потом порядок `SetBuilder.build` под кривую. «Играть со сведением» — очередь в порядке
// сета и включённое Сведение, ⊕ «В мои плейлисты» — «Сет · <имя> (копия)».
// Черновик живёт, пока открыта шторка. Версии пишутся отдельно и только по команде пользователя;
// порядок под текущую кривую считается один раз на состояние (шторка читает `result` несколько раз за кадр).
// Изоляция: ответы хаба приходят с потока его скоупа, поэтому всё состояние меняется под замком; `StateFlow` читают где угодно.

/** Кто играет очередь: плеер приложения (`PlaybackEngine` на iPhone). */
interface BlendSetPlayer {
    fun play(list: List<Track>, at: Int, context: String)
    fun playSet(list: List<Track>, context: String, source: SetList?, slots: List<Int>, replaced: Int?) =
        play(list, 0, context)
}

data class BlendSetState(
    val name: String = "",
    val tracks: List<Track> = emptyList(),
    val curve: SetCurve = SetCurve.WAVE,
    val energy: SetEnergy? = null,
    val done: Int = 0,
    /** Сколько треков не вошло в сет (больше `SetBuilder.MAX_TRACKS`). */
    val cut: Int = 0,
    /** Анализы по ref; значение null — не вышло. */
    val found: Map<String, BlendAnalysis?> = emptyMap(),
    /** Один запуск сборщика. Не повторяется после пересоздания процесса. */
    val session: String? = null,
    val ownerGeneration: Long = 0,
    /** 0 — без ограничения, исходный режим сборщика. */
    val minutes: Int = 0,
    val timed: TimedSet? = null,
    /** Пока пересчитывается та же цель, оставляем прежние строки на экране, без действий. */
    val pending: TimedSet? = null,
    val timeFailed: Boolean = false,
    val revision: Long = 0,
    /** Индексы в исходном списке, а не позиции в отсортированном предпросмотре. */
    val pins: Set<Int> = emptySet(),
    /** Видимый порядок после пересборки и в конце кандидаты за границей выбранного времени. */
    val order: List<Int>? = null,
    val pinsDoNotFit: Boolean = false,
    /** Исходное вхождение для проверки списка и отмены замены. Не сохраняется вместе с копией. */
    val offlineOriginal: Pair<Int, Track>? = null,
    val replacementVersion: SetFileVersion? = null,
    /** Исходные ref, в том числе за пределами первых 100 мест. Хвост не отправляем на анализ. */
    val sourceRefs: Set<String> = tracks.mapTo(hashSetOf()) { it.ref },
    val sourceList: SetList? = null,
    val sourceCards: List<SetCard> = emptyList(),
) {
    val replacedSlot: Int? get() = offlineOriginal?.first
    /** Для повторных вхождений достаточно одного анализа файла. */
    val total: Int = tracks.mapTo(HashSet()) { it.ref }.size
    val analyzing: Boolean get() = tracks.isNotEmpty() && done < total
}

/** Перемешивание и отсутствие файла мешают воспроизведению, но не сохранению копии. */
internal enum class SetIssue(val message: String) {
    ORDER("Порядок плейлиста изменился. Собери сет заново."),
    SHUFFLE("Чтобы сохранить места, выключи перемешивание."),
    UNAVAILABLE("Не все треки доступны. Собери сет заново."),
}

/** До нажатия и повторно в момент действия проверяем именно показанные вхождения. */
internal fun BlendSetState.issue(
    result: SetResult?, current: List<Track>, shuffle: Boolean, offline: Boolean = false, allowed: (String) -> Boolean,
): SetIssue? {
    if (result == null) return null
    for (row in result.rows) {
        val slot = row.slot ?: return SetIssue.ORDER
        val live = current.getOrNull(slot) ?: return SetIssue.ORDER
        val draft = tracks.getOrNull(slot) ?: return SetIssue.ORDER
        val original = if (slot == replacedSlot) requireNotNull(offlineOriginal).second else draft
        if (draft.ref != row.ref || !original.sameRecording(live)) {
            return SetIssue.ORDER
        }
    }
    if (pins.isNotEmpty() && shuffle) return SetIssue.SHUFFLE
    for (row in result.rows) {
        val slot = requireNotNull(row.slot)
        if (slot != replacedSlot && !offline && pins.isEmpty()) continue
        val actual = if (slot == replacedSlot) tracks[slot] else current[slot]
        if (!actual.available || !allowed(actual.ref)) return SetIssue.UNAVAILABLE
    }
    return null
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
    /** Последний подтверждённый порядок, пока проверяем, вместятся ли его закрепления. */
    private var previous: BlendSetState? = null

    /** Порядок под текущую кривую, посчитанный для этого состояния. */
    private var cached: Pair<BlendSetState, SetResult>? = null

    /** По одному базовому прогнозу на длительность. Закрепления, скорость, текст или
     * настройки меняют базу, перетаскивание узла ручной кривой — нет. */
    private data class Baseline(
        val tracks: List<TimedTrack>, val settings: BlendSettings, val crossfadeSec: Double,
        val curve: SetCurve, val pins: Set<Int>, val order: List<Int>?,
    )
    private val baselines = mutableMapOf<Int, Pair<Baseline, TimedSet>>()

    val state: StateFlow<BlendSetState> = stateFlow.asStateFlow()

    /** Трек сета по ref — для загрузки файла анализа (`BlendAnalysisHub.trackOf`). */
    fun track(ref: String): Track? = stateFlow.value.tracks.firstOrNull { it.ref == ref }

    internal fun toggle(slot: Int) = synchronized(lock) {
        val state = stateFlow.value
        val result = resultOf(state) ?: return@synchronized
        if (result.rows.none { it.slot == slot }) return@synchronized
        val pins = if (slot in state.pins) state.pins - slot else state.pins + slot
        val order = if (state.energy == null) state.order else if (pins.isEmpty()) null else {
            val visible = result.rows.map { requireNotNull(it.slot) }
            visible + state.tracks.indices.filterNot { it in visible }
        }
        val next = state.copy(pins = pins, order = order, pinsDoNotFit = false, timeFailed = false)
        cached = next to result
        stateFlow.value = next
    }

    internal fun canRebuild(): Boolean = synchronized(lock) {
        val state = stateFlow.value
        SetSlots.canRebuild(resultOf(state)?.rows.orEmpty(), state.pins)
    }

    internal fun rebuild() = synchronized(lock) {
        if (canRebuild()) select(stateFlow.value, rebuild = true)
    }

    internal fun setEnergy(energy: SetEnergy) = synchronized(lock) {
        val state = stateFlow.value
        if (state.session != null && state.energy != energy) select(state, energy = energy)
    }

    fun setCurve(curve: SetCurve) = synchronized(lock) {
        val state = stateFlow.value
        if (state.curve != curve || state.energy != null) select(state, curve = curve, energy = null)
    }

    internal fun setMinutes(minutes: Int) = synchronized(lock) {
        val state = stateFlow.value
        if (minutes in BlendSetTime.lengths && (state.minutes != minutes || state.timeFailed)) {
            select(state, minutes = minutes)
        }
    }

    private fun select(
        state: BlendSetState, minutes: Int = state.minutes, curve: SetCurve = state.curve,
        rebuild: Boolean = false, energy: SetEnergy? = state.energy,
    ) {
        val confirmed = previous ?: state
        val order = if (!rebuild && energy != null && state.energy != null) {
            // Перемещение узлов не меняет состав промежутков и порядок для базового расчёта.
            state.order
        } else if (rebuild || state.pins.isNotEmpty()) {
            val input = confirmed.inputs()
            val before = resultOf(confirmed)?.rows.orEmpty().map { requireNotNull(it.slot) }
            val visible = if (rebuild || curve != confirmed.curve || (confirmed.energy != null && energy == null)) {
                SetSlots.order(input, before, confirmed.pins, curve, rebuild)
            } else before
            val rest = input.indices.filterNot { it in before }
            visible + SetSlots.order(input, rest, emptySet(), curve, false)
        } else null
        previous = confirmed.takeIf { state.pins.isNotEmpty() && minutes > 0 }
        stateFlow.value = state.copy(
            minutes = minutes, curve = curve, energy = energy, order = order, revision = state.revision + 1,
            pending = (state.timed ?: state.pending).takeIf { state.minutes == minutes },
            timed = null, timeFailed = false, pinsDoNotFit = false,
        )
    }

    /** Считаем только в открытом листе и по готовым картам. Смена цели, кривой или сессии отменяет ответ. */
    internal suspend fun forecast(
        snapshot: BlendSetState,
        settings: BlendSettings,
        crossfadeSec: Double,
        linked: Boolean,
        vocals: (String, Double) -> BlendVocalTiming?,
    ) {
        if (snapshot !== stateFlow.value || snapshot.minutes == 0 || snapshot.analyzing ||
            snapshot.timed != null || snapshot.timeFailed || snapshot.session == null
        ) return
        val answer = try {
            withContext(Dispatchers.Default) {
                val task = currentCoroutineContext()
                fun current() {
                    task.ensureActive()
                    if (snapshot !== stateFlow.value) throw CancellationException()
                }
                val rows = snapshot.timeline(linked, vocals, ::current)
                val base = Baseline(rows, settings, crossfadeSec, snapshot.curve, snapshot.pins, snapshot.order)
                fun build(energy: SetEnergy? = null, count: Int = 0) = BlendSetTime.build(
                    rows, snapshot.curve, snapshot.minutes, settings, crossfadeSec,
                    order = snapshot.order, preserveOccurrences = true, energy = energy,
                    horizon = count, pins = snapshot.pins, checkActive = ::current,
                )
                val saved = synchronized(lock) { baselines[snapshot.minutes] }
                val baseline = saved?.takeIf { it.first == base }?.second ?: build().also {
                    synchronized(lock) {
                        current()
                        baselines[snapshot.minutes] = base to it
                    }
                }
                current()
                if (snapshot.energy == null) baseline else build(snapshot.energy, baseline.result.rows.size)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        synchronized(lock) {
            if (snapshot !== stateFlow.value) return
            val before = previous
            previous = null
            if (before != null) {
                val slots = resultOf(before)?.rows.orEmpty().map { requireNotNull(it.slot) }
                val after = answer?.result?.rows.orEmpty().map { requireNotNull(it.slot) }
                if (!SetSlots.fits(slots, after, before.pins)) {
                    stateFlow.value = before.copy(
                        revision = snapshot.revision + 1, pinsDoNotFit = answer != null, timeFailed = answer == null,
                    )
                    return
                }
            }
            stateFlow.value = snapshot.copy(timed = answer, pending = null, timeFailed = answer == null)
        }
    }

    /** Изменившийся прогноз сначала показываем. До повторного нажатия очередь не меняется. */
    internal fun confirmTiming(snapshot: BlendSetState, fresh: SetTimingInputs): Boolean = synchronized(lock) {
        if (snapshot !== stateFlow.value || snapshot.session == null) return@synchronized false
        if (snapshot.minutes == 0 || snapshot.timed?.inputs == fresh) return@synchronized true
        baselines.clear()
        select(snapshot)
        false
    }

    /** Порядок сета; null — треков нет или анализ ещё идёт. */
    fun result(): SetResult? = synchronized(lock) { resultOf(stateFlow.value) }

    private fun BlendSetState.inputs() = tracks.map { track ->
        val a = found[track.ref]
        SetInput(track.ref, a?.bpm, a?.key, a?.loudness)
    }

    /** Новый сет сбрасывает скорость как Attempt.Plain. Связь тона, как в ServiceDeckHost, остаётся. */
    private fun BlendSetState.timeline(
        linked: Boolean, vocals: (String, Double) -> BlendVocalTiming?, active: () -> Unit,
    ) = tracks.map { track ->
        active()
        val a = found[track.ref]
        TimedTrack(track.ref, track.durationMs.toDouble(), a, rate = 1.0, linked = linked,
            vocals = a?.let { vocals(track.ref, it.durationMs) })
    }

    /** Нулевая замена отменяет предыдущую. Ни файл, ни очередь, ни исходный список не меняются. */
    internal suspend fun replaceOffline(
        snapshot: BlendSetState, slot: Int, replacement: LocalSetTrack?, offline: BlendSetOffline,
        settings: BlendSettings, crossfadeSec: Double, linked: Boolean,
        active: () -> Boolean, vocals: (String, Double) -> BlendVocalTiming?,
    ): SetSwap {
        if (snapshot !== stateFlow.value || !active()) return SetSwap.STALE
        val before = result()?.rows?.map { requireNotNull(it.slot) } ?: return SetSwap.STALE
        if (slot in snapshot.pins) return SetSwap.PINNED
        val old = snapshot.tracks.getOrNull(slot) ?: return SetSwap.STALE
        val newTrack = if (replacement == null) {
            snapshot.offlineOriginal?.takeIf { it.first == slot }?.second ?: return SetSwap.STALE
        } else {
            if (slot !in before || snapshot.offlineOriginal != null ||
                replacement.track.ref in snapshot.sourceRefs) return SetSwap.STALE
            replacement.track
        }
        val tracks = snapshot.tracks.toMutableList().apply { set(slot, newTrack) }
        val found = if (replacement == null) snapshot.found - old.ref
            else snapshot.found + (newTrack.ref to replacement.analysis?.takeIf { it.matches(newTrack) })
        val draft = snapshot.copy(
            tracks = tracks, found = found, done = tracks.distinctBy { it.ref }.size,
            revision = snapshot.revision + 1, pending = null, timeFailed = false, pinsDoNotFit = false,
            offlineOriginal = if (replacement == null) null else slot to old,
            replacementVersion = replacement?.version,
        )
        val timed = if (snapshot.minutes == 0) null else withContext(Dispatchers.Default) {
            val job = currentCoroutineContext()
            fun current() {
                job.ensureActive()
                if (snapshot !== stateFlow.value) throw CancellationException()
            }
            val tail = (snapshot.order ?: tracks.indices.toList()).filterNot { it in before }
            BlendSetTime.build(
                draft.timeline(linked, vocals, ::current), draft.curve, draft.minutes, settings, crossfadeSec,
                order = before + tail, preserveOccurrences = true, frozenCount = before.size, checkActive = ::current,
            )
        }
        val after = timed?.result ?: SetSlots.rank(draft.inputs(), before)
        if (after.rows.map { it.slot } != before) return SetSwap.TOO_LONG
        if (replacement != null) {
            val valid = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                offline.stillAvailable(snapshot, before, slot, replacement) { job.ensureActive() }
            }
            if (!valid) return SetSwap.STALE
        }
        if (!active()) return SetSwap.STALE
        synchronized(lock) {
            if (snapshot !== stateFlow.value) return SetSwap.STALE
            val next = draft.copy(timed = timed)
            cached = next to after
            previous = null
            baselines.clear()
            stateFlow.value = next
        }
        return SetSwap.APPLIED
    }

    /** Перед восстановлением сохраняем именно показанный черновик. Ни очередь, ни звук здесь не изменяются. */
    internal suspend fun recordVersion(
        snapshot: BlendSetState, archive: SetVersionFiles, local: BlendSetOffline,
        settings: BlendSettings, crossfadeSec: Double, linked: Boolean,
        restore: SetVersion? = null, active: () -> Boolean, vocals: (String, Double) -> BlendVocalTiming?,
    ): SetEntry {
        fun live() = snapshot === stateFlow.value && active()
        check(live() && snapshot.sourceList != null)
        val current = checkNotNull(result())
        val order = current.rows.map { requireNotNull(it.slot) }
        val replacement = snapshot.replacedSlot?.let { slot ->
            val track = snapshot.tracks[slot]
            SetReplacement(slot, track.ref, track.durationMs, checkNotNull(snapshot.replacementVersion).stamp(),
                track.title, track.artist)
        }
        val draft = withContext(Dispatchers.Default) {
            val job = currentCoroutineContext()
            fun checkActive() {
                job.ensureActive()
                check(snapshot === stateFlow.value)
            }
            val map = snapshot.timeline(linked, vocals, ::checkActive)
            val cuts = BlendSetTime.points(map, order, settings, crossfadeSec, ::checkActive)
            SetVersion(1, UUID.randomUUID().toString(), System.currentTimeMillis(), snapshot.sourceCards, order,
                snapshot.pins.sorted(), snapshot.curve.name.lowercase(), snapshot.minutes,
                snapshot.energy?.let { listOf(it.warmup, it.peak, it.finish) }, replacement, cuts,
                snapshot.timed?.durationMs, beforeRestore = restore != null)
        }
        check(live())
        val selected = if (restore != null) withContext(Dispatchers.IO) {
            // Даже при совпадении всех песен нельзя принять карточку из другого архива.
            check(archive.read(restore.entry()) == restore && restore.source == snapshot.sourceCards)
            restore.replacement?.let { checkNotNull(local.recover(snapshot, it)) }
        } else null
        val restored = if (restore == null) null else withContext(Dispatchers.Default) {
            val tracks = snapshot.tracks.toMutableList()
            val found = snapshot.found.toMutableMap()
            snapshot.offlineOriginal?.let { (slot, track) ->
                found.remove(tracks[slot].ref)
                tracks[slot] = track
            }
            val original = restore.replacement?.let { saved ->
                val replacementTrack = checkNotNull(selected)
                val old = tracks.set(saved.slot, replacementTrack.track)
                found[saved.ref] = replacementTrack.analysis
                saved.slot to old
            }
            val next = snapshot.copy(
                tracks = tracks, found = found, done = tracks.distinctBy { it.ref }.size,
                offlineOriginal = original, replacementVersion = selected?.version, pins = restore.pins.toSet(),
                order = restore.order + tracks.indices.filterNot { it in restore.order },
                curve = SetCurve.valueOf(restore.curve.uppercase()), minutes = restore.minutes,
                energy = restore.energy?.let { SetEnergy(it[0], it[1], it[2]) },
                pending = null, timed = null, timeFailed = false, pinsDoNotFit = false, revision = snapshot.revision + 1,
            )
            val job = currentCoroutineContext()
            val timed = if (next.minutes == 0) null else BlendSetTime.build(
                next.timeline(linked, vocals, job::ensureActive), next.curve, next.minutes, settings, crossfadeSec,
                order = restore.order, preserveOccurrences = true, keepOrder = true, checkActive = job::ensureActive,
            )
            val exact = timed?.result ?: SetSlots.rank(next.inputs(), restore.order)
            check(exact.rows.map { it.slot } == restore.order)
            next.copy(timed = timed) to exact
        }
        check(live())
        val entry = withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()
            archive.save(draft) {
                job.ensureActive()
                val unchanged = (replacement == null || local.recover(snapshot, replacement) != null) &&
                    (restore?.replacement == null || local.recover(snapshot, restore.replacement) != null)
                job.ensureActive()
                unchanged && live()
            }
        }
        if (restored != null) {
            currentCoroutineContext().ensureActive()
            check(live())
            synchronized(lock) {
                check(snapshot === stateFlow.value)
                seq++
                previous = null
                baselines.clear()
                cached = restored
                stateFlow.value = restored.first
            }
        }
        return entry
    }

    private fun resultOf(snapshot: BlendSetState): SetResult? {
        if (snapshot.tracks.isEmpty() || snapshot.analyzing) return null
        if (snapshot.minutes != 0) return snapshot.timed?.result?.takeIf { it.rows.isNotEmpty() }
        cached?.let { (state, result) -> if (state === snapshot) return result }
        val input = snapshot.inputs()
        val targets = snapshot.energy?.targets(input, input.size)
        val slots = when {
            targets != null -> SetSlots.order(input, snapshot.order ?: input.indices.toList(), snapshot.pins, snapshot.curve, false, targets)
            snapshot.order != null -> snapshot.order
            else -> SetSlots.order(input, input.indices.toList(), emptySet(), snapshot.curve, false)
        }
        return SetSlots.rank(input, slots).also { cached = snapshot to it }
    }

    /** Строки сета с треками, в порядке сета. */
    fun rows(result: SetResult): List<BlendSetItem> {
        val tracks = stateFlow.value.tracks
        return result.rows.mapNotNull { row ->
            val track = tracks.getOrNull(row.slot ?: return@mapNotNull null)
            track?.takeIf { it.ref == row.ref }?.let { BlendSetItem(it, row) }
        }
    }

    fun start(list: List<Track>, name: String, ownerGeneration: Long = 0, sourceList: SetList? = null) {
        if (list.isEmpty()) return
        close()
        // анализ качает каждый трек — сет не больше `MAX_TRACKS` (Любимые на 2000 — часы трафика)
        val selected = list.take(SetBuilder.MAX_TRACKS)
        val mine = synchronized(lock) {
            seq += 1
            stateFlow.value = BlendSetState(
                name = name, tracks = selected, curve = stateFlow.value.curve, cut = list.size - selected.size,
                session = UUID.randomUUID().toString(), ownerGeneration = ownerGeneration,
                sourceRefs = list.mapTo(hashSetOf()) { it.ref },
                sourceList = sourceList, sourceCards = sourceList?.cards(list).orEmpty(),
            )
            cached = null
            seq
        }
        for (track in selected.distinctBy { it.ref }) {
            val ref = track.ref
            hub.requestLow(ref) { analysis -> answered(mine, ref, analysis) }
        }
    }

    private fun answered(mine: Int, ref: String, analysis: BlendAnalysis?) {
        synchronized(lock) {
            if (mine != seq) return
            val now = stateFlow.value
            if (ref in now.found) return
            stateFlow.value = now.copy(found = now.found + (ref to analysis), done = now.done + 1)
        }
    }

    /** При смене сессии аккаунта старый лист не может подтвердить даже такой же набор треков. */
    internal fun ownerChanged(session: String, ownerGeneration: Long) {
        val state = stateFlow.value
        if (session == state.session && ownerGeneration != state.ownerGeneration) close(session)
    }

    fun close(session: String? = null) {
        val refs = synchronized(lock) {
            if (session != null && session != stateFlow.value.session) return
            seq += 1
            val old = stateFlow.value.tracks.map { it.ref }.distinct()
            previous = null
            baselines.clear()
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
        val state = stateFlow.value
        val rows = rows(result)
        val list = rows.map { it.track }
        if (list.isEmpty() || rows.size != result.rows.size) return
        val slots = rows.map { it.row.slot ?: return }
        val context = title
        enableBlend()
        close()
        player.playSet(list, context, state.sourceList, slots, state.replacedSlot)
    }

    /** При отказе хранилища оставляем предпросмотр и закрепления на месте. */
    internal fun save(create: (BlendSetTake) -> Boolean): Boolean {
        val snapshot = stateFlow.value
        val result = result() ?: return false
        val list = rows(result).map { it.track }
        if (list.size != result.rows.size || snapshot !== stateFlow.value) return false
        if (!create(BlendSetTake(title, list))) return false
        close(snapshot.session)
        return true
    }

    /** Готовый сет для ⊕ «В мои плейлисты» (COMMUNITY Э10): название и треки по порядку; сборщик закрывается. */
    fun take(): BlendSetTake? {
        var taken: BlendSetTake? = null
        save { taken = it; true }
        return taken
    }
}

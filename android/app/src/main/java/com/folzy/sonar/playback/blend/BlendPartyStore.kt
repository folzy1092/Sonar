package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendAnalysisState
import com.folzy.sonar.core.blend.BlendParty
import com.folzy.sonar.core.blend.BlendPlanner
import com.folzy.sonar.core.blend.BlendSettings
import com.folzy.sonar.core.blend.PartyLook
import com.folzy.sonar.core.blend.PartyOrder
import com.folzy.sonar.core.blend.PlanOpts
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.rooms.RoomContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// «Свести в сет» (docs/BLEND.md §9): из очереди — по одному треку вперёд, следующий выбирается по плану перехода и
// дуге энергии (`PartyOrder`). Порт `ios/Sonar/Playback/BlendPartyStore.swift` ↔ `windows/src/player/blend/party.svelte.ts`;
// менять во всех местах. В очереди плеера — только играющий и следующий, остальное ждёт в пуле. Сет идёт, пока контекст
// плеера и поколение личной очереди прежние. Комната временно приостанавливает подбор. Ничего не пишет на диск (как на iPhone).
// Изоляция: всё зовётся с главного потока (тик плеера, кнопка) — как `@MainActor` на iPhone; наружу — только [title]
// как `StateFlow`. Плеер подключается через [BlendPartyEngine], сам плеер в этом шаге не трогается.

/** Плеер глазами сета: что играет, что следом, чем ставить очередь. */
interface BlendPartyEngine : BlendSetPlayer {
    /** Название очереди (контекст) — у сета это его `title`. */
    val contextTitle: String?
    val current: Track?

    /** Ближайший в очереди «Далее» (ref) или null. */
    val nextRef: String?
    val ownerGeneration: Long
    val personalGeneration: Long
    /** Первый трек запускается в той же операции, в которой подтвердили снимок очереди. */
    fun startFirst(track: Track, title: String): Boolean
    val manualAhead: Boolean
    val positionSec: Double
    val durationSec: Double

    /** Сведение сейчас не идёт (фаза `idle`). */
    val blendIdle: Boolean

    /** Своя скорость играющего и связана ли с ней высота тона. */
    val rate: Double
    val pitchLinked: Boolean

    fun settings(): BlendSettings

    /** Добавить или заменить автоматическое место без промежуточного пустого состояния. */
    fun partyNext(track: Track, replacing: String?): Boolean
}

class BlendPartyStore(
    private val engine: BlendPartyEngine,
    private val hub: BlendAnalysisAccess,
    /** Офлайн-режим включён. */
    private val isOffline: () -> Boolean,
    /** Трек играет без сети (скачан или в кэше волны). */
    private val availableOffline: (String) -> Boolean,
    private val random: () -> Double = { Math.random() },
) {
    private val titleFlow = MutableStateFlow<String?>(null)
    private var order: PartyOrder? = null
    @Volatile
    private var tracks: Map<String, Track> = emptyMap()
    private var played: Set<String> = emptySet()

    /** Следующий, которого поставил сам сет (чужой — пользователь выбрал сам, не трогаем). */
    internal var queued: String? = null
        private set
    private var owner: Long = 0
    private var personal: Long = 0
    private var elapsedMs = 0.0
    private var last: Pair<String, Double>? = null
    private val scores = HashMap<String, Double>()
    private var scoresFor: PlanOpts? = null

    /** Название сета — контекст плеера, пока он идёт. */
    val title: StateFlow<String?> = titleFlow.asStateFlow()

    val isActive: Boolean get() = titleFlow.value != null && engine.contextTitle == titleFlow.value &&
        owner == engine.ownerGeneration && personal == engine.personalGeneration

    internal fun allowed(track: Track): Boolean = track.available && (!isOffline() || availableOffline(track.ref))

    /** Трек пула — для анализа (его нет в очереди плеера). */
    fun track(ref: String): Track? = tracks[ref]

    /** [list] — текущая очередь, [name] — её название. */
    fun start(list: List<Track>, name: String) {
        if (RoomContext.isRoom(engine.contextTitle)) return
        val usable = list.filter(::allowed)
        if (usable.isEmpty()) return
        val order = PartyOrder(usable.map { it.ref }, random)
        val first = usable.firstOrNull { it.ref == order.first } ?: return
        val title = t("Сет: {name}", mapOf("name" to name))
        if (!engine.startFirst(first, title)) return
        end()
        this.order = order
        owner = engine.ownerGeneration
        personal = engine.personalGeneration
        titleFlow.value = title
        tracks = usable.associateBy { it.ref }
        hub.party(order.pool)
    }

    /** Ручной выбор того же трека передаёт место пользователю, не запрещая само воспроизведение. */
    internal fun picked(ref: String) {
        if (isActive && queued == ref) queued = null
    }

    /** Только после успешного удаления строки человеком. Отменённый свайп и внутренняя замена сюда не попадают. */
    internal fun removed(ref: String) {
        if (!isActive || ref !in tracks) return
        val order = this.order ?: return
        picked(ref)
        order.exclude(ref)
        hub.endParty(setOf(ref))
        val added = order.refill { hub.state(it) == BlendAnalysisState.FAILED }
        if (added.isNotEmpty()) hub.party(added)
    }

    fun end() {
        if (tracks.isNotEmpty()) hub.endParty(tracks.keys)
        titleFlow.value = null
        order = null
        tracks = emptyMap()
        played = emptySet()
        queued = null
        elapsedMs = 0.0
        last = null
        scores.clear()
        scoresFor = null
    }

    /** Тик плеера: отметить играющий и, если надо, поставить следующим лучший из пула. */
    fun step() {
        if (titleFlow.value == null) return
        if (owner != engine.ownerGeneration || personal != engine.personalGeneration) return end()
        // ServiceRoom восстановит личную очередь и её источники только тому же владельцу.
        if (RoomContext.isRoom(engine.contextTitle)) return
        val order = this.order
        if (!isActive || order == null) return end()
        val current = engine.current ?: return
        commit(current.ref, engine.positionSec * MS_PER_SEC)
        val head = engine.nextRef
        if (engine.manualAhead || head != null && head != queued) return
        if (isOffline() && order.pool.any { !availableOffline(it) }) {
            order.retain(availableOffline)
            val added = order.refill { hub.state(it) == BlendAnalysisState.FAILED }
            if (added.isNotEmpty()) hub.party(added)
        }
        val best = order.suggest(
            elapsedMs = elapsedMs + engine.durationSec * MS_PER_SEC,
            look = ::look,
            planScore = { score(current.ref, it) },
        )
        if (best == null || best == head) return
        val track = tracks[best] ?: return
        if (head == null) return enqueue(track, null)
        // сменить уже поставленный — только если у него нет анализа, а у лучшего есть, и переход ещё не начат
        val remainingMs = (engine.durationSec - engine.positionSec) * MS_PER_SEC
        if (hub.peek(head) != null || hub.peek(best) == null || !engine.blendIdle || remainingMs <= SWAP_GUARD_MS) return
        enqueue(track, head)
    }

    private fun enqueue(track: Track, replacing: String?) {
        if (engine.partyNext(track, replacing)) queued = track.ref
    }

    private fun commit(ref: String, posMs: Double) {
        val previous = last
        if (previous != null && previous.first != ref) elapsedMs += previous.second
        last = ref to posMs
        val order = this.order ?: return
        if (ref in played || tracks[ref] == null) return
        played = played + ref
        if (queued == ref) queued = null
        order.commit(ref, hub.peek(ref)?.let { BlendParty.trackEnergy(it) }, elapsedMs)
        hub.party(order.refill { hub.state(it) == BlendAnalysisState.FAILED })
    }

    private fun look(ref: String): PartyLook {
        val analysis = hub.peek(ref)
        return PartyLook(analysis, failed = analysis == null && hub.state(ref) == BlendAnalysisState.FAILED)
    }

    private fun score(current: String, next: BlendAnalysis): Double {
        val a = hub.peek(current) ?: return UNKNOWN_SCORE
        val s = engine.settings()
        val opts = PlanOpts(
            type = s.type, lengthSec = s.lengthSec, cutSec = s.cutSec, tempoTolPct = s.tempoTolPct, keyShift = s.keyShift,
            rateA = engine.rate, rateB = 1.0, linkedA = engine.pitchLinked, linkedB = engine.pitchLinked,
            ratings = s.ratings,
        )
        if (opts != scoresFor) {
            scores.clear()
            scoresFor = opts
        }
        val key = "$current>${next.ref}"
        scores[key]?.let { return it }
        val value = BlendPlanner.plan(a, next, opts).firstOrNull()?.score ?: 0.0
        scores[key] = value
        return value
    }

    private companion object {
        const val MS_PER_SEC = 1000.0

        /** Не менять следующий, если до конца текущего меньше: он уже грузится на второй дек. */
        const val SWAP_GUARD_MS = 40_000.0

        /** Оценка перехода, когда у играющего ещё нет анализа. */
        const val UNKNOWN_SCORE = 0.5
    }
}

import Foundation
import Observation

// «Свести в сет» (docs/BLEND.md §9): из очереди — по одному треку вперёд, следующий выбирается по плану
// перехода и дуге энергии (`PartyOrder`). Порт `party.svelte.ts`. В очереди движка — только играющий и следующий,
// остальное ждёт в пуле. Очереди с одинаковым названием различаются по поколению движка.

@MainActor
@Observable
final class BlendPartyStore {
    static let shared = BlendPartyStore()

    /// Не менять следующий, если до конца текущего меньше: он уже грузится на второй дек.
    private static let swapGuardMs = 40_000.0
    /// Оценка перехода, когда у играющего ещё нет анализа.
    private static let unknownScore = 0.5

    /// Название сета — контекст движка, пока он идёт.
    private(set) var title: String?
    @ObservationIgnored private var order: PartyOrder?
    @ObservationIgnored private var tracks: [String: Track] = [:]
    @ObservationIgnored private var played: Set<String> = []
    /// Владение автоматическим местом определяется индексом в tracks, а не самим ref.
    private var queue: Int?
    private var owner: ListeningSession?
    @ObservationIgnored private var queued: (index: Int, ref: String)?
    @ObservationIgnored private var pausedForRoom = false
    @ObservationIgnored private var roomReservation: PartyReservation?
    @ObservationIgnored private var elapsedMs = 0.0
    @ObservationIgnored private var last: (ref: String, posMs: Double)?
    private struct Score {
        let options: PlanOpts
        let version: Int
        let value: Double
    }
    @ObservationIgnored private var scores: [String: Score] = [:]
    @ObservationIgnored private var scoresFor: String?

    private var engine: PlaybackEngine { .shared }
    private var hub: BlendAnalysisHub { .shared }

    var isActive: Bool {
        title != nil && !engine.inRoom && owner == .current && engine.contextTitle == title &&
            engine.roomQueueGeneration == queue
    }

    /// Трек пула — для анализа (его нет в очереди движка).
    func track(_ ref: String) -> Track? { isActive ? tracks[ref] : nil }

    /// list — текущая очередь, name — её название.
    func start(_ list: [Track], name: String) {
        guard !engine.inRoom, !engine.playbackBlocked, !RemoteControl.shared.isActive else { return }
        let offline = OfflineMode.shared
        let usable = list.filter { $0.available && (!offline.isOn || offline.isAvailable($0.ref)) }
        guard !usable.isEmpty else { return }
        let order = PartyOrder(refs: usable.map(\.ref))
        guard let first = usable.first(where: { $0.ref == order.first }) else { return }
        end()
        let title = t("Сет: {name}", ["name": name])
        self.order = order
        owner = .current
        queue = engine.roomQueueGeneration + 1
        self.title = title
        tracks = Dictionary(usable.map { ($0.ref, $0) }, uniquingKeysWith: { a, _ in a })
        engine.play([first], at: 0, context: title)
        guard isActive else { return end() }
        hub.party(order.pool)
    }

    func end() {
        if !tracks.isEmpty { hub.endParty(Set(tracks.keys)) }
        title = nil
        queue = nil
        owner = nil
        pausedForRoom = false
        roomReservation = nil
        order = nil
        tracks = [:]
        played = []
        queued = nil
        elapsedMs = 0
        last = nil
        scores = [:]
        scoresFor = nil
    }

    func enteringRoom() {
        pausedForRoom = isActive
        roomReservation = pausedForRoom ? queued.flatMap {
            PartyReservation(refs: engine.tracks.map(\.ref), index: $0.index, ref: $0.ref)
        } : nil
    }

    func returnedFromRoom() {
        guard pausedForRoom else { return }
        pausedForRoom = false
        guard owner == .current, engine.contextTitle == title, engine.current != nil else { return end() }
        queue = engine.roomQueueGeneration
        if let ref = queued?.ref {
            let upcoming = engine.order.dropFirst(engine.pos + 1)
            let index = roomReservation?.restored(refs: engine.tracks.map(\.ref), upcoming: upcoming)
            queued = index.map { ($0, ref) }
        }
        roomReservation = nil
    }

    /// Ручной выбор B передаёт пользователю только наше место. Все уже ручные повторы остаются.
    func automaticOffset(for ref: String) -> Int? {
        guard isActive, let queued, queued.ref == ref, engine.order.indices.contains(engine.pos),
              let at = engine.order[(engine.pos + 1)...].firstIndex(of: queued.index),
              engine.tracks[queued.index].ref == ref else { return nil }
        return at - engine.pos - 1
    }

    func picked(_ index: Int) {
        guard isActive, queued?.index == index else { return }
        queued = nil
    }

    func removed(_ index: Int) {
        guard isActive, engine.tracks.indices.contains(index), let order else { return }
        picked(index)
        let ref = engine.tracks[index].ref
        guard tracks[ref] != nil else { return }
        order.exclude(ref)
        hub.endParty([ref])
        hub.party(order.refill { self.hub.state($0) == .failed })
    }

    /// Тик плеера: отметить играющий и, если надо, поставить следующим лучший из пула.
    func step() {
        guard title != nil else { return }
        guard owner == .current else { return end() }
        guard !engine.inRoom else { return }
        guard isActive, let order else { return end() }
        guard !RemoteControl.shared.isActive, let current = engine.current else { return }
        picked(engine.order[engine.pos])
        commit(current.ref, posMs: engine.position * 1000)
        let head = engine.order.dropFirst(engine.pos + 1).first
        if let head {
            guard head == queued?.index, engine.tracks[head].ref == queued?.ref,
                  hub.peek(engine.tracks[head].ref) == nil, engine.blend.phase == .idle,
                  (engine.duration - engine.position) * 1000 > Self.swapGuardMs,
                  order.pool.contains(where: { hub.peek($0) != nil }) else { return }
        }
        let reserved = Set(engine.order.dropFirst(engine.pos + 2).lazy.map { self.engine.tracks[$0].ref })
        // Отсутствующий офлайн-файл не должен задержать подбор. За один тик ищем
        // не больше одной восьмёрки, проверяем на диске только реальных претендентов.
        for _ in 0..<BlendParty.pool {
            guard let best = order.suggest(elapsedMs: elapsedMs + engine.duration * 1000, reserved: reserved, look: look,
                                           planScore: { self.score(current.ref, $0) }),
                  let track = tracks[best] else { return }
            if head != nil, best == queued?.ref || hub.peek(best) == nil { return }
            if OfflineMode.shared.isOn, !OfflineMode.shared.isAvailable(best) {
                order.exclude(best)
                hub.endParty([best])
                hub.party(order.refill { self.hub.state($0) == .failed })
                continue
            }
            if let index = engine.setPartyNext(track, replacing: head) { queued = (index, best) }
            return
        }
    }

    private func commit(_ ref: String, posMs: Double) {
        if let last, last.ref != ref { elapsedMs += last.posMs }
        last = (ref, posMs)
        guard !played.contains(ref), tracks[ref] != nil, let order else { return }
        played.insert(ref)
        order.commit(ref, energy: hub.peek(ref).map(BlendParty.trackEnergy), elapsedMs: elapsedMs)
        hub.party(order.refill { self.hub.state($0) == .failed })
    }

    private func look(_ ref: String) -> PartyLook {
        let analysis = hub.peek(ref)
        return PartyLook(analysis: analysis, failed: analysis == nil && hub.state(ref) == .failed)
    }

    private func score(_ current: String, _ next: BlendAnalysis) -> Double {
        guard let a = hub.peek(current) else { return Self.unknownScore }
        let s = engine.settings()
        let incoming = engine.sound(next.ref)
        let vocalsA = s.timing == .cutLimit ? nil : engine.vocals(current, durationMs: a.durationMs)?.timing
        let vocalsB = s.timing == .auto ? engine.vocals(next.ref, durationMs: next.durationMs)?.timing : nil
        let opts = PlanOpts(
            type: s.type, lengthSec: s.lengthSec, cutSec: s.cutSec, tempoTolPct: s.tempoTolPct, keyShift: s.keyShift,
            rateA: Double(engine.rate), rateB: incoming.rate, linkedA: engine.pitchLinked, linkedB: incoming.linked,
            ratings: s.ratings, timing: s.timing, vocalsA: vocalsA, vocalsB: vocalsB, heldTempo: true
        )
        // На каждом кандидате свой звук B и снимок вокала. Один общий ключ
        // сбрасывал бы весь кэш при каждом чередовании двух таких записей.
        let origin = "\(current)#\(a.version)"
        if origin != scoresFor {
            scores = [:]
            scoresFor = origin
        }
        if let cached = scores[next.ref], cached.options == opts, cached.version == next.version { return cached.value }
        let value = BlendPlanner.plan(a, next, opts: opts).first?.score ?? 0
        scores[next.ref] = Score(options: opts, version: next.version, value: value)
        return value
    }
}

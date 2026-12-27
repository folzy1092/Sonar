import Foundation

/// Предпросмотр относится к конкретному набору вхождений. Запись на диск и источник общие для всех повторов.
struct LibraryBatch {
    enum Action: Equatable {
        case tag(String, add: Bool), source(ServiceID?), repair, save, drop
    }

    enum State: Equatable {
        case pending, ready, done, queued, same, missing, changed, failed
        var retryable: Bool { self == .failed || self == .changed || self == .missing }
    }

    enum Value: Equatable {
        case moods([String]), pin(ServiceID?), downloaded(Bool)
    }

    struct Facts: Equatable {
        var moods: [String] = []
        var pinned: ServiceID?
        var downloaded = false
        var stamp: AudioFileStamp?
        var queued = false
        var online = true
    }

    struct Row: Identifiable, Equatable {
        let track: Track
        var count = 1
        var state = State.pending
        var before: Value?
        var after: Value?
        var stamp: AudioFileStamp?
        var id: String { track.ref }

        func preview(_ action: Action, facts: Facts, services: [ServiceID]) -> Row {
            var next = Row(track: track, count: count)
            if case let .tag(key, add) = action {
                guard TrackMoods.isKey(key), facts.moods.allSatisfy(TrackMoods.isKey) else {
                    next.state = .changed
                    return next
                }
                let old = TrackMoods.normalize(facts.moods)
                next.before = .moods(old)
                next.after = .moods(old.contains(key) == add ? old : TrackMoods.toggle(old, key))
            } else {
                guard let own = ServiceRegistry.service(of: id), own != .local else {
                    next.state = .missing
                    return next
                }
                if action == .repair {
                    guard let target = services.first(where: { id in
                        let info = ServiceRegistry.info(id)
                        return id != own && id != facts.pinned && info.implemented && info.caps.search && info.caps.stream
                    }) else {
                        next.state = facts.online ? .missing : .failed
                        return next
                    }
                    next.before = .pin(facts.pinned)
                    next.after = .pin(target)
                } else if case let .source(target) = action {
                    if let target, target != facts.pinned, (target == .local || !services.contains(target)) {
                        next.state = facts.online ? .missing : .failed
                        return next
                    }
                    next.before = .pin(facts.pinned)
                    next.after = .pin(target)
                } else {
                    if action == .save && !track.available {
                        next.state = .missing
                        return next
                    }
                    if action == .save && !facts.downloaded {
                        if facts.queued { next.state = .queued; return next }
                        if !facts.online { next.state = .failed; return next }
                    }
                    next.stamp = facts.stamp
                    next.before = .downloaded(facts.downloaded)
                    next.after = .downloaded(action == .save)
                }
            }
            next.state = next.before == next.after ? .same : .ready
            return next
        }
    }

    var rows: [Row]

    init(_ tracks: [Track]) {
        rows = []
        var seen = [String:Int]()
        for track in tracks {
            if let index = seen[track.ref] { rows[index].count += 1 }
            else {
                seen[track.ref] = rows.count
                rows.append(Row(track: track))
            }
        }
    }

    /// После каждого обращения к сервису заново проверяем сессию и список.
    /// Финальное чтение и запись выполняются за один проход без ожиданий.
    @MainActor
    func checked(_ action: Action, applying: Bool, retry: Bool,
                 current: () -> Bool, facts: (Track) -> Facts,
                 lookup: (Track) async -> [ServiceID], progress: (Int) -> Void) async -> Self? {
        var choices = [String:[ServiceID]]()
        let indices = rows.indices.filter { applying ? rows[$0].state == .ready : (!retry || rows[$0].state.retryable) }
        guard !Task.isCancelled, current() else { return nil }
        let target: ServiceID?
        if case let .source(service) = action { target = service } else { target = nil }
        if target != nil || action == .repair {
            for (n, index) in indices.enumerated() {
                let row = rows[index]
                let now = facts(row.track)
                if now.online, action == .repair || now.pinned != target, let own = ServiceRegistry.service(of: row.id), own != .local {
                    choices[row.id] = own == target ? [own] : await lookup(row.track)
                    guard !Task.isCancelled, current() else { return nil }
                }
                progress(n + 1)
            }
        }
        guard !Task.isCancelled, current() else { return nil }
        var checked = self
        for index in indices {
            let row = rows[index]
            var next = row.preview(action, facts: facts(row.track), services: choices[row.id] ?? [])
            if applying && next != row {
                next.state = next.state == .failed ? .failed : .changed
            }
            checked.rows[index] = next
        }
        return checked
    }

    @MainActor
    mutating func commit(current: () -> Bool, preferences: ([Row]) -> Bool, downloads: (Row, Bool) -> State) {
        guard !Task.isCancelled, current() else { return }
        let prefs = rows.filter { row in
            guard row.state == .ready else { return false }
            if case .downloaded = row.after { return false }
            return true
        }
        let saved = prefs.isEmpty || preferences(prefs)
        for index in rows.indices where rows[index].state == .ready {
            if case let .downloaded(save) = rows[index].after {
                rows[index].state = downloads(rows[index], save)
            } else {
                rows[index].state = saved ? .done : .failed
            }
        }
    }

    mutating func refreshQueued(_ value: (String) -> State) {
        for index in rows.indices where rows[index].state == .queued {
            rows[index].state = value(rows[index].id)
        }
    }
}

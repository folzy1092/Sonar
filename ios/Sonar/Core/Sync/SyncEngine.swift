import Foundation

/// Хранилище телефона глазами синка: снимок своих строк и применение пришедших.
@MainActor
protocol SyncAdapter: AnyObject {
    /// Типы операций (`like`, `setting`…), за которые отвечает адаптер.
    var types: Set<String> { get }
    /// Текущее состояние: (тип, ключ) → значение в формате API.md §6. `journal` — прошлые значения
    /// (например, `added_at` лайка, которого хранилище не помнит).
    func snapshot(journal: SyncJournal) -> [SyncKey: JSONValue]
    /// Применить пришедшее (`.null` — удалить). false — телефон такое хранить не умеет (строка останется
    /// в журнале «чужой»). `journal` уже содержит это изменение.
    func apply(_ change: SyncChange, journal: SyncJournal) -> Bool
    /// Пачка `pull` разобрана: отложенное применить разом и вернуть строки, которые хранилище теперь держит
    /// (они перестают быть «чужими»). Так делают плейлисты: элементы приходят раньше самого плейлиста, а 400
    /// треков пишутся в файл один раз. Остальным адаптерам не нужно.
    func finishApply(journal: SyncJournal) -> Set<SyncKey>
    /// Строку больше не держим ни у себя, ни в журнале и не шлём на её месте удаление: у журнала волны — старше
    /// срока хранения. Остальным адаптерам не нужно.
    func isExpired(_ key: SyncKey, value: JSONValue) -> Bool
    /// false — хранилище сейчас не знает своего состояния (медиатека без базы, `LibraryStore.degraded`): снимок не
    /// снимаем, иначе пустое хранилище разослало бы удаление всего. Пришедшее применяется как обычно.
    var canScan: Bool { get }
}

extension SyncAdapter {
    func finishApply(journal: SyncJournal) -> Set<SyncKey> { [] }
    func isExpired(_ key: SyncKey, value: JSONValue) -> Bool { false }
    var canScan: Bool { true }
}

/// Куда отправлять: сервер по HTTP (`HTTPSyncTransport`) или в памяти (`MemorySyncServer`, тесты).
protocol SyncTransport: Sendable {
    func push(_ ops: [SyncOp]) async throws -> SyncPushReply
    func pull(since: Int) async throws -> SyncPullReply
    func plays(_ plays: [PlayUpload]) async throws -> Int
    /// Шлёт ли эта сторона прослушивания. ПК по Wi‑Fi — нет: их телефон отдаёт серверу сам (`LANSyncTransport`).
    var sendsPlays: Bool { get }
    /// Всё живое на стороне разом (`GET /sync/snapshot`) — для «Отправить / Получить». Умеет только сервер.
    func snapshot() async throws -> SyncPullReply
}

extension SyncTransport {
    var sendsPlays: Bool { true }
    func snapshot() async throws -> SyncPullReply { throw SyncError.snapshotUnsupported }
}

/// Обмен с сервером — порт `sync_once` (Windows `sync.rs`): отправить своё пачками, отправить
/// прослушивания, забрать чужое. Журнал пишется в файл после каждого шага.
@MainActor
final class SyncEngine {
    static let pushBatch = 500
    static let playsBatch = 500

    let deviceId: String
    private(set) var journal: SyncJournal
    /// Идёт применение пришедшего — уведомления хранилищ в это время не свои изменения.
    private(set) var isApplying = false
    private let adapters: [SyncAdapter]
    private let file: URL?
    private let now: () -> Int64
    /// Прослушивания после метки (мс), по возрастанию `played_at`.
    private let playsSource: ((Int64) -> [PlayUpload])?

    init(deviceId: String, adapters: [SyncAdapter], file: URL? = nil, plays: ((Int64) -> [PlayUpload])? = nil,
         now: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }) {
        self.deviceId = deviceId
        self.adapters = adapters
        self.file = file
        self.now = now
        playsSource = plays
        if let file, let data = try? Data(contentsOf: file), let saved = try? JSONDecoder().decode(SyncJournal.self, from: data) {
            journal = saved
        } else {
            journal = SyncJournal()
        }
    }

    /// Сверить хранилища с журналом (своё изменение → новый rev). Вернёт, сколько строк изменилось.
    @discardableResult
    func scan() -> Int {
        var changed = 0
        for adapter in adapters where adapter.canScan {
            changed += journal.drop(types: adapter.types) { adapter.isExpired($0, value: $1) }
            changed += journal.record(adapter.snapshot(journal: journal), types: adapter.types, now: now())
        }
        if changed > 0 { save() }
        return changed
    }

    /// «Отправить на сервер» (SPEC §3.10): правда — телефон. Всё своё уходит заново со свежим `client_ts` (настройки
    /// побеждают), а что телефон у себя удалил (в журнале `null`), удаляется и на сервере, даже если там его вернули.
    /// Строки, которых журнал не знает (пришли после последнего `pull`), и строки, которых телефон хранить не умеет
    /// (настройки-объекты ПК, альбомы в лайках, старый журнал волны), не трогаются: телефон их просто не видел — поэтому не
    /// `POST /sync/replace`: тот стёр бы всё чужое и берёт до 500 строк одним телом. Дальше — обычный обмен пачками.
    func sendAll(_ transport: SyncTransport) async throws -> SyncReport {
        scan()
        let remote = try await transport.snapshot()
        var gone: [SyncKey] = []
        for change in remote.changes where !change.value.isNull {
            let key = SyncKey(change.type, change.key)
            guard let adapter = adapters.first(where: { $0.types.contains(change.type) }),
                  !adapter.isExpired(key, value: change.value),
                  journal.value(key)?.isNull == true else { continue }
            gone.append(key)
        }
        journal.republish(types: Set(adapters.flatMap(\.types)), deleting: gone, now: now())
        save()
        return try await syncOnce(transport)
    }

    /// «Получить с сервера» (SPEC §3.10): правда — сервер. Своё неотправленное отбрасывается, всё живое с сервера
    /// ложится поверх, а чего на сервере нет — удаляется и у телефона. Вернёт, сколько строк применено.
    @discardableResult
    func takeAll(_ transport: SyncTransport) async throws -> Int {
        let remote = try await transport.snapshot()
        scan()
        journal.markPushed(journal.rev) // своё неотправленное — забыто
        let present = Set(remote.changes.map { SyncKey($0.type, $0.key) })
        let missing = journal.rows
            .filter { !present.contains($0.key) && !$0.value.value.isNull }
            .map { SyncChange(type: $0.key.type, key: $0.key.key, value: .null, rev: 0) }
        let applied = apply(missing.sorted { SyncKey($0.type, $0.key) < SyncKey($1.type, $1.key) } + remote.changes)
        journal.pulledRev = max(journal.pulledRev, remote.rev)
        save()
        return applied
    }

    func pendingOps(limit: Int = SyncEngine.pushBatch) -> PushPlan {
        journal.pendingOps(deviceId: deviceId, limit: limit)
    }

    func markPushed(_ upto: Int) {
        journal.markPushed(upto)
        save()
    }

    /// Применить пришедшее; вернёт, сколько применено. Своё неотправленное важнее — пришедшее
    /// пропускается, своё уйдёт следующей отправкой, и сервер решит, кто позже.
    @discardableResult
    func apply(_ changes: [SyncChange]) -> Int {
        scan() // свежие свои правки — сначала в журнал, чтобы их не затёрло
        isApplying = true
        defer { isApplying = false }
        var applied = 0
        var touched: [SyncKey: SyncAdapter] = [:]
        for change in changes.sorted(by: { $0.rev < $1.rev }) {
            let key = SyncKey(change.type, change.key)
            if journal.isPending(key) { continue }
            let adapter = adapters.first { $0.types.contains(change.type) }
            journal.store(key, value: change.value, foreign: true, now: now())
            guard let adapter, adapter.apply(change, journal: journal) else { continue }
            journal.store(key, value: change.value, foreign: false, now: now())
            touched[key] = adapter
            applied += 1
        }
        for adapter in adapters {
            for key in adapter.finishApply(journal: journal).sorted() where !journal.isPending(key) {
                journal.adopt(key)
                if touched[key] == nil { applied += 1 }
                touched[key] = adapter
            }
        }
        // как теперь видит хранилище — чтобы следующий scan не принял пришедшее за своё
        var snapshots: [ObjectIdentifier: [SyncKey: JSONValue]] = [:]
        for (key, adapter) in touched {
            let id = ObjectIdentifier(adapter)
            if snapshots[id] == nil { snapshots[id] = adapter.snapshot(journal: journal) }
            journal.settle(key, value: snapshots[id]?[key])
        }
        if let max = changes.map(\.rev).max(), max > journal.pulledRev { journal.pulledRev = max }
        save()
        return applied
    }

    /// Пришедшее раньше, чем телефон научился это хранить (лежит в журнале «чужим», например плейлисты ПК до
    /// `PlaylistSyncAdapter`), — применить сейчас: заново с ПК оно не придёт, курсор `pull` уже ушёл дальше.
    @discardableResult
    func replayForeign() -> Int {
        let changes = journal.rows.filter { $0.value.foreign && !$0.value.value.isNull }
            .sorted { $0.key < $1.key }
            .map { SyncChange(type: $0.key.type, key: $0.key.key, value: $0.value.value, rev: 0) }
        guard !changes.isEmpty else { return 0 }
        return apply(changes)
    }

    /// Один полный обмен.
    func syncOnce(_ transport: SyncTransport) async throws -> SyncReport {
        var report = SyncReport()
        scan()
        while true {
            let plan = pendingOps()
            if plan.ops.isEmpty {
                markPushed(plan.upto)
                break
            }
            let reply = try await transport.push(plan.ops)
            let applied = Set(reply.applied)
            // сервер подтверждает каждую операцию; не все — курсор не сдвигаем, повторим позже
            if plan.ops.contains(where: { !applied.contains($0.opId) }) {
                throw SyncError.partial(applied: reply.applied.count, sent: plan.ops.count)
            }
            report.pushed += plan.ops.count
            markPushed(plan.upto)
            if plan.ops.count < Self.pushBatch { break }
        }
        if let playsSource, transport.sendsPlays {
            while true {
                let batch = Array(playsSource(journal.playsUploadedAt).prefix(Self.playsBatch))
                guard let last = batch.last?.playedAt else { break }
                _ = try await transport.plays(batch)
                report.plays += batch.count
                journal.playsUploadedAt = max(journal.playsUploadedAt, last)
                save()
                if batch.count < Self.playsBatch { break }
            }
        }
        let reply = try await transport.pull(since: journal.pulledRev)
        report.pulled = apply(reply.changes)
        if reply.rev > journal.pulledRev {
            journal.pulledRev = reply.rev
            save()
        }
        return report
    }

    /// С кем обмен (`SyncTarget.tag`): сменилась сторона — курсоры с нуля.
    func use(target tag: String) {
        if journal.use(target: tag) { save() }
    }

    /// Выход из аккаунта.
    func reset() {
        journal.reset()
        save()
    }

    private func save() {
        guard let file, let data = try? JSONEncoder().encode(journal) else { return }
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: file, options: .atomic)
    }
}

/// Сервер Sonar по HTTP (API.md §6).
struct HTTPSyncTransport: SyncTransport {
    let client: APIClient

    private struct PushBody: Encodable { var ops: [SyncOp] }
    private struct PlaysBody: Encodable { var plays: [PlayUpload] }
    private struct Accepted: Decodable { var accepted: Int }

    func push(_ ops: [SyncOp]) async throws -> SyncPushReply {
        try await client.send("POST", "sync/push", body: PushBody(ops: ops))
    }

    /// Страница `GET /sync/pull`: сервер отдаёт до `pullBytes` (старый — до ~1 МБ), `more` — просить ещё с `rev`.
    private struct Page: Decodable {
        var rev: Int
        var changes: [SyncChange]
        var more: Bool?
    }

    /// Сколько страниц забрать за один обмен; остальное — в следующий (курсор уже сдвинут).
    static let maxPages = 200
    /// Порция pull — как у ПК (`sync.rs` `PULL_BYTES`): после gzip сервера влезает в ~16 КБ, после которых российские сети
    /// рвут соединение с зарубежным хостингом (2026-12). Старый сервер параметр не знает и отдаёт до 1 МБ.
    static let pullBytes = 32 * 1024

    func pull(since: Int) async throws -> SyncPullReply {
        var reply = SyncPullReply(rev: since, changes: [])
        for _ in 0 ..< Self.maxPages {
            let page: Page
            do {
                page = try await client.send("GET", "sync/pull", query: [("since", String(reply.rev)), ("max_bytes", String(Self.pullBytes))])
            } catch where !reply.changes.isEmpty {
                // уже полученное не выбрасываем (как ПК `sync.rs`): на плохой сети обмен рвётся посередине — курсор
                // сдвинется на полученное, остальное — в следующий обмен
                return reply
            }
            reply.changes += page.changes
            reply.rev = max(reply.rev, page.rev)
            if page.more != true { break }
        }
        return reply
    }

    func plays(_ plays: [PlayUpload]) async throws -> Int {
        let reply: Accepted = try await client.send("POST", "plays", body: PlaysBody(plays: plays))
        return reply.accepted
    }

    func snapshot() async throws -> SyncPullReply {
        try await client.send("GET", "sync/snapshot")
    }
}

/// Сервер в памяти с той же логикой, что `MemoryServer` в Windows `sync.rs` и API.md §6: глобальный rev,
/// повтор `op_id` не применяется дважды (но подтверждается), настройки — «побеждает позднее» по
/// `client_ts` (проигравшему победитель приходит в следующем pull), остальное — последняя запись. Для тестов и как образец для серверной части.
actor MemorySyncServer: SyncTransport {
    private struct Row {
        var value: JSONValue
        var rev: Int
        var ts: Int64
    }

    private var rev = 0
    private var rows: [SyncKey: Row] = [:]
    private var seen: Set<String> = []
    private(set) var playsCount = 0
    /// Сколько раз звали push (для тестов «повтор»).
    private(set) var pushCalls = 0

    func push(_ ops: [SyncOp]) async throws -> SyncPushReply {
        pushCalls += 1
        var applied: [String] = []
        for op in ops {
            if seen.insert(op.opId).inserted {
                let key = SyncKey(op.type, op.key)
                let older = op.type == "setting" && (rows[key].map { $0.ts > op.clientTs } ?? false)
                rev += 1
                if older {
                    // проигравшее изменение: победитель уходит в pull заново, чтобы отправивший его получил
                    rows[key]?.rev = rev
                } else {
                    rows[key] = Row(value: op.value, rev: rev, ts: op.clientTs)
                }
            }
            applied.append(op.opId)
        }
        return SyncPushReply(applied: applied)
    }

    func pull(since: Int) async throws -> SyncPullReply {
        let changes = rows.filter { $0.value.rev > since }
            .map { SyncChange(type: $0.key.type, key: $0.key.key, value: $0.value.value, rev: $0.value.rev) }
            .sorted { $0.rev < $1.rev }
        return SyncPullReply(rev: rev, changes: changes)
    }

    func plays(_ plays: [PlayUpload]) async throws -> Int {
        playsCount += plays.count
        return plays.count
    }

    func snapshot() async throws -> SyncPullReply {
        let changes = rows.filter { !$0.value.value.isNull }
            .map { SyncChange(type: $0.key.type, key: $0.key.key, value: $0.value.value, rev: $0.value.rev) }
            .sorted { $0.rev < $1.rev }
        return SyncPullReply(rev: rev, changes: changes)
    }

    func value(_ type: String, _ key: String) -> JSONValue? {
        rows[SyncKey(type, key)]?.value
    }
}

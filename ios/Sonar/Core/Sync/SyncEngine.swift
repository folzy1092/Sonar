import CryptoKit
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
    /// Применить несколько живых изменений разом (возврат лайков, которые защита от массового удаления не дала снять):
    /// адаптер, который умеет, пишет хранилище один раз. Вернёт, сколько строк хранилище приняло.
    func applyBatch(_ changes: [SyncChange], journal: SyncJournal) -> Int
    /// Пачка `pull` разобрана: отложенное применить разом и вернуть строки, которые хранилище теперь держит
    /// (они перестают быть «чужими»). Так делают плейлисты: элементы приходят раньше самого плейлиста, а 400
    /// треков пишутся в файл один раз. Остальным адаптерам не нужно.
    func finishApply(journal: SyncJournal) -> Set<SyncKey>
    /// Параллельное изменение ожидающей отправки записи. Серверную
    /// версию можно сохранить для сравнения, не подменяя локальную.
    func conflicting(_ change: SyncChange, journal: SyncJournal)
    var failedApply: Bool { get }
    /// Строку больше не держим ни у себя, ни в журнале и не шлём на её месте удаление: у журнала волны — старше
    /// срока хранения. Остальным адаптерам не нужно.
    func isExpired(_ key: SyncKey, value: JSONValue) -> Bool
    /// false — хранилище сейчас не знает своего состояния (медиатека без базы, `LibraryStore.degraded`): снимок не
    /// снимаем, иначе пустое хранилище разослало бы удаление всего. Пришедшее применяется как обычно.
    var canScan: Bool { get }
}

extension SyncAdapter {
    func applyBatch(_ changes: [SyncChange], journal: SyncJournal) -> Int {
        changes.reduce(0) { $0 + (apply($1, journal: journal) ? 1 : 0) }
    }
    func finishApply(journal: SyncJournal) -> Set<SyncKey> { [] }
    func conflicting(_ change: SyncChange, journal: SyncJournal) {}
    var failedApply: Bool { false }
    func isExpired(_ key: SyncKey, value: JSONValue) -> Bool { false }
    var canScan: Bool { true }
}

/// Куда отправлять: сервер по HTTP (`HTTPSyncTransport`) или в памяти (`MemorySyncServer`, тесты).
protocol SyncTransport: Sendable {
    func push(_ ops: [SyncOp]) async throws -> SyncPushReply
    /// `allowMassDelete` — человек явно велел «правда — телефон»: серверу можно принять массовое удаление
    /// (`"allow_mass_delete": true` в теле `POST /sync/push`). Сторона, которая поля не знает, шлёт как обычный `push`.
    func push(_ ops: [SyncOp], allowMassDelete: Bool) async throws -> SyncPushReply
    func pull(since: Int) async throws -> SyncPullReply
    func plays(_ plays: [PlayUpload]) async throws -> Int
    /// Шлёт ли эта сторона прослушивания. ПК по Wi‑Fi — нет: их телефон отдаёт серверу сам (`LANSyncTransport`).
    var sendsPlays: Bool { get }
    /// Всё живое на стороне разом (`GET /sync/snapshot`) — для «Отправить / Получить». Умеет только сервер.
    func snapshot() async throws -> SyncPullReply
    /// Одна страница снимка с `rev > after` (`GET /sync/snapshot?after=`) — «Получить» применяет страницы по мере прихода.
    func snapshotPage(after: Int) async throws -> SnapshotPage
    /// Кусок тела крупного значения по заглушке `$blob` (`GET /sync/blob/<sha>`, `Range: bytes=a-b`); `nil` — всё тело.
    /// Нет на стороне — 404. Куски собирает и повторяет движок (`SyncEngine.fetchBlob`).
    func blobPart(_ sha: String, range: Range<Int>?) async throws -> Data
}

/// Страница снимка: `next` — rev последней строки (подставить в `after`), `more` — есть ли ещё.
struct SnapshotPage: Equatable, Sendable {
    var rev: Int
    var changes: [SyncChange]
    var next: Int
    var more: Bool
}

extension SyncTransport {
    var sendsPlays: Bool { true }
    func push(_ ops: [SyncOp], allowMassDelete: Bool) async throws -> SyncPushReply { try await push(ops) }
    func snapshot() async throws -> SyncPullReply { throw SyncError.snapshotUnsupported }
    /// Сторона без страниц отдаёт снимок одной страницей.
    func snapshotPage(after: Int) async throws -> SnapshotPage {
        let all = try await snapshot()
        return SnapshotPage(rev: all.rev, changes: all.changes, next: all.rev, more: false)
    }
    func blobPart(_ sha: String, range: Range<Int>?) async throws -> Data { throw SyncError.snapshotUnsupported }
}

/// Обмен с сервером — порт `sync_once` (Windows `sync.rs`): отправить своё пачками, отправить
/// прослушивания, забрать чужое. Журнал пишется в файл после каждого шага.
@MainActor
final class SyncEngine {
    static let pushBatch = 500
    static let playsBatch = 500
    /// Тело одного `push` / `plays` — не больше (после ~16 КБ российские сети рвут соединение, SERVER_DIAG §6).
    static let pushBytes = 16 * 1024
    /// Запас на служебную часть тела push в `chunks`: `{"ops":[` (8) + `]}` (2) + `,"allow_mass_delete":true` (25) = 35 байт,
    /// остальное — на запятую у первой операции и округление. Меньше 35 нельзя: тело с флагом вылезет за `pushBytes`.
    static let pushEnvelopeBytes = 40

    let deviceId: String
    private(set) var exchangeGeneration = 0
    /// До последней страницы снимка свой курсор отправки продвигается только в памяти.
    private var takingFrom: Int?
    private var blobTask: Task<Void, Never>?
    private(set) var journal: SyncJournal
    /// Идёт применение пришедшего — уведомления хранилищ в это время не свои изменения.
    private(set) var isApplying = false
    private var failedApply = false
    private let adapters: [SyncAdapter]
    private let file: URL?
    private let now: () -> Int64
    /// Прослушивания после метки (мс), по возрастанию `played_at`.
    private let playsSource: ((Int64) -> [PlayUpload])?
    private let session: (@MainActor () -> ListeningSession)?

    private struct Exchange: Equatable {
        let generation: Int
        let session: ListeningSession?
    }

    private var exchange: Exchange { Exchange(generation: exchangeGeneration, session: session?()) }

    /// Куда копятся недокачанные куски картинок (`<sha>.part`), чтобы обрыв не начинал заново.
    private let blobDir: URL
    /// Сколько раз тело не сошлось по sha256 (на запуск); после `blobMaxMismatch` ожидание снимается.
    private var blobMismatch: [String: Int] = [:]
    static let blobChunk = 12 * 1024
    static let blobRetries = 3
    static let blobMaxMismatch = 3

    init(deviceId: String, adapters: [SyncAdapter], file: URL? = nil, blobDir: URL? = nil,
         plays: ((Int64) -> [PlayUpload])? = nil,
         session: (@MainActor () -> ListeningSession)? = nil,
         now: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }) {
        self.deviceId = deviceId
        self.adapters = adapters
        self.file = file
        self.blobDir = blobDir ?? (FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())).appendingPathComponent("sync-blobs")
        self.now = now
        playsSource = plays
        self.session = session
        if let file, let data = try? Data(contentsOf: file), let saved = try? JSONDecoder().decode(SyncJournal.self, from: data) {
            journal = saved
        } else {
            journal = SyncJournal()
        }
    }

    /// Окно после явного массового действия (мс) — как на сервере: 10 минут.
    static let massDeleteWindow: Int64 = 10 * 60 * 1000
    /// До какого момента (мс, `now()`) массовое удаление лайков разрешено. Только в памяти: перезапуск закрывает окно.
    private var massDeleteAllowedUntil: Int64 = 0

    /// Человек сам делает массовое действие (очистка Любимых, «Убрать отмеченные» дублей): следующие 10 минут `scan`
    /// идёт без защиты от массового удаления, а `push` шлёт `allow_mass_delete`. Звать ДО самого действия.
    func allowMassDelete() {
        massDeleteAllowedUntil = now() + Self.massDeleteWindow
    }

    private var massDeleteWindowIsOpen: Bool { now() < massDeleteAllowedUntil }

    /// Сверить хранилища с журналом (своё изменение → новый rev). Вернёт, сколько строк изменилось.
    /// Массовое удаление лайков (разом пропало больше половины сотни и больше пятой части) не отправляется: похоже на
    /// неполную загрузку хранилища, а пропавшие лайки возвращаются в хранилище из журнала (`restoreBlocked`).
    /// `allowMassDelete` — когда человек сам велел («Отправить на сервер»); то же делает открытое `allowMassDelete()`.
    @discardableResult
    func scan(allowMassDelete: Bool = false) -> Int {
        let allow = allowMassDelete || massDeleteWindowIsOpen
        var changed = 0
        for adapter in adapters where adapter.canScan {
            changed += journal.drop(types: adapter.types) { adapter.isExpired($0, value: $1) }
            let result = journal.reconcile(adapter.snapshot(journal: journal), types: adapter.types, now: now(),
                                           allowMassDelete: allow)
            changed += result.changed
            if !result.blocked.isEmpty { restoreBlocked(result, via: adapter) }
        }
        if changed > 0 { save() }
        return changed
    }

    /// Защита не дала записать удаления: строки остались живыми в журнале, а хранилище их потеряло. Возвращаем их в
    /// хранилище тем же путём, что и пришедшие с сервера, но разом (`SyncAdapter.applyBatch`): хранилище и журнал снова совпадают,
    /// следующий `scan` «пропажи» не видит — блок разовый, предупреждение одно на событие.
    private func restoreBlocked(_ result: SyncJournal.RecordResult, via adapter: SyncAdapter) {
        let wasApplying = isApplying
        isApplying = true // это не правка человека — уведомления хранилища не принимать за своё
        defer { isApplying = wasApplying }
        var changes: [SyncChange] = []
        for key in result.blocked {
            guard let value = journal.value(key), !value.isNull else { continue }
            changes.append(SyncChange(type: key.type, key: key.key, value: value, rev: 0))
        }
        // одним вызовом: поштучно каждое возвращение — полная запись базы на главном потоке
        let restored = adapter.applyBatch(changes, journal: journal)
        if restored < changes.count {
            CrashLog.warn("синк: из \(changes.count) пропавших строк в хранилище вернулось \(restored)")
        }
        // как теперь видит хранилище — чтобы следующий scan не принял вернувшееся за своё; не вернулось — не трогаем
        let snapshot = adapter.snapshot(journal: journal)
        for key in result.blocked {
            if let value = snapshot[key] { journal.settle(key, value: value) }
        }
        for (type, count) in result.skipped.sorted(by: { $0.key < $1.key }) {
            CrashLog.warn("синк: из хранилища разом пропало \(count) строк \(type) — удаления не отправлены, вернули \(restored) из журнала (похоже на неполную загрузку)")
        }
        save()
    }

    /// Отменённый запрос может вернуть и данные, и 401 уже после нового входа в тот же аккаунт.
    func invalidateExchanges() {
        exchangeGeneration &+= 1
        if let takingFrom { journal.restorePushed(takingFrom) }
        takingFrom = nil
        blobTask?.cancel()
        blobTask = nil
    }

    private func checkedReply<T: Sendable>(for start: Exchange, _ request: @MainActor () async throws -> T) async throws -> T {
        guard start == exchange, !Task.isCancelled else { throw CancellationError() }
        let result: Result<T, Error>
        do { result = .success(try await request()) }
        catch { result = .failure(error) }
        guard start == exchange, !Task.isCancelled else { throw CancellationError() }
        return try result.get()
    }

    /// «Отправить на сервер» (SPEC §3.10): правда — телефон. Всё своё уходит заново со свежим `client_ts` (настройки
    /// побеждают), а что телефон у себя удалил (в журнале `null`), удаляется и на сервере, даже если там его вернули.
    /// Строки, которых журнал не знает (пришли после последнего `pull`), и строки, которых телефон хранить не умеет
    /// (настройки-объекты ПК, старый журнал волны), не трогаются: телефон их просто не видел — поэтому не
    /// `POST /sync/replace`: тот стёр бы всё чужое и берёт до 500 строк одним телом. Дальше — обычный обмен пачками.
    func sendAll(_ transport: SyncTransport) async throws -> SyncReport {
        try Task.checkCancellation()
        let start = exchange
        scan(allowMassDelete: true)
        let remote = try await checkedReply(for: start) { try await transport.snapshot() }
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
        return try await syncOnce(transport, allowMassDelete: true, start: start)
    }

    /// «Получить с сервера» (SPEC §3.10): правда — сервер. Своё неотправленное отбрасывается, всё живое с сервера
    /// ложится поверх, а чего на сервере нет — удаляется и у телефона. Вернёт, сколько строк применено.
    @discardableResult
    func takeAll(_ transport: SyncTransport) async throws -> Int {
        // первая страница — до сброса своего неотправленного: не дошла — ничего не потеряно
        let start = exchange
        var page = try await checkedReply(for: start) { try await transport.snapshotPage(after: 0) }
        scan()
        let keptPushed = journal.pushedRev
        let keptPulled = journal.pulledRev
        takingFrom = keptPushed
        journal.markPushed(journal.rev) // своё неотправленное — забыто
        var present = Set<SyncKey>()
        var applied = 0
        // курсор pull — rev ПЕРВОЙ страницы: что менялось пока шли страницы, придёт следующим pull (повтор идемпотентен)
        let firstRev = page.rev
        var after = 0
        do {
            while true {
                present.formUnion(page.changes.map { SyncKey($0.type, $0.key) })
                // Обрыв или выгрузка между страницами не должны пропустить параллельное удаление.
                applied += apply(page.changes, moveCursor: false)
                if failedApply { throw CocoaError(.fileWriteUnknown) }
                guard page.more else { break }
                guard page.next > after else { throw SyncError.badPaging }
                after = page.next
                page = try await checkedReply(for: start) { try await transport.snapshotPage(after: after) }
            }
        } catch {
            guard start.generation == exchangeGeneration else { throw CancellationError() }
            takingFrom = nil
            // оборвалось на странице 2+: неотправленное снова неотправлено, курсор pull — как был. Уже применённые
            // страницы остаются (по их ключам своё неотправленное заменено серверным), удаление «чего нет на сервере»
            // не делается — повтор «Получить всё» доводит до конца
            journal.restorePushed(keptPushed)
            journal.pulledRev = keptPulled
            throw error
        }
        // страницы могли сдвинуть соседние строки (порядок Любимых через added_at) — scan принял бы это за свои
        // правки и удаление ниже их пропустило бы; «Получить» забывает своё, поэтому снова отмечаем всё отправленным
        scan()
        journal.markPushed(journal.rev)
        // чего на сервере нет — удаляем у себя (только когда страницы пришли все)
        let missing = journal.rows
            .filter { !present.contains($0.key) && !$0.value.value.isNull }
            .map { SyncChange(type: $0.key.type, key: $0.key.key, value: .null, rev: 0) }
        applied += apply(missing.sorted { SyncKey($0.type, $0.key) < SyncKey($1.type, $1.key) })
        if failedApply {
            takingFrom = nil
            journal.restorePushed(keptPushed)
            journal.pulledRev = keptPulled
            throw CocoaError(.fileWriteUnknown)
        }
        journal.pulledRev = max(keptPulled, firstRev)
        takingFrom = nil
        save()
        startBlobFetch(transport)
        return applied
    }

    /// Заглушка `{"$blob": sha, "bytes": N}` вместо крупного значения (API.md §6, `blobs=1`).
    static func blobRef(_ change: SyncChange) -> SyncJournal.BlobRef? {
        guard case .object = change.value, let sha = change.value["$blob"].string,
              let bytes = change.value["bytes"].int else { return nil }
        return SyncJournal.BlobRef(sha: sha, bytes: bytes, rev: change.rev)
    }

    static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    /// Разбить на пачки с телом ≤ `maxBytes` (обёртка `{"ops":[…]}` — в счёте). Одна большая операция уходит одна.
    static func chunks<T: Encodable>(_ items: [T], maxBytes: Int = SyncEngine.pushBytes) -> [[T]] {
        var result: [[T]] = []
        var current: [T] = []
        var size = pushEnvelopeBytes
        for item in items {
            let n = (try? APIClient.encoder.encode(item).count) ?? 0
            if !current.isEmpty, size + n + 1 > maxBytes {
                result.append(current)
                current = []
                size = pushEnvelopeBytes
            }
            current.append(item)
            size += n + 1
        }
        if !current.isEmpty { result.append(current) }
        return result
    }

    /// Докачка заглушек после обмена: не держит `syncOnce`, одна за раз.
    func startBlobFetch(_ transport: SyncTransport) {
        guard !journal.blobs.isEmpty, blobTask == nil else { return }
        let start = exchange
        blobTask = Task { [weak self] in
            guard let self, self.exchangeGeneration == start.generation else { return }
            defer { if self.exchangeGeneration == start.generation { self.blobTask = nil } }
            guard self.exchange == start else { return }
            await self.fetchBlobs(transport)
        }
    }

    /// Скачать ожидающие картинки, проверить sha256 и применить как обычное изменение. Ошибка сети — остаются
    /// до следующего обмена; 404 — убираются (на сервере их уже нет). Вернёт, сколько применено.
    @discardableResult
    func fetchBlobs(_ transport: SyncTransport) async -> Int {
        let start = exchange
        pruneParts()
        var done = 0
        for (key, ref) in journal.blobs.sorted(by: { $0.key < $1.key }) {
            let part = blobDir.appendingPathComponent("\(ref.sha).part")
            do {
                let data = try await fetchBlob(transport, ref, part: part)
                guard start == exchange, !Task.isCancelled else { return done }
                guard journal.blobs[key] == ref else { // пока качали, пришла новая версия
                    try? FileManager.default.removeItem(at: part)
                    continue
                }
                guard Self.sha256Hex(data) == ref.sha, let value = try? JSONValue(data: data) else {
                    try? FileManager.default.removeItem(at: part) // кусок мог быть битым — в следующий раз заново
                    let fails = (blobMismatch[ref.sha] ?? 0) + 1
                    blobMismatch[ref.sha] = fails
                    if fails >= Self.blobMaxMismatch {
                        NSLog("SyncEngine: тело \(key.key) трижды не сошлось по sha256, ожидание снято")
                        journal.clearBlob(key)
                        blobMismatch[ref.sha] = nil
                        save()
                    }
                    continue
                }
                try? FileManager.default.removeItem(at: part)
                blobMismatch[ref.sha] = nil
                // apply снимает ожидание сам (rev > 0); своё неотправленное по-прежнему важнее
                apply([SyncChange(type: key.type, key: key.key, value: value, rev: ref.rev)], moveCursor: false)
                done += 1
            } catch {
                // сеть — остаётся до следующего раза, переходим к следующей; 404 — на сервере её уже нет
                guard start == exchange, !Task.isCancelled else { return done }
                guard (error as? APIError)?.status == 404 else { continue }
                try? FileManager.default.removeItem(at: part)
                if journal.blobs[key] == ref {
                    journal.clearBlob(key)
                    save()
                }
            }
        }
        return done
    }

    /// Недокачанные куски картинок, которых больше никто не ждёт (новая версия, смена стороны синка, выход), — прочь.
    private func pruneParts() {
        let wanted = Set(journal.blobs.values.map { "\($0.sha).part" })
        let files = (try? FileManager.default.contentsOfDirectory(at: blobDir, includingPropertiesForKeys: nil)) ?? []
        for file in files where file.pathExtension == "part" && !wanted.contains(file.lastPathComponent) {
            try? FileManager.default.removeItem(at: file)
        }
    }

    /// Тело по заглушке: до 12 КБ — одним запросом, больше — кусками `Range` по 12 КБ. Каждый кусок — до 3 попыток;
    /// накопленное лежит в `<sha>.part`, поэтому после обрыва докачка идёт с того же места.
    private func fetchBlob(_ transport: SyncTransport, _ ref: SyncJournal.BlobRef, part: URL) async throws -> Data {
        guard ref.bytes > Self.blobChunk else {
            return try await retrying { try await transport.blobPart(ref.sha, range: nil) }
        }
        var data = (try? Data(contentsOf: part)) ?? Data()
        if data.count > ref.bytes { data = Data() }
        while data.count < ref.bytes {
            let from = data.count
            let range = from ..< min(from + Self.blobChunk, ref.bytes)
            let chunk = try await retrying { try await transport.blobPart(ref.sha, range: range) }
            // как `fill_blob` на ПК: кусок не той длины (прокси выбросил Range) — не дописываем
            if chunk.count != range.count { throw URLError(.badServerResponse) }
            data.append(chunk)
            try? FileManager.default.createDirectory(at: part.deletingLastPathComponent(), withIntermediateDirectories: true)
            try? data.write(to: part, options: .atomic)
        }
        return data
    }

    /// До `blobRetries` попыток; 404 повторять незачем.
    private func retrying(_ work: () async throws -> Data) async throws -> Data {
        var last: Error = URLError(.badServerResponse)
        for attempt in 0 ..< Self.blobRetries {
            if attempt > 0 { try? await Task.sleep(for: .milliseconds(500 * attempt)) }
            do {
                return try await work()
            } catch {
                if (error as? APIError)?.status == 404 { throw error }
                last = error
            }
        }
        throw last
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
    /// `moveCursor` — сдвинуть курсор pull по rev пришедшего. Докачка картинок его не двигает: заглушка могла прийти
    /// с поздней страницы «Получить всё», а курсор там нарочно стоит на первой (иначе удаление, сделанное, пока шли
    /// страницы, следующий pull пропустит).
    @discardableResult
    func apply(_ changes: [SyncChange], moveCursor: Bool = true) -> Int {
        scan() // свежие свои правки — сначала в журнал, чтобы их не затёрло
        isApplying = true
        defer { isApplying = false }
        var applied = 0
        failedApply = false
        let before = journal
        var touched: [SyncKey: SyncAdapter] = [:]
        for change in changes.sorted(by: { $0.rev < $1.rev }) {
            let key = SyncKey(change.type, change.key)
            if key.type == "setting", RetiredAudioSettings.keys.contains(key.key) {
                journal.clearBlob(key)
                continue
            }
            // новая версия строки снимает старое ожидание картинки (повтор с rev 0 — не новая версия)
            if change.rev > 0 || change.value.isNull { journal.clearBlob(key) }
            if journal.isPending(key) {
                if journal.value(key) != change.value {
                    adapters.first { $0.types.contains(change.type) }?.conflicting(change, journal: journal)
                }
                continue
            }
            if let ref = Self.blobRef(change) {
                journal.setBlob(key, ref) // значение придёт отдельно (`fetchBlobs`), строку не трогаем
                continue
            }
            let adapter = adapters.first { $0.types.contains(change.type) }
            journal.store(key, value: change.value, foreign: true, now: now())
            guard let adapter, adapter.apply(change, journal: journal) else { continue }
            journal.store(key, value: change.value, foreign: false, now: now())
            touched[key] = adapter
            applied += 1
        }
        for adapter in adapters {
            let adopted = adapter.finishApply(journal: journal)
            if adapter.failedApply {
                failedApply = true
                journal.restore(adapter.types, from: before)
                continue
            }
            for key in adopted.sorted() where !journal.isPending(key) {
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
        if moveCursor, !failedApply, let max = changes.map(\.rev).max(), max > journal.pulledRev { journal.pulledRev = max }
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

    /// Один полный обмен. `allowMassDelete` — явное «Отправить на сервер» (или открытое `allowMassDelete()`):
    /// и сверка с хранилищем, и `push` идут с флагом. Окно читается на каждой пачке отправки, как на ПК: открытое
    /// посреди многопачечной отправки действует сразу.
    func syncOnce(_ transport: SyncTransport, allowMassDelete explicit: Bool = false) async throws -> SyncReport {
        try await syncOnce(transport, allowMassDelete: explicit, start: exchange)
    }

    enum PendingGroup { case library, plays }

    var pendingPlays: Int {
        let start = exchange
        let owner = start.session?.owner.accountKey
        guard start.session == nil || owner != nil else { return 0 }
        return playsSource?(journal.playsCursor(owner)).count ?? 0
    }

    func retry(_ group: PendingGroup, on transport: SyncTransport) async throws {
        _ = try await syncOnce(transport, allowMassDelete: false, start: exchange, only: group)
    }

    private func syncOnce(_ transport: SyncTransport, allowMassDelete explicit: Bool, start: Exchange,
                          only: PendingGroup? = nil) async throws -> SyncReport {
        guard start == exchange, !Task.isCancelled else { throw CancellationError() }
        var report = SyncReport()
        if only != .plays {
            scan(allowMassDelete: explicit)
            while true {
                let plan = pendingOps()
                if plan.ops.isEmpty {
                    markPushed(plan.upto)
                    break
                }
                // тело ≤ 16 КБ: пачка режется по размеру, курсор сдвигается по каждой отправленной части
                let parts = Self.chunks(plan.ops)
                for (index, part) in parts.enumerated() {
                    let reply = try await checkedReply(for: start) {
                        try await transport.push(part, allowMassDelete: explicit || massDeleteWindowIsOpen)
                    }
                    let applied = Set(reply.applied)
                    // сервер подтверждает каждую операцию; не все — курсор не сдвигаем, повторим позже
                    if part.contains(where: { !applied.contains($0.opId) }) {
                        throw SyncError.partial(applied: reply.applied.count, sent: part.count)
                    }
                    report.pushed += part.count
                    if index + 1 < parts.count, let next = parts[index + 1].first {
                        markPushed(next.rev - 1)
                    } else {
                        markPushed(plan.upto)
                    }
                }
                if plan.ops.count < Self.pushBatch { break }
            }
        }
        if only != .library {
            let owner = start.session?.owner.accountKey
            // Гостевые прослушивания и строки до подтверждения профиля серверу не принадлежат.
            // В автономном движке без сессий прежний источник и курсор сохраняют свой контракт.
            if let playsSource, transport.sendsPlays, start.session == nil || owner != nil {
                while true {
                    guard start == exchange, !Task.isCancelled else { throw CancellationError() }
                    let all = playsSource(journal.playsCursor(owner))
                    let candidates = Array(all.prefix(Self.playsBatch))
                    guard var batch = Self.chunks(candidates).first else { break }
                    // курсор — `playedAt` последнего, источник отдаёт строго позже: резать можно только между разными
                    // `playedAt`, иначе второе прослушивание с той же меткой потеряется (UNIQUE на сервере повтор не удвоит)
                    if batch.count < all.count, all[batch.count].playedAt == batch[batch.count - 1].playedAt {
                        var cut = batch.count
                        while cut > 0, all[cut].playedAt == all[cut - 1].playedAt { cut -= 1 }
                        if cut > 0 { batch = Array(batch.prefix(cut)) } // иначе вся пачка с одной меткой — шлём как есть
                    }
                    guard let last = batch.last?.playedAt else { break }
                    _ = try await checkedReply(for: start) { try await transport.plays(batch) }
                    report.plays += batch.count
                    journal.confirmPlays(owner, through: last)
                    save()
                    if batch.count == all.count { break }
                }
            }
        }
        // Кнопка повтора не трогает входящие изменения и соседнюю категорию.
        if only != nil { return report }
        let reply = try await checkedReply(for: start) { try await transport.pull(since: journal.pulledRev) }
        report.pulled = apply(reply.changes)
        if failedApply { throw CocoaError(.fileWriteUnknown) }
        if reply.rev > journal.pulledRev {
            journal.pulledRev = reply.rev
            save()
        }
        startBlobFetch(transport)
        return report
    }

    /// С кем обмен (`SyncTarget.tag`): сменилась сторона — курсоры с нуля.
    func use(target tag: String) {
        if (journal.target ?? "server") != tag { invalidateExchanges() }
        if journal.use(target: tag) { save() }
    }

    /// Выход из аккаунта.
    func reset() {
        invalidateExchanges()
        journal.reset()
        save()
    }

    private func save() {
        guard let file else { return }
        var snapshot = journal
        if let takingFrom { snapshot.restorePushed(takingFrom) }
        guard let data = try? JSONEncoder().encode(snapshot) else { return }
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: file, options: .atomic)
    }
}

/// Сервер Sonar по HTTP (API.md §6).
struct HTTPSyncTransport: SyncTransport {
    let client: APIClient

    private struct PushBody: Encodable {
        var ops: [SyncOp]
        /// `nil` — поле не пишется (обычный обмен); `true` — человек явно велел «Отправить на сервер».
        var allowMassDelete: Bool?

        enum CodingKeys: String, CodingKey {
            case ops
            case allowMassDelete = "allow_mass_delete"
        }
    }
    private struct PlaysBody: Encodable { var plays: [PlayUpload] }
    private struct Accepted: Decodable { var accepted: Int }

    func push(_ ops: [SyncOp]) async throws -> SyncPushReply {
        try await push(ops, allowMassDelete: false)
    }

    func push(_ ops: [SyncOp], allowMassDelete: Bool) async throws -> SyncPushReply {
        try await client.send("POST", "sync/push", body: PushBody(ops: ops, allowMassDelete: allowMassDelete ? true : nil))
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
                // blobs=1: картинки профиля приходят заглушкой, тело — отдельно (`blob`)
                page = try await client.send("GET", "sync/pull", query: [("since", String(reply.rev)), ("max_bytes", String(Self.pullBytes)), ("blobs", "1")])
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

    private struct SnapshotBody: Decodable {
        var rev: Int
        var changes: [SyncChange]
        var next: Int?
        var more: Bool?
    }

    func snapshotPage(after: Int) async throws -> SnapshotPage {
        let body: SnapshotBody = try await client.send("GET", "sync/snapshot", query: [
            ("after", String(after)), ("max_bytes", String(Self.pullBytes)), ("blobs", "1"),
        ])
        let next = body.next ?? body.changes.map(\.rev).max() ?? after
        return SnapshotPage(rev: body.rev, changes: body.changes, next: next, more: body.more == true)
    }

    /// Снимок целиком (для «Отправить»): те же страницы, собранные подряд.
    func snapshot() async throws -> SyncPullReply {
        var all = SyncPullReply(rev: 0, changes: [])
        var after = 0
        while true {
            let page = try await snapshotPage(after: after)
            all.changes += page.changes
            all.rev = max(all.rev, page.rev)
            guard page.more else { break }
            guard page.next > after else { throw SyncError.badPaging }
            after = page.next
        }
        return all
    }

    func blobPart(_ sha: String, range: Range<Int>?) async throws -> Data {
        let headers = range.map { [("Range", "bytes=\($0.lowerBound)-\($0.upperBound - 1)")] } ?? []
        return try await client.data("GET", "sync/blob/\(sha)", headers: headers)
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

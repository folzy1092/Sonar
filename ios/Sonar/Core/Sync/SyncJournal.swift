import Foundation

/// Журнал синка на телефоне. На ПК каждая строка SQLite сама несёт `rev`; на iPhone данные лежат в JSON
/// хранилищ (`LibraryStore`, `SettingsStore`…), поэтому журнал держит рядом последнее известное значение
/// каждой строки и её `rev`. `scan` сравнивает снимок хранилищ с журналом: новое или изменённое получает
/// свежий `rev` (как `next_rev()` на ПК), пропавшее — tombstone `.null`.
///
/// «Не отправлено» = `rev > pushedRev`. Пришедшее с сервера пишется с `rev = 0` — обратно не поедет.
/// Строки, которые телефон хранить не умеет (настройки-объекты ПК; альбом или исполнитель без карточки, пока своей записи нет; элемент плейлиста, пока сам
/// плейлист не пришёл),
/// лежат здесь же с `foreign = true`: не теряются и не превращаются в удаление.
struct SyncJournal: Codable, Equatable, Sendable {
    struct Row: Codable, Equatable, Sendable {
        var value: JSONValue
        var rev: Int
        var ts: Int64
        var foreign = false
    }

    private(set) var rows: [SyncKey: Row] = [:]
    /// Глобальный локальный счётчик (`sync_rev` на ПК).
    private(set) var rev = 0
    /// Всё до этого rev отправлено.
    private(set) var pushedRev = 0
    /// До какого серверного rev уже получено (`GET /sync/pull?since=`).
    var pulledRev = 0
    /// Прослушивания до этого момента (мс) уже ушли в `POST /plays`.
    var playsUploadedAt: Int64 = 0
    /// Старый курсор не указывает на владельца. Для раздельной истории начинаем с нуля
    /// и помним подтверждения каждой области даже при выходе из аккаунта.
    private var playsByOwner: [String: Int64] = [:]

    func playsCursor(_ owner: String?) -> Int64 {
        guard let owner else { return playsUploadedAt }
        return playsByOwner[owner] ?? 0
    }

    mutating func confirmPlays(_ owner: String?, through date: Int64) {
        if let owner { playsByOwner[owner] = max(playsCursor(owner), date) }
        else { playsUploadedAt = max(playsUploadedAt, date) }
    }
    /// С кем идёт обмен (`SyncTarget.tag`: сервер или ПК по Wi‑Fi). `nil` — журнал до синка по Wi‑Fi, был только сервер.
    private(set) var target: String?
    /// Картинки профиля, которые сервер прислал заглушкой `{"$blob"…}`: ждут докачки (`SyncEngine.fetchBlobs`).
    private(set) var blobs: [SyncKey: BlobRef] = [:]

    /// Заглушка крупного значения: sha256 тела `value_json`, его длина и серверный rev строки.
    struct BlobRef: Codable, Equatable, Sendable {
        var sha: String
        var bytes: Int
        var rev: Int
    }

    enum CodingKeys: String, CodingKey {
        case rows, rev, pushedRev, pulledRev, playsUploadedAt, playsByOwner, target, blobs
    }

    private struct StoredBlob: Codable {
        var t: String
        var k: String
        var ref: BlobRef
    }

    init() {}

    /// Вернуть курсор отправки назад (`takeAll` оборвался — своё неотправленное не забываем).
    mutating func restorePushed(_ upto: Int) { pushedRev = upto }

    mutating func setBlob(_ key: SyncKey, _ ref: BlobRef) { blobs[key] = ref }

    mutating func clearBlob(_ key: SyncKey) { blobs[key] = nil }

    // словарь с ключом-структурой JSON пишет массивом пар — пишем списком строк
    private struct StoredRow: Codable {
        var t: String
        var k: String
        var row: Row
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let list = try c.decodeIfPresent([StoredRow].self, forKey: .rows) ?? []
        rows = Dictionary(list.map { (SyncKey($0.t, $0.k), $0.row) }, uniquingKeysWith: { _, b in b })
        rev = try c.decodeIfPresent(Int.self, forKey: .rev) ?? 0
        pushedRev = try c.decodeIfPresent(Int.self, forKey: .pushedRev) ?? 0
        pulledRev = try c.decodeIfPresent(Int.self, forKey: .pulledRev) ?? 0
        playsUploadedAt = try c.decodeIfPresent(Int64.self, forKey: .playsUploadedAt) ?? 0
        playsByOwner = try c.decodeIfPresent([String: Int64].self, forKey: .playsByOwner) ?? [:]
        target = try c.decodeIfPresent(String.self, forKey: .target)
        let stored = try c.decodeIfPresent([StoredBlob].self, forKey: .blobs) ?? []
        blobs = Dictionary(stored.map { (SyncKey($0.t, $0.k), $0.ref) }, uniquingKeysWith: { _, b in b })
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(rows.sorted { $0.key < $1.key }.map { StoredRow(t: $0.key.type, k: $0.key.key, row: $0.value) }, forKey: .rows)
        try c.encode(rev, forKey: .rev)
        try c.encode(pushedRev, forKey: .pushedRev)
        try c.encode(pulledRev, forKey: .pulledRev)
        try c.encode(playsUploadedAt, forKey: .playsUploadedAt)
        if !playsByOwner.isEmpty { try c.encode(playsByOwner, forKey: .playsByOwner) }
        try c.encodeIfPresent(target, forKey: .target)
        if !blobs.isEmpty {
            try c.encode(blobs.sorted { $0.key < $1.key }.map { StoredBlob(t: $0.key.type, k: $0.key.key, ref: $0.value) }, forKey: .blobs)
        }
    }

    /// Сменить сторону обмена. Новая не видела ни нашего `pushedRev`, ни своего `rev` — отправляем всё
    /// заново и забираем всё её (повтор безопасен: сторона узнаёт значение). Строки с `rev = 0` — пришедшие
    /// и наше же эхо от прежней стороны — получают свежий `rev`, иначе сброс `pushedRev` их не поднимет
    /// (как `Store::sync_target` на ПК). Прослушивания не трогаем — ПК их не берёт, метка `playsUploadedAt`
    /// только про сервер. Вернёт, сменилась ли сторона.
    @discardableResult
    mutating func use(target tag: String) -> Bool {
        if (target ?? "server") == tag {
            target = tag
            return false
        }
        target = tag
        for key in rows.keys.sorted() where rows[key]?.rev == 0 {
            rev += 1
            rows[key]?.rev = rev
        }
        pushedRev = 0
        pulledRev = 0
        blobs = [:] // новая сторона пришлёт свои заглушки заново
        return true
    }

    // MARK: чтение

    func value(_ key: SyncKey) -> JSONValue? {
        rows[key].map(\.value)
    }

    func value(_ type: String, _ key: String) -> JSONValue? {
        value(SyncKey(type, key))
    }

    /// При отказе диска не подтверждаем новые строки не записавшегося
    /// адаптера. Независимые хранилища уже могли принять свою часть ответа.
    mutating func restore(_ types: Set<String>, from before: Self) {
        rows = rows.filter { !types.contains($0.key.type) }
        blobs = blobs.filter { !types.contains($0.key.type) }
        for (key, row) in before.rows where types.contains(key.type) { rows[key] = row }
        for (key, ref) in before.blobs where types.contains(key.type) { blobs[key] = ref }
    }

    /// Есть ли у строки своё неотправленное изменение.
    func isPending(_ key: SyncKey) -> Bool {
        (rows[key]?.rev ?? 0) > pushedRev
    }

    var pendingCount: Int {
        rows.values.filter { $0.rev > pushedRev }.count
    }

    // MARK: свои изменения

    /// Защита от массового удаления — как на сервере `sync.MASS_DELETE_*`: если из хранилища разом пропало больше
    /// `massDeleteMin` лайков и больше `massDeleteShare` от живых, это не похоже на выбор человека (скорее хранилище
    /// загрузилось пустым или неполным) — удаления не записываются, а сами строки `SyncEngine.scan` возвращает в
    /// хранилище (`RecordResult.blocked`). Защита — только у `like`, как на сервере; остальные типы удаляются как обычно.
    /// Менять в обоих местах: server/sonar/sync.py MASS_DELETE_* (сервер считает окно 10 минут только по like).
    static let massDeleteMin = 50
    static let massDeleteShare = 0.2
    static let massDeleteTypes: Set<String> = ["like"]

    /// Итог `reconcile`: сколько строк изменилось, по каким типам удаления пропущены (тип → сколько строк пропало)
    /// и какие именно строки остались живыми в журнале из-за защиты.
    struct RecordResult: Equatable, Sendable {
        var changed = 0
        var skipped: [String: Int] = [:]
        var blocked: [SyncKey] = []
    }

    /// Сверить снимок хранилищ с журналом для типов `types`. Вернёт, сколько строк изменилось.
    /// `allowMassDelete` — человек явно сказал «правда — телефон» («Отправить на сервер»): защита не действует.
    @discardableResult
    mutating func record(_ snapshot: [SyncKey: JSONValue], types: Set<String>, now: Int64,
                         allowMassDelete: Bool = false) -> Int {
        reconcile(snapshot, types: types, now: now, allowMassDelete: allowMassDelete).changed
    }

    /// То же, что `record`, но ещё говорит, у каких типов удаления не записаны из-за защиты от массового удаления.
    @discardableResult
    mutating func reconcile(_ snapshot: [SyncKey: JSONValue], types: Set<String>, now: Int64,
                            allowMassDelete: Bool = false) -> RecordResult {
        var result = RecordResult()
        var changed = 0
        for (key, value) in snapshot.sorted(by: { $0.key < $1.key }) where types.contains(key.type) {
            if let row = rows[key], row.value == value, !row.foreign { continue }
            if let row = rows[key], row.value == value, row.foreign {
                // своё совпало с пришедшим — теперь строка наша, отправлять нечего
                rows[key]?.foreign = false
                continue
            }
            rev += 1
            rows[key] = Row(value: value, rev: rev, ts: now)
            changed += 1
        }
        // по защищённым типам отдельно: сколько своих живых строк и сколько из них пропало в снимке
        var live: [String: Int] = [:]
        var gone: [String: Int] = [:]
        for (key, row) in rows where types.contains(key.type) && Self.massDeleteTypes.contains(key.type)
            && !row.foreign && !row.value.isNull {
            live[key.type, default: 0] += 1
            if snapshot[key] == nil { gone[key.type, default: 0] += 1 }
        }
        var blocked = Set<String>()
        if !allowMassDelete {
            for (type, count) in gone where count > Self.massDeleteMin
                && Double(count) > Self.massDeleteShare * Double(live[type] ?? 0) {
                blocked.insert(type)
                result.skipped[type] = count
            }
        }
        for (key, row) in rows.sorted(by: { $0.key < $1.key })
        where types.contains(key.type) && !row.foreign && !row.value.isNull && snapshot[key] == nil {
            if blocked.contains(key.type) {
                result.blocked.append(key)
                continue
            }
            rev += 1
            rows[key] = Row(value: .null, rev: rev, ts: now)
            changed += 1
        }
        result.changed = changed
        return result
    }

    /// Неотправленное, не больше `limit` операций.
    func pendingOps(deviceId: String, limit: Int) -> PushPlan {
        var ops = rows.compactMap { key, row -> SyncOp? in
            guard row.rev > pushedRev else { return nil }
            return SyncOp(opId: "\(deviceId):\(key.type):\(key.key):\(row.rev)", type: key.type, key: key.key,
                          value: row.value, clientTs: row.ts, rev: row.rev)
        }
        ops.sort { $0.rev < $1.rev }
        var upto = ops.last?.rev ?? max(pushedRev, rev)
        if ops.count > limit {
            upto = ops[limit].rev - 1
            ops = Array(ops.prefix(limit))
        }
        return PushPlan(ops: ops, upto: upto)
    }

    /// Убрать строки типов `types`, которые больше не держим (`SyncAdapter.isExpired`), — без tombstone.
    /// Вернёт, сколько убрано.
    @discardableResult
    mutating func drop(types: Set<String>, where expired: (SyncKey, JSONValue) -> Bool) -> Int {
        let gone = rows.filter { types.contains($0.key.type) && expired($0.key, $0.value.value) }.map(\.key)
        for key in gone { rows[key] = nil }
        return gone.count
    }

    /// «Отправить»: всё своё (типов `types`, не «чужое», не удалённое) — заново со свежим `rev` и `ts`, плюс удаления
    /// для `deleting`. Следующая отправка унесёт это новыми `op_id`.
    mutating func republish(types: Set<String>, deleting: [SyncKey], now: Int64) {
        for key in rows.keys.sorted() {
            guard let row = rows[key], types.contains(key.type), !row.foreign, !row.value.isNull else { continue }
            rev += 1
            rows[key] = Row(value: row.value, rev: rev, ts: now)
        }
        for key in deleting.sorted() {
            rev += 1
            rows[key] = Row(value: .null, rev: rev, ts: now)
        }
    }

    /// Сервер принял отправку — всё до `upto` отправлено.
    mutating func markPushed(_ upto: Int) {
        if upto > pushedRev { pushedRev = upto }
    }

    // MARK: пришедшее

    /// Записать пришедшее с сервера (`rev = 0` — уже на сервере).
    mutating func store(_ key: SyncKey, value: JSONValue, foreign: Bool, now: Int64) {
        rows[key] = Row(value: value, rev: 0, ts: now, foreign: foreign)
    }

    /// Хранилище приняло пришедшую строку позже (`SyncAdapter.finishApply`): она больше не «чужая».
    mutating func adopt(_ key: SyncKey) {
        rows[key]?.foreign = false
    }

    /// После применения: значение, каким его теперь видит хранилище (чтобы `scan` не принял его за своё).
    mutating func settle(_ key: SyncKey, value: JSONValue?) {
        guard var row = rows[key], row.rev <= pushedRev else { return }
        row.value = value ?? .null
        rows[key] = row
    }

    /// Выход из аккаунта: другой аккаунт начнёт с чистого слияния. Данные на телефоне не трогаются.
    mutating func reset() {
        let confirmed = playsByOwner
        self = SyncJournal()
        playsByOwner = confirmed
    }
}

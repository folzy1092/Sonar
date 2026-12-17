import Foundation

// Дистанционное отключение функций (docs/RELIABILITY_7.md п. 6) — чистая логика: проверка документа, правило ревизий и
// файл. Сеть, расписание и наблюдаемое состояние — `RemoteFlagsLive.swift`. Формат и правила клиента — API.md, блок
// «Флаги функций» у `GET /config`; общие векторы — `updates/flags-vectors.json`.
// Менять в обоих местах: Windows `src-tauri/src/remote_flags.rs` + `src/lib/remote-flags.svelte.ts`, Android — свой клиент.
//
// Документ — Compact JWS `sonar-flags+jws`, подписан ключом РЕШЕНИЙ (тот же набор, что у решений об обновлении;
// `SignedUpdateVerifier.decisionPayload`). Нет ключей в сборке — флаги не действуют никогда. Флаг только ВЫКЛЮЧАЕТ
// функцию из `RemoteFlags.known` на срок `until`; настройка пользователя не меняется и не стирается.
//
// Правило ревизий: принимаем, если подпись и формат верны и пара (revision, issued_at) не младше уже виденной;
// младшую не принимаем никогда. «Виденная» — наибольшая из отметки (`remote-flags.mark`, хранится отдельно от токена),
// токена в файле и всего принятого в этом процессе: порча токена не открывает путь к откату, порча отметки — берём
// планку из токена. Срок документа на приём не влияет: просрочка ревизию не стирает, но функцию возвращает.
//
// Изоляция: всё здесь — значения `Sendable` и `nonisolated`; состояние (`RemoteFlagsLedger`) — значение, владеет
// им `RemoteFlags` на главном акторе.

/// (revision, issued_at): порядок кортежа — ровно правило «не младше по ревизии, при равной — по времени выпуска».
struct RemoteFlagsStamp: Comparable, Equatable, Sendable {
    let revision: Int
    let issuedAt: Int

    nonisolated static func < (lhs: RemoteFlagsStamp, rhs: RemoteFlagsStamp) -> Bool {
        (lhs.revision, lhs.issuedAt) < (rhs.revision, rhs.issuedAt)
    }
}

enum RemoteFlagsError: Error, Equatable, Sendable {
    /// Подпись, заголовок, `typ` или ключ не прошли.
    case signature
    /// Подпись верна, но содержимое не по формату.
    case format
    /// Ревизия младше уже виденной.
    case stale
}

/// Проверенный документ.
struct RemoteFlagsDocument: Equatable, Sendable {
    struct Entry: Equatable, Sendable {
        let platforms: [String]
        let until: Int
    }

    let revision: Int
    let issuedAt: Int
    let expiresAt: Int
    let flags: [String: Entry]

    nonisolated var stamp: RemoteFlagsStamp { RemoteFlagsStamp(revision: revision, issuedAt: issuedAt) }

    /// Функция выключена на платформе в момент `nowMS`: документ не просрочен, флаг есть, платформа в списке, `until`
    /// не вышел. Иначе — функция работает как обычно (безопасное поведение при истечении — «включена»).
    nonisolated func isOff(_ name: String, platform: String, nowMS: Int) -> Bool {
        guard nowMS < expiresAt, let entry = flags[name] else { return false }
        return entry.platforms.contains(platform) && nowMS < entry.until
    }

    /// Ближайший момент после `nowMS`, когда ответ `isOff` для известных имён на платформе может измениться.
    nonisolated func nextChange(known: [String], platform: String, after nowMS: Int) -> Int? {
        var moments = [expiresAt]
        for name in known {
            if let entry = flags[name], entry.platforms.contains(platform) { moments.append(entry.until) }
        }
        return moments.filter { $0 > nowMS }.min()
    }
}

enum RemoteFlagsRules {
    nonisolated static let tokenType = "sonar-flags+jws"
    nonisolated static let platform = "ios"
    nonisolated static let platforms = ["android", "ios", "windows"]
    nonisolated static let maxFlags = 32
    nonisolated static let maxNameLength = 32
    nonisolated static let maxInteger = 9_007_199_254_740_991
    /// Принятый токен не бывает больше `SignedUpdateVerifier` (8 КБ); файл крупнее — порча.
    nonisolated static let maxFileBytes = 16 * 1024

    /// Подпись (ключи решений), потом формат. Любая ошибка — документа нет.
    nonisolated static func parse(_ token: String, verifier: SignedUpdateVerifier) throws -> RemoteFlagsDocument {
        let payload: Data
        do {
            payload = try verifier.decisionPayload(token, type: tokenType)
        } catch {
            throw RemoteFlagsError.signature
        }
        guard let value = StrictJSON.parse(payload), case let .object(top) = value,
              Set(top.keys) == ["revision", "issued_at", "expires_at", "flags"],
              case let .int(revision) = top["revision"], case let .int(issuedAt) = top["issued_at"],
              case let .int(expiresAt) = top["expires_at"], case let .object(rawFlags) = top["flags"],
              inRange(revision), inRange(issuedAt), inRange(expiresAt), expiresAt > issuedAt,
              rawFlags.count <= maxFlags else { throw RemoteFlagsError.format }
        var flags: [String: RemoteFlagsDocument.Entry] = [:]
        for (name, raw) in rawFlags {
            guard validName(name), case let .object(entry) = raw, Set(entry.keys) == ["platforms", "until"],
                  case let .array(rawPlatforms) = entry["platforms"], case let .int(until) = entry["until"],
                  inRange(until) else { throw RemoteFlagsError.format }
            var names: [String] = []
            for item in rawPlatforms {
                guard case let .string(platform) = item else { throw RemoteFlagsError.format }
                names.append(platform)
            }
            guard validPlatforms(names) else { throw RemoteFlagsError.format }
            flags[name] = .init(platforms: names, until: until)
        }
        return RemoteFlagsDocument(revision: revision, issuedAt: issuedAt, expiresAt: expiresAt, flags: flags)
    }

    private nonisolated static func inRange(_ value: Int) -> Bool { (1 ... maxInteger).contains(value) }

    /// `^[a-z][a-z0-9_]{0,31}$`.
    private nonisolated static func validName(_ name: String) -> Bool {
        let bytes = Array(name.utf8)
        guard (1 ... maxNameLength).contains(bytes.count), (97 ... 122).contains(bytes[0]) else { return false }
        return bytes.allSatisfy { (97 ... 122).contains($0) || (48 ... 57).contains($0) || $0 == 95 }
    }

    /// Непустой список без повторов, по алфавиту, только из известных платформ.
    private nonisolated static func validPlatforms(_ names: [String]) -> Bool {
        !names.isEmpty && names.allSatisfy(platforms.contains) && zip(names, names.dropFirst()).allSatisfy { $0 < $1 }
    }
}

/// Файлы флагов в одном каталоге `Application Support/Sonar/remote-flags/`. Запись атомарная.
/// - `remote-flags.jws` — последний принятый токен. Читается всегда с перепроверкой подписи и формата; порча, чужой
///   ключ или пустой файл — как будто файла нет.
/// - `remote-flags.mark` — отметка: наибольшая принятая пара (revision, issued_at), текстом `"<revision> <issued_at>"`.
///   Живёт отдельно от токена, чтобы порча токена не открывала путь к откату. Не подписана: порча или отсутствие —
///   отметки нет (планку тогда задаёт токен).
struct RemoteFlagsFile: Sendable {
    nonisolated static let name = "remote-flags.jws"
    nonisolated static let markName = "remote-flags.mark"
    nonisolated static let maxMarkBytes = 64
    let directory: URL

    nonisolated init(directory: URL) { self.directory = directory }

    nonisolated static var defaultDirectory: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        return base.appendingPathComponent("Sonar/remote-flags", isDirectory: true)
    }

    nonisolated var url: URL { directory.appendingPathComponent(Self.name) }
    nonisolated var markURL: URL { directory.appendingPathComponent(Self.markName) }

    nonisolated func read(verifier: SignedUpdateVerifier) -> RemoteFlagsDocument? {
        guard let data = try? Data(contentsOf: url), data.count <= RemoteFlagsRules.maxFileBytes,
              let text = String(data: data, encoding: .utf8) else { return nil }
        return try? RemoteFlagsRules.parse(text.trimmingCharacters(in: .whitespacesAndNewlines), verifier: verifier)
    }

    /// Временный файл и переименование (`.atomic`): оборванная запись не оставит полфайла.
    nonisolated func write(_ token: String) throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data(token.utf8).write(to: url, options: .atomic)
    }

    /// Отметка из файла; не по формату (два целых без знака в допустимых границах) — `nil`.
    nonisolated func readMark() -> RemoteFlagsStamp? {
        guard let data = try? Data(contentsOf: markURL), data.count <= Self.maxMarkBytes,
              let text = String(data: data, encoding: .utf8) else { return nil }
        let parts = text.trimmingCharacters(in: .whitespacesAndNewlines).split(separator: " ", omittingEmptySubsequences: false)
        guard parts.count == 2, let revision = Int(parts[0]), String(revision) == parts[0],
              let issuedAt = Int(parts[1]), String(issuedAt) == parts[1],
              (1 ... RemoteFlagsRules.maxInteger).contains(revision),
              (1 ... RemoteFlagsRules.maxInteger).contains(issuedAt) else { return nil }
        return RemoteFlagsStamp(revision: revision, issuedAt: issuedAt)
    }

    nonisolated func writeMark(_ stamp: RemoteFlagsStamp) throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data("\(stamp.revision) \(stamp.issuedAt)".utf8).write(to: markURL, options: .atomic)
    }
}

/// Правило ревизий. Значение: `seen` — самая молодая пара из отметки, токена в файле и всего принятого в этом процессе.
struct RemoteFlagsLedger: Sendable {
    private(set) var seen: RemoteFlagsStamp?

    nonisolated init() {}

    private nonisolated mutating func raise(to stamp: RemoteFlagsStamp?) {
        guard let stamp else { return }
        if let seen, seen >= stamp { return }
        seen = stamp
    }

    /// Поднять планку по отметке и токену из файла. Возвращает токен, если он и есть самая молодая пара: токен младше
    /// отметки (файл подменили или запись оборвалась) не действует — это тот же откат.
    private nonisolated mutating func loadFloor(file: RemoteFlagsFile, verifier: SignedUpdateVerifier) -> RemoteFlagsDocument? {
        let saved = file.read(verifier: verifier)
        raise(to: file.readMark())
        raise(to: saved?.stamp)
        guard let saved, let seen, saved.stamp >= seen else { return nil }
        return saved
    }

    /// Действующий документ из файла (и подъём планки). Нет файла или порча — `nil`, планка остаётся.
    nonisolated mutating func current(file: RemoteFlagsFile, verifier: SignedUpdateVerifier) -> RemoteFlagsDocument? {
        loadFloor(file: file, verifier: verifier)
    }

    /// Проверить токен, применить правило ревизий и сохранить принятый (отметка первой). Не записалось — документ
    /// всё равно действует до перезапуска, а планка не даст принять младшую; о сбое записи — один вызов `onWriteFailure`.
    nonisolated mutating func accept(_ token: String, file: RemoteFlagsFile, verifier: SignedUpdateVerifier,
                                     onWriteFailure: (Error) -> Void = { _ in }) throws -> RemoteFlagsDocument {
        let document = try RemoteFlagsRules.parse(token, verifier: verifier)
        _ = loadFloor(file: file, verifier: verifier)
        if let seen, seen > document.stamp { throw RemoteFlagsError.stale }
        var failure: Error?
        do { try file.writeMark(document.stamp) } catch { failure = error }
        do { try file.write(token) } catch { failure = failure ?? error }
        if let failure { onWriteFailure(failure) }
        seen = document.stamp
        return document
    }
}

/// Строгий разбор JSON подписанного документа: только объекты, массивы, строки и целые без знака и дроби. Повтор имени
/// в объекте, `true`/`false`/`null`, дробь, минус, экспонента, ведущий ноль, лишнее после значения — отказ.
/// (`JSONSerialization` молча берёт последнее из повторов, а `JWSObject` обновлений знает только скаляры.)
enum StrictJSON {
    indirect enum Value: Equatable, Sendable {
        case int(Int)
        case string(String)
        case array([Value])
        case object([String: Value])
    }

    private nonisolated static let maxDepth = 6

    nonisolated static func parse(_ data: Data) -> Value? {
        var parser = Parser(bytes: Array(data))
        guard let value = parser.value(depth: 0) else { return nil }
        parser.skipSpace()
        return parser.position == parser.bytes.count ? value : nil
    }

    private struct Parser {
        let bytes: [UInt8]
        var position = 0

        nonisolated init(bytes: [UInt8]) { self.bytes = bytes }

        nonisolated var next: UInt8? { position < bytes.count ? bytes[position] : nil }

        nonisolated mutating func skipSpace() {
            while let next, [9, 10, 13, 32].contains(next) { position += 1 }
        }

        nonisolated mutating func consume(_ byte: UInt8) -> Bool {
            skipSpace()
            guard next == byte else { return false }
            position += 1
            return true
        }

        nonisolated mutating func value(depth: Int) -> Value? {
            skipSpace()
            guard depth <= StrictJSON.maxDepth, let first = next else { return nil }
            switch first {
            case 34: return string().map(Value.string)
            case 123: return object(depth: depth)
            case 91: return array(depth: depth)
            case 48 ... 57: return integer()
            default: return nil
            }
        }

        nonisolated mutating func integer() -> Value? {
            let start = position
            while let next, (48 ... 57).contains(next) { position += 1 }
            let text = String(decoding: bytes[start ..< position], as: UTF8.self)
            // дробь и экспонента — не целое; ведущий ноль не бывает
            if let next, next == 46 || next == 101 || next == 69 { return nil }
            guard let number = Int(text), String(number) == text else { return nil }
            return .int(number)
        }

        nonisolated mutating func string() -> String? {
            guard consume(34) else { return nil }
            let start = position - 1
            while let next {
                position += 1
                if next == 92 {
                    if position < bytes.count { position += 1 }
                } else if next == 34 {
                    return try? JSONDecoder().decode(String.self, from: Data(bytes[start ..< position]))
                }
            }
            return nil
        }

        nonisolated mutating func array(depth: Int) -> Value? {
            guard consume(91) else { return nil }
            var items: [Value] = []
            if consume(93) { return .array(items) }
            repeat {
                guard let item = value(depth: depth + 1) else { return nil }
                items.append(item)
            } while consume(44)
            return consume(93) ? .array(items) : nil
        }

        nonisolated mutating func object(depth: Int) -> Value? {
            guard consume(123) else { return nil }
            var values: [String: Value] = [:]
            if consume(125) { return .object(values) }
            repeat {
                skipSpace()
                guard let name = string(), values[name] == nil, consume(58),
                      let item = value(depth: depth + 1) else { return nil }
                values[name] = item
            } while consume(44)
            return consume(125) ? .object(values) : nil
        }
    }
}

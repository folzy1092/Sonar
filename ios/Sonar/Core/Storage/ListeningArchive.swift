import Foundation

/// Владелец отделяет файлы и курсоры. Отметка входа отличает и повторный вход в ту же
/// область, и возврат к тому же адресу API, пока старый запрос ещё в пути.
struct ListeningSession: Equatable, Sendable {
    let owner: ListeningOwner
    let stamp: AccountStore.SessionStamp

    @MainActor static var current: Self {
        Self(owner: .current, stamp: AccountStore.shared.sessionStamp)
    }
}

/// Один раздел на подтверждённую пару «адрес API, аккаунт». Старые history.json и plays.json
/// не содержат владельца, поэтому не принадлежат ни первому вошедшему, ни гостю.
enum ListeningOwner: Equatable, Sendable {
    case guest
    case account(String)
    case unverified

    static var root: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        return base.appendingPathComponent("Sonar", isDirectory: true)
    }

    var historyFiles: [URL] {
        guard let folder = directory(in: Self.root) else { return [] }
        return ["history.json", "plays.json"].map { folder.appendingPathComponent($0) }
    }

    var accountKey: String? {
        guard case let .account(key) = self, key.utf8.count == 64,
              key.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }) else { return nil }
        return key
    }

    func directory(in root: URL) -> URL? {
        let base = root.appendingPathComponent("listening", isDirectory: true)
        if self == .guest { return base.appendingPathComponent("guest", isDirectory: true) }
        return accountKey.map { base.appendingPathComponent($0, isDirectory: true) }
    }

    @MainActor static var current: Self {
        let account = AccountStore.shared
        switch account.smartPlaylistScope {
        case let .account(key): return .account(key)
        case .device:
            // Сессия без загруженного профиля — не гость.
            return account.user == nil && account.vault.token == nil ? .guest : .unverified
        }
    }
}

/// Долгоживущие экраны и подборки удерживают сами PlayHistory и PlayLog. При каждом
/// обращении проверяем область, в памяти держим данные только одной. На главном потоке
/// между проверкой, изменением и записью нет await.
@MainActor
final class ListeningArchive<Snapshot: AnyObject & Codable> {
    private let path: @MainActor () -> URL?
    private let decoder: JSONDecoder
    private let empty: () -> Snapshot
    private var file: URL?
    private var cached: Snapshot?
    // Точная копия последнего успешно прочитанного/записанного снимка. Никакого
    // второго формата на диске: старый клиент видит тот же JSON после каждого события.
    private var serialized: Data?
    private(set) var generation = 0
    private(set) var existed = false

    /// Явный file — локальное хранилище теста, либо имя внутри области при указанном owner.
    init(file: URL?, name: String, owner: (@MainActor () -> ListeningOwner)?,
         decoder: JSONDecoder = JSONDecoder(), empty: @escaping () -> Snapshot) {
        let source = file ?? ListeningOwner.root.appendingPathComponent(name)
        if file != nil && owner == nil {
            path = { source }
        } else {
            path = {
                let active = owner?() ?? ListeningOwner.current
                return active.directory(in: source.deletingLastPathComponent())?.appendingPathComponent(source.lastPathComponent)
            }
        }
        self.decoder = decoder
        self.empty = empty
    }

    var snapshot: Snapshot? {
        let next = path()
        guard next != file else { return cached }
        generation &+= 1
        file = next
        cached = nil
        serialized = nil
        existed = false
        guard let next else { return nil }
        do {
            let data = try Data(contentsOf: next)
            cached = try decoder.decode(Snapshot.self, from: data)
            serialized = data
            existed = true
        } catch CocoaError.fileReadNoSuchFile {
            cached = empty()
        } catch {
            // Ошибка чтения или неполный JSON — не перезаписываем единственную копию.
            existed = true
        }
        return cached
    }

    @discardableResult
    func save(_ value: Snapshot, encoder: JSONEncoder) -> Bool {
        guard value === cached, let file, file == path() else { return false }
        guard let data = try? encoder.encode(value) else { serialized = nil; return false }
        return write(data, to: file)
    }

    /// На смене трека меняется ровно одна строка в известном снимке. Кодируем только её,
    /// но записываем один полный атомарный JSON, как раньше. При несоответствии — обычное сохранение.
    @discardableResult
    func replaceElement<Element: Encodable>(_ value: Snapshot, array: String, count: Int, index: Int,
                                            element: Element, fields: [String], encoder: JSONEncoder) -> Bool {
        guard value === cached, let file, file == path() else { return false }
        guard let serialized, let element = try? encoder.encode(element),
              let data = ListeningJSON.replace(serialized, array: array, count: count, index: index, element: element, fields: fields)
        else { return save(value, encoder: encoder) }
        return write(data, to: file)
    }

    /// Сигнал исхода добавляется в конец, старые записи уходят с начала. Срез
    /// проверен вызывающим кодом; если менялось что-то ещё, используется save.
    @discardableResult
    func appendElement<Element: Encodable>(_ value: Snapshot, array: String, count: Int, drop: Int,
                                           element: Element, encoder: JSONEncoder) -> Bool {
        guard value === cached, let file, file == path() else { return false }
        guard let serialized, let element = try? encoder.encode(element),
              let data = ListeningJSON.append(serialized, array: array, count: count, drop: drop, element: element)
        else { return save(value, encoder: encoder) }
        return write(data, to: file)
    }

    private func write(_ data: Data, to file: URL) -> Bool {
        do {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: file, options: .atomic)
            existed = true
            serialized = data
            return true
        } catch {
            // Снимок в памяти мог уже измениться, поэтому следующий раз нельзя
            // дописывать к прежним байтам: восстанавливаем обычным полным сохранением.
            serialized = nil
            return false
        }
    }

    var bytes: Int64 {
        guard let file = path() else { return 0 }
        return ((try? FileManager.default.attributesOfItem(atPath: file.path))?[.size] as? NSNumber)?.int64Value ?? 0
    }
}

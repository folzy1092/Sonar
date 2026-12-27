import Foundation

// Проверка обновлений — порт ShadowUpdateCheck. Объявляет сборку человек: с 2026-11-26 — в админке сайта
// (`GET /api/updates/ios/<dev|beta|release>.json`, API.md §8, 404 — в канале ничего нет). Других источников нет:
// GitHub только хранит файлы. CI кладёт сборки только в dev, в бету и всем выпускает владелец.
//
// Какие каналы доступны, решает сервер: `build_channels` в ответе /me — от старшего к младшему, ровно один из вариантов
// ["dev","beta","release"] | ["beta","release"] | ["release"]. Клиент берёт выбранный в настройках канал и, как сервер,
// понижает его до самого высокого разрешённого. Релиз доступен всем всегда.
// Правило каналов — менять в обоих местах: ПК windows/src/lib/beta.ts, iPhone Update/UpdateManifest.swift (UpdateFeed).
//
// Формат ответа (тот же, что у `updates/ios-update.json`, из которого сервер читает бету):
// {
//   "enabled": true,          // false — ничего не предлагать
//   "build": 123,             // объявленный CFBundleVersion
//   "version": "0.1.0",       // Г.О.Ф, показывается рядом со сборкой
//   "minimum_build": 0,       // установлено ниже — обновление «обязательное»
//   "title": "…", "notes": "…",
//   "ipa_url": "https://…",   // по умолчанию releases/download/ios-build-<build>/Sonar.ipa
//   "url": "https://…"        // страница релиза
// }
//
// Только Foundation — проверяется тестами без симулятора.
enum UpdateFeed {
    /// Каналы от старшего к младшему.
    static let channelOrder = ["dev", "beta", "release"]

    /// Каналы, доступные аккаунту (dev → beta → release, без повторов). Нет поля, пусто, мусор — только релиз.
    static func allowedChannels(_ raw: [String]?) -> [String] {
        let known = channelOrder.filter { raw?.contains($0) ?? false }
        return known.isEmpty ? ["release"] : known
    }

    /// Канал запроса: выбранный в настройках ("stable" → release, "beta", "dev", другое → release), но не выше доступного.
    static func channel(setting: String, allowed: [String]) -> String {
        let wanted = setting == "dev" ? "dev" : setting == "beta" ? "beta" : "release"
        let wantedRank = channelOrder.firstIndex(of: wanted) ?? channelOrder.count - 1
        // первый из доступных, что не выше выбранного (доступные идут от старшего к младшему)
        return allowedChannels(allowed).first { (channelOrder.firstIndex(of: $0) ?? 0) >= wantedRank } ?? "release"
    }

    /// Переключатель канала в настройках — только тем, у кого есть из чего выбирать.
    static func showsPicker(allowed: [String]) -> Bool {
        allowedChannels(allowed).count > 1
    }

    /// Значение настройки `update.channel` для канала.
    static func setting(forChannel channel: String) -> String {
        channel == "release" ? "stable" : channel
    }

    /// Откуда брать обновление (docs/UPDATE_CHANNELS.md): `dev` — выбранная владельцем сборка с сервера Sonar; бета — сервер
    /// после проверки доступа; остальное — релиз с сервера. Выбранный dev без права dev — бета, если она доступна.
    static func route(setting: String, allowed: [String]) -> UpdateRoute {
        let allowed = allowedChannels(allowed)
        switch setting {
        case "dev" where allowed.contains("dev"): return .selected
        case "dev", "beta": return allowed.contains("beta") || setting == "beta" ? .beta : .release
        default: return .release
        }
    }

    /// Подпись под выбором канала в настройках: откуда придёт обновление (ключ для `t()`).
    static func sourceLine(channel: String) -> String {
        switch channel {
        case "dev": "Сборка, выбранная владельцем на сервере Sonar"
        case "beta": "Бета-сборки владельца, нужен доступ и сервер Sonar"
        default: "Релиз с сервера Sonar"
        }
    }

    /// Доступ к бете по свежему /me: право есть, права нет или сервер не ответил (тогда — честная ошибка,
    /// без тихого перехода на релиз).
    static func betaAccess(channels: [String]?, serverReachable: Bool) -> UpdateBetaAccess {
        guard serverReachable else { return .serverDown }
        return allowedChannels(channels).contains("beta") ? .allowed : .denied
    }

    static let repo = "https://github.com/folzy1092/Sonar"
    static let changelogURL = URL(string: "https://raw.githubusercontent.com/folzy1092/Sonar/main/updates/changelog.json")!
    static let releasesPageURL = URL(string: "\(repo)/releases")!
    /// Постоянная ссылка на свежую сборку из main (релиз `ios-latest`).
    static let latestIPAURL = URL(string: "\(repo)/releases/download/ios-latest/Sonar.ipa")!
    static let tagPrefix = "ios-build-"
    static let server = "https://try-sonar.ru"

    static let capabilitiesURL = URL(string: "\(server)/api/updates/capabilities")!

    // Не отправляем сессию другого сервера даже по штатному адресу Sonar.
    static func reviewedScope(base: URL?, account: String?, hasSession: Bool) -> String? {
        guard hasSession, let account, !account.isEmpty, let base,
              let parts = URLComponents(url: base, resolvingAgainstBaseURL: false),
              parts.scheme?.lowercased() == "https", parts.host?.lowercased() == "try-sonar.ru",
              (parts.port ?? 443) == 443, parts.user == nil, parts.password == nil,
              parts.query == nil, parts.fragment == nil, ["/api", "/api/"].contains(parts.percentEncodedPath)
        else { return nil }
        return account
    }

    static func optedInAccount(_ optIn: String?, current scope: String?) -> String? {
        guard let scope, optIn == scope else { return nil }
        return scope
    }

    static func acceptsSourceMode(channel: String, reviewed: Bool, pinned: Bool) -> Bool {
        reviewed ? channel == "beta" && !pinned : channel != "dev" || pinned
    }

    static func capability(_ data: Data, status: Int) -> UpdateBetaAccess {
        struct Capabilities: Decodable { let reviewed_beta: Bool }
        if status == 401 || status == 403 { return .denied }
        guard status == 200, data.count <= 4096,
              let item = try? JSONDecoder().decode(Capabilities.self, from: data) else { return .serverDown }
        return item.reviewed_beta ? .allowed : .denied
    }

    /// Не запрашивать с устаревшей сессией и не принимать ответ после смены аккаунта/ухода в офлайн.
    @MainActor static func loadReviewedCapability(isCurrent: () -> Bool,
        fetch: () async -> (Data, Int)?) async -> UpdateBetaAccess {
        guard isCurrent(), let reply = await fetch(), isCurrent() else { return .serverDown }
        return capability(reply.0, status: reply.1)
    }

    /// Объявленная в админке сборка канала: dev / beta / release, любое другое значение → release.
    static func serverURL(channel: String, lang: String, installed: Int? = nil) -> URL {
        let name = channelOrder.contains(channel) ? channel : "release"
        var components = URLComponents(string: "\(server)/api/updates/ios/\(name).json")!
        components.queryItems = [URLQueryItem(name: "lang", value: lang)]
        if let installed { components.queryItems?.append(URLQueryItem(name: "installed", value: String(installed))) }
        return components.url!
    }

    static func signedURL(channel: String, lang: String, installed: Int, reviewed: Bool = false) -> URL {
        var components = URLComponents(url: serverURL(channel: channel, lang: lang, installed: installed),
                                       resolvingAgainstBaseURL: false)!
        components.path = components.path.replacingOccurrences(of: "/updates/ios/", with: channel == "dev" ? "/updates/selected/ios/" : reviewed && channel == "beta" ? "/updates/reviewed/ios/" : "/updates/signed/ios/")
        return components.url!
    }

    /// CI кладёт IPA в каждый релиз под этим именем.
    static func ipaURL(build: Int) -> URL {
        URL(string: "\(repo)/releases/download/\(tagPrefix)\(build)/Sonar.ipa")!
    }

    static func pageURL(build: Int) -> URL {
        URL(string: "\(repo)/releases/tag/\(tagPrefix)\(build)")!
    }
}

/// Путь проверки обновления: выбранная владельцем сборка, бета или релиз.
enum UpdateRoute: Equatable, Sendable {
    case selected, beta, release
}

/// Итог проверки права на бету перед каждой проверкой беты.
enum UpdateBetaAccess: Equatable, Sendable {
    case allowed, denied, serverDown

    static let deniedMessage = "Бета недоступна для этого аккаунта"
    static let serverDownMessage = "Не удалось проверить доступ к бете. Попробуй позже."
}

struct UpdateManifest: Equatable, Sendable {
    var enabled: Bool
    var build: Int
    var version: String?
    var title: String?
    var notes: String
    var pageURL: URL
    var downloadURL: URL?
    var minimumBuild: Int
    var publishedAt: Int?
    var installedAt: Int?
    var pinned = false
    var hasRangeNotes = false

    /// Выключенный манифест разбирается тоже (enabled = false), без сборки — «ничего не объявлено».
    static func parse(_ data: Data) -> UpdateManifest? {
        guard let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return nil
        }
        let enabled = (object["enabled"] as? Bool) ?? true
        let minimumBuild = max(0, (object["minimum_build"] as? Int) ?? 0)
        let build = (object["build"] as? Int) ?? 0
        guard build > 0 else {
            return enabled ? nil : UpdateManifest(
                enabled: false, build: 0, version: nil, title: nil, notes: "",
                pageURL: UpdateFeed.releasesPageURL, downloadURL: nil, minimumBuild: minimumBuild
            )
        }
        return UpdateManifest(
            enabled: enabled,
            build: build,
            version: nonEmpty(object["version"]),
            title: nonEmpty(object["title"]),
            notes: nonEmpty(object["notes"]) ?? "",
            pageURL: httpsURL(object["url"]) ?? UpdateFeed.pageURL(build: build),
            downloadURL: httpsURL(object["ipa_url"]) ?? UpdateFeed.ipaURL(build: build),
            minimumBuild: minimumBuild,
            publishedAt: object["published_at"] as? Int,
            installedAt: object["installed_at"] as? Int,
            pinned: object["pinned"] as? Bool ?? false,
            hasRangeNotes: object["notes_scope"] as? String == "installed_range"
        )
    }
}

/// Запись `updates/changelog.json` — общий файл с Windows: массив записей, новые сверху. Сборкам iPhone
/// нужны `platform: "ios"` и `build`; `new` / `fixed` / `removed` — типизированные пункты,
/// `changes` — просто список.
struct ChangelogEntry: Equatable, Sendable, Identifiable {
    var build: Int
    var date: String
    var version: String?
    var title: String?
    var items: [String]
    var newItems: [String] = []
    var fixedItems: [String] = []
    var removedItems: [String] = []
    var ipaURL: URL?

    var id: Int { build }

    /// Записи для iPhone (или общие, без platform) с номером сборки, новые сверху.
    /// Понимает и формат Shadow: `{"entries": [{"build", "date", "items"}]}`.
    static func parse(_ data: Data) -> [ChangelogEntry] {
        guard let root = try? JSONSerialization.jsonObject(with: data) else { return [] }
        let list: [[String: Any]]
        if let array = root as? [[String: Any]] {
            list = array
        } else if let object = root as? [String: Any], let entries = object["entries"] as? [[String: Any]] {
            list = entries
        } else {
            return []
        }
        var result: [ChangelogEntry] = []
        for entry in list {
            if let platform = entry["platform"] as? String, platform != "ios" { continue }
            guard let build = entry["build"] as? Int, build > 0 else { continue }
            let items = strings(entry["changes"]) + strings(entry["items"])
            let newItems = strings(entry["new"])
            let fixedItems = strings(entry["fixed"])
            let removedItems = strings(entry["removed"])
            if items.isEmpty, newItems.isEmpty, fixedItems.isEmpty, removedItems.isEmpty { continue }
            result.append(ChangelogEntry(
                build: build,
                date: (entry["date"] as? String) ?? "",
                version: nonEmpty(entry["version"]),
                title: nonEmpty(entry["title"]),
                items: items,
                newItems: newItems,
                fixedItems: fixedItems,
                removedItems: removedItems,
                ipaURL: httpsURL(entry["ipa_url"])
            ))
        }
        return result.sorted { $0.build > $1.build }
    }

    /// Ответ сервера `GET /api/updates/ios/history` (API.md §8) → записи, новые сверху. `sections` сервера идут в свои
    /// поля: `added` → `newItems`, `changed` → `items`, `fixed` → `fixedItems`, `removed` → `removedItems`; их нет
    /// (список коммитов CI) — `notes` разбираются `WhatsNew.noteLines`: без инструкции установки, по типу коммита.
    /// Менять в обоих местах: ПК `update-core.ts` (`parseServerHistory`), общий пример —
    /// `windows/src/lib/update-history.fixture.json`. Ответ не тот или записей нет — nil: дальше запасной путь через GitHub.
    static func parseServerHistory(_ data: Data) -> [ChangelogEntry]? {
        guard let root = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let list = root["items"] as? [Any] else { return nil }
        let day = DateFormatter()
        day.locale = Locale(identifier: "en_US_POSIX")
        day.timeZone = TimeZone(identifier: "UTC")
        day.dateFormat = "yyyy-MM-dd"
        var result: [ChangelogEntry] = []
        for case let entry as [String: Any] in list {
            guard let build = entry["build"] as? Int, build > 0 else { continue }
            let given = entry["sections"] as? [String: Any] ?? [:]
            var added = strings(given["added"]), fixed = strings(given["fixed"])
            var changed = strings(given["changed"])
            var removed = strings(given["removed"])
            if added.isEmpty, changed.isEmpty, fixed.isEmpty, removed.isEmpty {
                let parsed = WhatsNew.noteLines((entry["notes"] as? String) ?? "")
                added = parsed.added
                changed = parsed.changed
                fixed = parsed.fixed
                removed = parsed.removed
            }
            if added.isEmpty, changed.isEmpty, fixed.isEmpty, removed.isEmpty { continue }
            let date = (entry["published_at"] as? Double).map { day.string(from: Date(timeIntervalSince1970: $0 / 1000)) } ?? ""
            result.append(ChangelogEntry(
                build: build, date: date, version: nonEmpty(entry["version"]),
                items: changed, newItems: added, fixedItems: fixed, removedItems: removed
            ))
        }
        return result.isEmpty && root["notes_scope"] as? String != "steps" ? nil : result.sorted { $0.date > $1.date }
    }

    /// Пункты для экрана: типизированные с метками, остальные — как есть.
    var lines: [(label: String?, text: String)] {
        var out: [(label: String?, text: String)] = []
        for text in newItems { out.append((label: "НОВОЕ", text: text)) }
        for text in fixedItems { out.append((label: "ИСПРАВЛЕНО", text: text)) }
        for text in items { out.append((label: nil, text: text)) }
        for text in removedItems { out.append((label: "УДАЛЕНО", text: text)) }
        return out
    }

    /// Пункты записи группами для экрана, в порядке показа: Добавлено, Исправлено, Изменено, Удалено; пустые — нет.
    /// Пункты без раздела (`items`) — «Изменено».
    var groups: [MergedChanges] {
        ChangeKind.displayOrder.compactMap { kind in
            let list: [String]
            switch kind {
            case .added: list = newItems
            case .fixed: list = fixedItems
            case .changed: list = items
            case .removed: list = removedItems
            }
            return list.isEmpty ? nil : MergedChanges(kind: kind, items: list)
        }
    }

    /// Новее установленной и не новее объявленной. Сборка неизвестна (переподписанная IPA без числа в
    /// CFBundleVersion) — только объявленная запись, не вся история. Не больше 20.
    static func changes(installedBuild: Int?, announcedBuild: Int, entries: [ChangelogEntry]) -> [ChangelogEntry] {
        let picked: [ChangelogEntry]
        if let installedBuild, let start = entries.firstIndex(where: { $0.build == announcedBuild }),
           let end = entries.firstIndex(where: { $0.build == installedBuild }), start < end,
           !entries[start].date.isEmpty {
            return Array(entries[start..<end].prefix(20))
        }
        if let installedBuild {
            picked = entries.filter { $0.build <= announcedBuild && $0.build > installedBuild }
        } else {
            picked = entries.filter { $0.build == announcedBuild }
        }
        return Array(picked.sorted { $0.build > $1.build }.prefix(20))
    }

    /// "16 ноября 2026" из "2026-11-16"; не разобралось — строка как есть.
    static func dateText(_ date: String) -> String {
        let parts = date.split(separator: "-").compactMap { Int($0) }
        guard parts.count == 3, (1...12).contains(parts[1]) else { return date }
        let months = ["января", "февраля", "марта", "апреля", "мая", "июня", "июля", "августа",
                      "сентября", "октября", "ноября", "декабря"]
        return "\(parts[2]) \(months[parts[1] - 1]) \(parts[0])"
    }
}

// MARK: «Что нового» накопительно
// Менять в обоих местах: ПК `windows/src/lib/update-core.ts` (`mergeChanges`, `sectionKind`). Общий пример для обоих
// тестов — `windows/src/lib/update-changes.fixture.json`, тест здесь — `WhatsNewTests.swift`.

/// Раздел заметок одной версии: `name` — как назван в источнике («Новое», «Фиксы», «features» …).
struct ChangeSection: Equatable, Sendable {
    var name: String
    var items: [String]
}

/// Заметки одной версии.
struct ReleaseChanges: Equatable, Sendable {
    var version: String
    var sections: [ChangeSection]
}

/// Четыре раздела экрана обновления. Порядок `allCases` (Добавлено → Изменено → Исправлено → Удалено) — порядок слияния,
/// общий с ПК; на экране — `displayOrder`.
enum ChangeKind: String, CaseIterable, Sendable {
    case added, changed, fixed, removed

    /// Порядок показа на экране (решение владельца 2026-12-12): Добавлено, Исправлено, Изменено, Удалено.
    static let displayOrder: [ChangeKind] = [.added, .fixed, .changed, .removed]
}

/// Объединённый раздел «Что нового».
struct MergedChanges: Equatable, Sendable {
    var kind: ChangeKind
    var items: [String]
}

enum WhatsNew {
    private static let addedNames: Set<String> = ["добавлено", "добавлен", "новое", "новые функции", "новинки", "added", "new", "feature", "features", "feat"]
    private static let fixedNames: Set<String> = ["исправлено", "исправления", "исправление", "исправлены", "фиксы", "фикс", "баги", "fixed", "fixes", "fix", "bugfix", "bugfixes"]

    private static let removedNames: Set<String> = ["удалено", "удалены", "удалённое", "убрано", "убраны", "убрали", "removed", "remove", "removals", "deleted"]
    private static let changedNames: Set<String> = ["изменено", "изменения", "изменение", "изменены", "changed", "changes", "change"]

    /// Раздел по названию, если оно известно; незнакомое — nil (так отличают заголовок раздела от обычной строки).
    /// Менять в обоих местах: ПК `update-core.ts` (`knownSection`).
    nonisolated static func knownSection(_ name: String) -> ChangeKind? {
        var key = name.trimmingCharacters(in: .whitespacesAndNewlines)
        while let last = key.last, last == ":" || last == "." { key.removeLast() }
        key = key.lowercased()
        if addedNames.contains(key) { return .added }
        if fixedNames.contains(key) { return .fixed }
        if removedNames.contains(key) { return .removed }
        if changedNames.contains(key) { return .changed }
        return nil
    }

    /// Название раздела → один из четырёх; всё незнакомое — «Изменено».
    nonisolated static func kind(of name: String) -> ChangeKind {
        knownSection(name) ?? .changed
    }

    /// Сравнение версий «1.2.3» (Г.О.Ф): < 0 — a старше, 0 — равны, > 0 — a новее.
    nonisolated static func compareVersions(_ a: String, _ b: String) -> Int {
        func parts(_ version: String) -> [Int] {
            let bare = version.hasPrefix("v") ? String(version.dropFirst()) : version
            return bare.split(omittingEmptySubsequences: false, whereSeparator: { $0 == "." || $0 == "-" })
                .map { part in Int(part.prefix(while: { char in ("0" ... "9").contains(char) })) ?? 0 }
        }
        let x = parts(a), y = parts(b)
        for i in 0 ..< max(x.count, y.count, 3) {
            let d = (i < x.count ? x[i] : 0) - (i < y.count ? y[i] : 0)
            if d != 0 { return d }
        }
        return 0
    }

    /// Все версии строго новее `installed` и не новее `target` (нет границы — не режем), пункты по разделам
    /// Добавлено → Изменено → Исправлено → Удалено, от новой версии к старой, одинаковые пункты (без учёта регистра и лишних
    /// пробелов) — один раз, пустые разделы не возвращаются. `entries` — от новой версии к старой.
    nonisolated static func merge(_ entries: [ReleaseChanges], installed: String?, target: String?) -> [MergedChanges] {
        var buckets: [ChangeKind: [String]] = [:]
        var seen: [ChangeKind: Set<String>] = [:]
        for entry in entries {
            if let installed, !installed.isEmpty, compareVersions(entry.version, installed) <= 0 { continue }
            if let target, !target.isEmpty, compareVersions(entry.version, target) > 0 { continue }
            for section in entry.sections {
                let bucket = WhatsNew.kind(of: section.name)
                for raw in section.items {
                    let item = raw.trimmingCharacters(in: .whitespacesAndNewlines)
                    let key = item.split(whereSeparator: \.isWhitespace).joined(separator: " ").lowercased()
                    if item.isEmpty || seen[bucket, default: []].contains(key) { continue }
                    seen[bucket, default: []].insert(key)
                    buckets[bucket, default: []].append(item)
                }
            }
        }
        return ChangeKind.allCases.compactMap { bucket in
            guard let items = buckets[bucket], !items.isEmpty else { return nil }
            return MergedChanges(kind: bucket, items: items)
        }
    }

    /// Типы коммитов CI без пользы для человека: такие пункты не показываем (как `beta_lines` на сервере).
    private static let serviceTypes: Set<String> = ["updates", "docs", "test", "tests", "chore", "ci", "build", "style", "refactor"]

    /// Заметки сборки (`notes` ответа сервера) по разделам. Есть строки списка («- …», «• …», «1. …») — берутся только они
    /// (остальное — «Sonar 0.4.0 (1197) для iPhone. Ставится через ESign…», инструкция живёт на сайте); нет — все строки,
    /// кроме строк про установку. Строка без маркера, которую узнаёт `knownSection` («Добавлено:», «Удалено», «Изменено»),
    /// — заголовок: следующие пункты идут в этот раздел, и он сильнее типа коммита. Без заголовка у пункта срезается тип
    /// коммита: `feat` → Добавлено, `fix` → Исправлено, остальное — Изменено; служебные (docs, test, ci, chore …,
    /// `[skip ci]`, слияния) выкидываются. Пункт без типа — Изменено как есть.
    /// Менять в обоих местах: ПК `update-core.ts` (`noteItems`, `releaseChanges`).
    nonisolated static func noteLines(_ notes: String) -> NoteLines {
        let bullet = #"^\s*(?:[-*•]|\d+[.)])\s*"#
        func isListed(_ line: String) -> Bool { line.range(of: bullet, options: .regularExpression) != nil }
        let all = notes.split(whereSeparator: \.isNewline)
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
        let hasList = all.contains(where: isListed)
        var out = NoteLines()
        var section: ChangeKind?
        for line in all {
            if !isListed(line) {
                if let head = knownSection(line) {
                    section = head
                    continue
                }
                if hasList || isInstallLine(line) { continue }
            }
            var text = line.replacingOccurrences(of: bullet, with: "", options: .regularExpression)
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if text.isEmpty { continue }
            var kind: ChangeKind = .changed
            if let range = text.range(of: #"^(?:feat|fix|perf|revert|updates|docs|tests?|chore|ci|build|style|refactor)(?:\([^)]*\))?!?:\s*"#,
                                      options: [.regularExpression, .caseInsensitive]) {
                let commitType = String(text[range].prefix { $0.isLetter }).lowercased()
                if serviceTypes.contains(commitType) { continue }
                kind = commitType == "feat" ? .added : commitType == "fix" ? .fixed : .changed
                text = String(text[range.upperBound...]).trimmingCharacters(in: .whitespacesAndNewlines)
                // заглавная — только у обычного слова: «iPhone …» не превращать в «IPhone …»
                if let first = text.first, first.isLowercase, !(text.count > 1 && text[text.index(after: text.startIndex)].isUppercase) {
                    text = String(first).uppercased() + String(text.dropFirst())
                }
            }
            let low = text.lowercased()
            if text.isEmpty || low.contains("[skip ci]") || low.hasPrefix("merge ") { continue }
            switch section ?? kind {
            case .added: out.added.append(text)
            case .fixed: out.fixed.append(text)
            case .removed: out.removed.append(text)
            case .changed: out.changed.append(text)
            }
        }
        return out
    }

    /// Строка про установку сборки («Ставится через ESign / Feather…», «дальше Sonar обновляется сам (Профиль → Автообновление)»).
    private nonisolated static func isInstallLine(_ line: String) -> Bool {
        let low = line.lowercased()
        return ["esign", "feather", "ставится через", "обновляется сам"].contains { low.contains($0) }
    }
}

/// Пункты заметок сборки, разобранные из текста `notes`: четыре раздела («Удалено» — только под заголовком в тексте).
struct NoteLines: Equatable, Sendable {
    var added: [String] = []
    var changed: [String] = []
    var fixed: [String] = []
    var removed: [String] = []

    var isEmpty: Bool { added.isEmpty && changed.isEmpty && fixed.isEmpty && removed.isEmpty }
}

extension ChangelogEntry {
    /// Пункты записи по разделам: `new` → Добавлено, `fixed` → Исправлено, `removed` → Удалено, остальное → Изменено.
    var releaseChanges: ReleaseChanges {
        ReleaseChanges(version: version ?? "", sections: [
            ChangeSection(name: "added", items: newItems),
            ChangeSection(name: "changed", items: items),
            ChangeSection(name: "fixed", items: fixedItems),
            ChangeSection(name: "removed", items: removedItems),
        ])
    }
}

/// Объявленная сборка, которую можно поставить.
struct UpdateRelease: Equatable, Sendable {
    var build: Int
    var version: String?
    var title: String?
    var pageURL: URL
    var notes: String
    var downloadURL: URL?
    /// Установленная сборка ниже `minimum_build`.
    var isRequired = false
    /// Изменения всех сборок новее установленной, новые сверху.
    var changelog: [ChangelogEntry] = []
    var signed: VerifiedSignedUpdate?
    /// Сборка «Только мне» с GitHub: ставится по размеру и SHA-256 из GitHub (и подписи CI, если ключи вшиты).
    var github: GitHubBuild? = nil
    /// Канал, из которого пришла сборка: dev / beta / release (бета без доступа проверяется как релиз).
    var channel = "release"
    /// Личный opt-in на этом устройстве, отдельно от подписанного канала beta и права тестера.
    var reviewedAccountID: String? = nil
    var hasRangeNotes = false

    /// «Что нового» с установленной сборки до этой: изменения всех пропущенных сборок слиты в три раздела. Записи
    /// объявленной сборки в истории нет (сборка ещё не попала в changelog.json) — вместо неё её заметки с сервера.
    /// Ничего нет — пусто, и блока на экране нет.
    var whatsNew: [MergedChanges] {
        var records = changelog.map(\.releaseChanges)
        let lines = WhatsNew.noteLines(notes)
        if !lines.isEmpty, !changelog.contains(where: { $0.build == build }) {
            records.insert(ReleaseChanges(version: version ?? "", sections: [
                ChangeSection(name: "added", items: lines.added),
                ChangeSection(name: "changes", items: lines.changed),
                ChangeSection(name: "fixed", items: lines.fixed),
                ChangeSection(name: "removed", items: lines.removed),
            ]), at: 0)
        }
        return WhatsNew.merge(records, installed: nil, target: nil)
    }

    /// "0.1.1 (15)" или "сборка 15".
    var label: String {
        if let version { return "\(version) (\(build))" }
        return "сборка \(build)"
    }
}

enum UpdateStatus: Equatable, Sendable {
    /// nil — ничего не объявлено (манифест выключен).
    case upToDate(UpdateRelease?)
    case available(UpdateRelease)
    case failed(String)

    static func from(manifest: UpdateManifest, installedBuild: Int?) -> UpdateStatus {
        guard manifest.enabled else { return .upToDate(nil) }
        let release = UpdateRelease(
            build: manifest.build,
            version: manifest.version,
            title: manifest.title,
            pageURL: manifest.pageURL,
            notes: manifest.notes,
            downloadURL: manifest.downloadURL,
            isRequired: !manifest.pinned && (installedBuild.map { $0 < manifest.minimumBuild } ?? false),
            hasRangeNotes: manifest.hasRangeNotes
        )
        if release.build == installedBuild { return .upToDate(release) }
        if manifest.pinned { return .available(release) }
        let stamp = Bundle.main.object(forInfoDictionaryKey: "SonarReleaseAt") as? String
        guard let own = manifest.installedAt ?? stamp.flatMap({ Int($0) }).map({ $0 * 1000 }),
              let published = manifest.publishedAt, published > own else { return .upToDate(release) }
        return .available(release)
    }
}

/// «4 новые функции · 4 исправления · 3 выпуска» — шапка экрана «Обновление».
struct UpdateCounts: Equatable {
    var newCount = 0
    var fixedCount = 0
    var otherCount = 0
    var releases = 1

    init(_ release: UpdateRelease) {
        for entry in release.changelog {
            otherCount += entry.removedItems.count  // отдельного счётчика «удалено» нет — идёт в «изменения»
            if entry.newItems.isEmpty, entry.fixedItems.isEmpty {
                otherCount += entry.items.count
            } else {
                newCount += entry.newItems.count
                fixedCount += entry.fixedItems.count
            }
        }
        releases = max(1, release.changelog.count)
    }

    var text: String {
        var parts: [String] = []
        if newCount > 0 { parts.append("\(newCount) " + ruPlural(newCount, "новая функция", "новые функции", "новых функций")) }
        if fixedCount > 0 { parts.append("\(fixedCount) " + ruPlural(fixedCount, "исправление", "исправления", "исправлений")) }
        if otherCount > 0 { parts.append("\(otherCount) " + ruPlural(otherCount, "изменение", "изменения", "изменений")) }
        parts.append("\(releases) " + ruPlural(releases, "выпуск", "выпуска", "выпусков"))
        return parts.joined(separator: " · ")
    }
}

/// Русское множественное: 1 трек, 2 трека, 5 треков (как `tn` в Windows-клиенте).
func ruPlural(_ n: Int, _ one: String, _ few: String, _ many: String) -> String {
    let mod10 = abs(n) % 10
    let mod100 = abs(n) % 100
    if mod10 == 1, mod100 != 11 { return one }
    if (2...4).contains(mod10), !(12...14).contains(mod100) { return few }
    return many
}

private func nonEmpty(_ value: Any?) -> String? {
    guard let string = value as? String else { return nil }
    let trimmed = string.trimmingCharacters(in: .whitespacesAndNewlines)
    return trimmed.isEmpty ? nil : trimmed
}

private func httpsURL(_ value: Any?) -> URL? {
    guard let string = value as? String, let url = URL(string: string), url.scheme == "https" else { return nil }
    return url
}

/// `"new": [{"text": "…"}]` или `["…"]`.
private func strings(_ value: Any?) -> [String] {
    guard let array = value as? [Any] else { return [] }
    return array.compactMap { element in
        let text = (element as? String) ?? ((element as? [String: Any])?["text"] as? String)
        let trimmed = text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return trimmed.isEmpty ? nil : trimmed
    }
}

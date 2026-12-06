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

    static let repo = "https://github.com/folzy1092/Sonar"
    static let changelogURL = URL(string: "https://raw.githubusercontent.com/folzy1092/Sonar/main/updates/changelog.json")!
    static let releasesPageURL = URL(string: "\(repo)/releases")!
    /// Постоянная ссылка на свежую сборку из main (релиз `ios-latest`).
    static let latestIPAURL = URL(string: "\(repo)/releases/download/ios-latest/Sonar.ipa")!
    static let tagPrefix = "ios-build-"
    static let server = "https://try-sonar.ru"

    /// Объявленная в админке сборка канала: dev / beta / release, любое другое значение → release.
    static func serverURL(channel: String, lang: String) -> URL {
        let name = channelOrder.contains(channel) ? channel : "release"
        var components = URLComponents(string: "\(server)/api/updates/ios/\(name).json")!
        components.queryItems = [URLQueryItem(name: "lang", value: lang)]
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

struct UpdateManifest: Equatable, Sendable {
    var enabled: Bool
    var build: Int
    var version: String?
    var title: String?
    var notes: String
    var pageURL: URL
    var downloadURL: URL?
    var minimumBuild: Int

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
            minimumBuild: minimumBuild
        )
    }
}

/// Запись `updates/changelog.json` — общий файл с Windows: массив записей, новые сверху. Сборкам iPhone
/// нужны `platform: "ios"` и `build`; `new` / `fixed` — типизированные пункты (метки НОВОЕ / ИСПРАВЛЕНО),
/// `changes` — просто список.
struct ChangelogEntry: Equatable, Sendable, Identifiable {
    var build: Int
    var date: String
    var version: String?
    var title: String?
    var items: [String]
    var newItems: [String] = []
    var fixedItems: [String] = []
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
            if items.isEmpty, newItems.isEmpty, fixedItems.isEmpty { continue }
            result.append(ChangelogEntry(
                build: build,
                date: (entry["date"] as? String) ?? "",
                version: nonEmpty(entry["version"]),
                title: nonEmpty(entry["title"]),
                items: items,
                newItems: newItems,
                fixedItems: fixedItems,
                ipaURL: httpsURL(entry["ipa_url"])
            ))
        }
        return result.sorted { $0.build > $1.build }
    }

    /// Ответ сервера `GET /api/updates/ios/history` (API.md §8) → записи, новые сверху. `sections` сервера идут в свои
    /// поля: `added` → `newItems`, `changed` → `items`, `fixed` → `fixedItems`; их нет (список коммитов CI) — заметки
    /// `notes` построчно в `items`. Менять в обоих местах: ПК `update-core.ts` (`parseServerHistory`), общий пример —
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
            let added = strings(given["added"]), fixed = strings(given["fixed"])
            var changed = strings(given["changed"])
            if added.isEmpty, changed.isEmpty, fixed.isEmpty {
                changed = WhatsNew.noteLines((entry["notes"] as? String) ?? "")
            }
            if added.isEmpty, changed.isEmpty, fixed.isEmpty { continue }
            let date = (entry["published_at"] as? Double).map { day.string(from: Date(timeIntervalSince1970: $0 / 1000)) } ?? ""
            result.append(ChangelogEntry(
                build: build, date: date, version: nonEmpty(entry["version"]),
                items: changed, newItems: added, fixedItems: fixed
            ))
        }
        return result.isEmpty ? nil : result.sorted { $0.build > $1.build }
    }

    /// Пункты для экрана: типизированные с метками, остальные — как есть.
    var lines: [(label: String?, text: String)] {
        newItems.map { ("НОВОЕ", $0) } + fixedItems.map { ("ИСПРАВЛЕНО", $0) } + items.map { (nil, $0) }
    }

    /// Новее установленной и не новее объявленной. Сборка неизвестна (переподписанная IPA без числа в
    /// CFBundleVersion) — только объявленная запись, не вся история. Не больше 20.
    static func changes(installedBuild: Int?, announcedBuild: Int, entries: [ChangelogEntry]) -> [ChangelogEntry] {
        let picked: [ChangelogEntry]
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

/// Три раздела экрана обновления в порядке показа.
enum ChangeKind: String, CaseIterable, Sendable {
    case added, changed, fixed
}

/// Объединённый раздел «Что нового».
struct MergedChanges: Equatable, Sendable {
    var kind: ChangeKind
    var items: [String]
}

enum WhatsNew {
    private static let addedNames: Set<String> = ["добавлено", "добавлен", "новое", "новые функции", "новинки", "added", "new", "feature", "features", "feat"]
    private static let fixedNames: Set<String> = ["исправлено", "исправления", "исправление", "исправлены", "фиксы", "фикс", "баги", "fixed", "fixes", "fix", "bugfix", "bugfixes"]

    /// Название раздела → один из трёх; всё незнакомое — «Изменено».
    nonisolated static func kind(of name: String) -> ChangeKind {
        var key = name.trimmingCharacters(in: .whitespacesAndNewlines)
        while let last = key.last, last == ":" || last == "." { key.removeLast() }
        key = key.lowercased()
        if addedNames.contains(key) { return .added }
        if fixedNames.contains(key) { return .fixed }
        return .changed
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
    /// Добавлено → Изменено → Исправлено, от новой версии к старой, одинаковые пункты (без учёта регистра и лишних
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

    /// Заметки сборки (`notes` ответа сервера) → пункты: строки «- …», «• …» или просто строки.
    nonisolated static func noteLines(_ notes: String) -> [String] {
        notes.split(whereSeparator: \.isNewline)
            .map { $0.replacingOccurrences(of: #"^\s*(?:[-*•]|\d+[.)])\s*"#, with: "", options: .regularExpression)
                .trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
    }
}

extension ChangelogEntry {
    /// Пункты записи по разделам: `new` → Добавлено, `fixed` → Исправлено, остальное → Изменено.
    var releaseChanges: ReleaseChanges {
        ReleaseChanges(version: version ?? "", sections: [
            ChangeSection(name: "added", items: newItems),
            ChangeSection(name: "changed", items: items),
            ChangeSection(name: "fixed", items: fixedItems),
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

    /// «Что нового» с установленной сборки до этой: изменения всех пропущенных сборок слиты в три раздела. Записи
    /// объявленной сборки в истории нет (сборка ещё не попала в changelog.json) — вместо неё её заметки с сервера.
    /// Ничего нет — пусто, и блока на экране нет.
    var whatsNew: [MergedChanges] {
        var records = changelog.map(\.releaseChanges)
        let lines = WhatsNew.noteLines(notes)
        if !lines.isEmpty, !changelog.contains(where: { $0.build == build }) {
            records.insert(ReleaseChanges(version: version ?? "", sections: [ChangeSection(name: "changes", items: lines)]), at: 0)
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
            isRequired: installedBuild.map { $0 < manifest.minimumBuild } ?? false
        )
        return from(release: release, installedBuild: installedBuild)
    }

    static func from(release: UpdateRelease, installedBuild: Int?) -> UpdateStatus {
        guard let installedBuild else { return .available(release) }
        return release.build > installedBuild ? .available(release) : .upToDate(release)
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

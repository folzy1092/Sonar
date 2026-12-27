import Foundation

// Android — core/home/Releases.kt, менять в обоих местах (там же `releaseFeed` из `MusicCore+Releases.swift`).

/// Новинка исполнителя (как Windows `ReleaseItem`, `commands.rs` `release_feed`): альбом или сингл
/// (`kind == .album`, по тапу — страница альбома) либо трек SoundCloud (`.track`, по тапу играет).
struct ReleaseItem: Codable, Hashable, Sendable {
    enum Kind: String, Codable, Sendable {
        case album, track
    }

    let ref: String
    let kind: Kind
    let title: String
    let artist: String
    let coverURL: String?
    /// `YYYY-MM-DD`.
    let released: String
    /// Трек целиком — у `.track`, чтобы его сыграть.
    let track: Track?
}

/// Запись «Новинок» (FIXES Э5в §2): альбом со всеми его треками из ленты — одна запись, треки SoundCloud одного
/// исполнителя за день — одна, одиночный релиз — как был. Зеркало `windows/src/lib/release-groups.ts`
/// `ReleaseGroup` (**правила менять в обоих местах**).
struct ReleaseGroup: Hashable, Sendable {
    enum Kind: String, Sendable {
        /// Альбом (по тапу — его страница).
        case album
        /// Несколько треков исполнителя за день.
        case tracks
        /// Один релиз.
        case single
    }

    /// Ключ записи — его помнит «увидел / уведомили»: дописанные позже в альбом треки повторно не напоминают.
    let key: String
    let kind: Kind
    /// Что открыть: альбом — его ref, иначе — ref первого трека.
    let ref: String
    let title: String
    let artist: String
    let coverURL: String?
    /// Самая свежая дата в записи, `YYYY-MM-DD`.
    let released: String
    /// Сколько треков в записи (у альбома без треков в ленте — 0).
    let count: Int
    let items: [ReleaseItem]
    var aliases: [String] = []
}

/// Чистая часть «Новинок» — тесты гоняют на Linux. Зеркало `windows/src/lib/new-releases.svelte.ts`
/// и `release-groups.ts` (`group` — общий пример `release-groups.fixture.json`).
enum ReleaseMath {
    static let week: TimeInterval = 7 * 86_400
    /// Длина ленты, как `release_feed` на ПК.
    static let feedLimit = 60
    /// Сколько увиденных ref помнить.
    static let seenLimit = 600
    /// «Потянуть вниз» на странице исполнителя пересчитывает ленту не чаще (COMMUNITY Э9; как ПК `AFTER_PAGE_GAP`).
    static let afterPageGap: TimeInterval = 5 * 60

    /// Пора ли пересчитать ленту после обновления страницы исполнителя.
    static func afterPageDue(last: Date?, now: Date) -> Bool {
        guard let last else { return true }
        return now.timeIntervalSince(last) >= afterPageGap
    }

    /// Вышло за последнюю неделю (полночь дня выхода по местному времени; в будущем — не считается).
    static func isFresh(_ released: String, now: Date, timeZone: TimeZone = .current) -> Bool {
        guard let at = dayStart(released, timeZone: timeZone) else { return false }
        return at <= now && now.timeIntervalSince(at) < week
    }

    /// Свежие релизы, которых ещё не видели, — порядок ленты (новые первыми).
    static func unseenFresh(_ items: [ReleaseItem], seen: Set<String>, now: Date,
                            timeZone: TimeZone = .current) -> [ReleaseItem] {
        items.filter { isFresh($0.released, now: now, timeZone: timeZone) && !seen.contains($0.ref) }
    }

    /// Ленты исполнителей → одна: без повторов по ref, новые первыми, до 60.
    static func merge(_ lists: [[ReleaseItem]], limit: Int = feedLimit) -> [ReleaseItem] {
        var refs = Set<String>()
        let unique = lists.flatMap { $0 }.filter { refs.insert($0.ref).inserted }
        return Array(unique.sorted { $0.released > $1.released }.prefix(limit))
    }

    // MARK: - Записи (альбом — одна запись)

    /// Ключ строки ленты: альбом и его треки — по альбому, трек без альбома — исполнитель + день.
    /// Как ПК `releaseKey` (**менять в обоих местах**).
    static func releaseKey(_ item: ReleaseItem) -> String {
        if item.kind == .album { return "album:\(item.ref)" }
        if let album = item.track?.album, !album.ref.isEmpty { return "album:\(album.ref)" }
        let artist = item.artist.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return "day:\(artist):\(item.released)"
    }

    /// Лента → записи; порядок — как у первой строки записи в ленте (новые первыми). Как ПК `groupReleases`
    /// (**менять в обоих местах**).
    static func group(_ items: [ReleaseItem]) -> [ReleaseGroup] {
        var order: [String] = []
        var byKey: [String: [ReleaseItem]] = [:]
        var aliases: [String: [String]] = [:]
        var primary: [ReleaseItem] = []
        for item in items {
            if let match = primary.first(where: { sameRelease($0, item) }) {
                let key = releaseKey(match)
                if !(aliases[key] ?? []).contains(item.ref) { aliases[key, default: []].append(item.ref) }
                continue
            }
            primary.append(item)
            let key = releaseKey(item)
            if var list = byKey[key] {
                if !list.contains(where: { $0.ref == item.ref }) {
                    list.append(item)
                    byKey[key] = list
                }
            } else {
                order.append(key)
                byKey[key] = [item]
            }
        }
        return order.compactMap { key in
            guard var group = toGroup(key: key, list: byKey[key] ?? []) else { return nil }
            group.aliases = aliases[key] ?? []
            return group
        }
    }

    private static func sameRelease(_ a: ReleaseItem, _ b: ReleaseItem) -> Bool {
        func normalized(_ text: String) -> String { text.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
        guard a.kind == b.kind, a.ref.prefix(while: { $0 != ":" }) != b.ref.prefix(while: { $0 != ":" }),
              !normalized(a.released).isEmpty, a.released == b.released, !normalized(a.title).isEmpty,
              !normalized(a.artist).isEmpty, normalized(a.title) == normalized(b.title),
              normalized(a.artist) == normalized(b.artist) else { return false }
        if a.kind == .album { return !normalized(a.coverURL ?? "").isEmpty && a.coverURL == b.coverURL }
        return a.track?.album == nil && b.track?.album == nil &&
            (a.track?.durationMs ?? 0) > 0 && a.track?.durationMs == b.track?.durationMs
    }

    private static func toGroup(key: String, list: [ReleaseItem]) -> ReleaseGroup? {
        guard let head = list.first else { return nil }
        let albumItem = list.first { $0.kind == .album }
        let tracks = list.filter { $0.kind == .track }
        let first = albumItem ?? head
        let released = list.map(\.released).max() ?? first.released
        let coverURL = first.coverURL ?? list.first { !($0.coverURL ?? "").isEmpty }?.coverURL
        if key.hasPrefix("album:") {
            let firstTrack = tracks.first
            let ref = albumItem?.ref ?? firstTrack?.track?.album?.ref ?? firstTrack?.ref ?? head.ref
            let title = albumItem?.title ?? firstTrack?.track?.album?.title ?? firstTrack?.title ?? head.title
            // один трек альбома без самого альбома — обычный сингл: играет по тапу
            if albumItem == nil, tracks.count == 1, let only = firstTrack {
                return ReleaseGroup(key: key, kind: .single, ref: only.ref, title: only.title, artist: first.artist,
                                    coverURL: coverURL, released: released, count: tracks.count, items: list)
            }
            return ReleaseGroup(key: key, kind: .album, ref: ref, title: title, artist: first.artist,
                                coverURL: coverURL, released: released, count: tracks.count, items: list)
        }
        return ReleaseGroup(key: key, kind: tracks.count > 1 ? .tracks : .single, ref: first.ref, title: first.title,
                            artist: first.artist, coverURL: coverURL, released: released, count: tracks.count, items: list)
    }

    /// Запись уже знакома, если знаком её ключ — или (память до группировки) все её строки. Как ПК `groupKnown`.
    static func groupKnown(_ group: ReleaseGroup, known: Set<String>) -> Bool {
        known.contains(group.key) || (group.items.count == 1 && group.aliases.contains(where: known.contains)) || group.items.allSatisfy { known.contains($0.ref) }
    }

    /// Что запомнить о записи: ключ и все её строки (старая память по ref тоже узнаёт). Как ПК `groupMarks`.
    static func groupMarks(_ group: ReleaseGroup) -> [String] {
        [group.key] + group.items.map(\.ref) + group.aliases
    }

    /// Свежие записи, о которых ещё не знали, — порядок ленты (новые первыми). Свежесть — по самой новой дате записи.
    static func unseenGroups(_ items: [ReleaseItem], seen: Set<String>, now: Date,
                             timeZone: TimeZone = .current) -> [ReleaseGroup] {
        group(items).filter { isFresh($0.released, now: now, timeZone: timeZone) && !groupKnown($0, known: seen) }
    }

    /// О чём телефон скажет в этой проверке: свежие записи, которых нет ни в «увидел» (на ПК — открыл колокольчик), ни в
    /// «уведомили» (тост ПК или прежнее уведомление телефона); не больше `limit` — остальные подождут следующей проверки.
    /// Как ПК `new-releases.svelte.ts` (**менять в обоих местах**).
    static func groupsToNotify(_ items: [ReleaseItem], seen: [String], toasted: [String], now: Date, limit: Int,
                               timeZone: TimeZone = .current) -> [ReleaseGroup] {
        let seenSet = Set(seen), toastedSet = Set(toasted)
        let pending = group(items).filter {
            isFresh($0.released, now: now, timeZone: timeZone)
                && !groupKnown($0, known: seenSet) && !groupKnown($0, known: toastedSet)
        }
        return Array(pending.prefix(max(0, limit)))
    }

    /// «Уведомили» после проверки: прежняя память + только то, что реально показано (`sent`). «Увидел» телефон не пишет —
    /// это ПК открыл колокольчик.
    static func toastedAfter(sent: [ReleaseGroup], toasted: [String], limit: Int) -> [String] {
        remember(sent.flatMap(groupMarks), in: toasted, limit: limit)
    }

    /// Дата SoundCloud-трека: `release_date` → `display_date` → `created_at`, первые 10 символов.
    static func soundCloudDate(_ json: JSONValue) -> String? {
        guard let date = json["release_date"].string ?? json["display_date"].string ?? json["created_at"].string,
              date.count >= 10 else { return nil }
        return String(date.prefix(10))
    }

    /// Увиденные + новые, последние `seenLimit` (порядок — как добавляли).
    static func remember(_ refs: [String], in seen: [String], limit: Int = seenLimit) -> [String] {
        var known = Set(seen)
        let fresh = refs.filter { known.insert($0).inserted }
        return Array((seen + fresh).suffix(limit))
    }

    private static func dayStart(_ day: String, timeZone: TimeZone) -> Date? {
        let parts = day.split(separator: "-").compactMap { Int($0) }
        guard parts.count == 3 else { return nil }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        return calendar.date(from: DateComponents(year: parts[0], month: parts[1], day: parts[2]))
    }
}

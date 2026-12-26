import Foundation

/// Ищем только среди уже полученных названий. Зеркало windows/src/lib/search-match.ts.
/// Оригинал запроса остаётся в поле ввода, варианты никуда не отправляются.
struct SearchMatch: Sendable {
    static let noMatch = 100

    private let raw: String
    private let tokens: [String]
    private let text: String
    private let variants: [[String]]
    private let roman: [String]
    private let transliterate: Bool
    private let whole: Bool

    init(_ query: String, whole: Bool = false) {
        let raw = Self.normalize(query)
        self.raw = raw
        self.whole = whole
        tokens = Self.words(raw)
        text = tokens.joined(separator: " ")
        var seen: Set<String> = [raw]
        if (2...120).contains(raw.utf16.count), tokens.count <= 12 {
            variants = [Autocomplete.Layout.enToRu(raw), Autocomplete.Layout.enToUk(raw),
                        Autocomplete.Layout.cyrToEn(raw)]
                .map(Self.normalize).filter { seen.insert($0).inserted }.map(Self.words).filter { !$0.isEmpty }
        } else {
            variants = []
        }
        roman = tokens.map(Self.latin)
        transliterate = !roman.contains("") && roman.joined().utf16.count >= 3
    }

    private static func lower(_ value: String) -> String {
        let result = value.lowercased()
        return result.contains("ё") ? result.replacingOccurrences(of: "ё", with: "е") : result
    }

    private static func normalize(_ value: String) -> String {
        lower(value).split(whereSeparator: \.isWhitespace).joined(separator: " ")
    }

    private static func words(_ value: String) -> [String] {
        value.split { !$0.isLetter && !$0.isNumber }.map(String.init)
    }

    private static let spelling = Dictionary(uniqueKeysWithValues: zip(
        "абвгдежзийклмнопрстуфхцчшщъыьэюяіїєґ",
        ["a", "b", "v", "g", "d", "e", "zh", "z", "i", "y", "k", "l", "m", "n", "o", "p", "r",
         "s", "t", "u", "f", "kh", "ts", "ch", "sh", "shch", "", "y", "", "e", "yu", "ya", "i", "yi", "ye", "g"]
    ))

    private static func cyrillic(_ value: String) -> Bool { value.contains { spelling[$0] != nil } }

    private static func latin(_ value: String) -> String {
        var output = ""
        var sign = false
        for letter in value {
            if sign && letter == "е" { output += "ye" }
            else if let letters = spelling[letter] { output += letters }
            else { output.append(letter) }
            sign = letter == "ь" || letter == "ъ"
        }
        return output
    }

    /// Одна вставка, потеря, замена или перестановка соседних букв. Не исправляем номера версий.
    private static func typo(_ query: String, _ name: String) -> Bool {
        guard (4...64).contains(query.utf16.count), name.utf16.count >= 4,
              abs(query.utf16.count - name.utf16.count) <= 1,
              !query.contains(where: \.isNumber), !name.contains(where: \.isNumber) else { return false }
        let a = Array(query.utf16), b = Array(name.utf16)
        var i = 0
        while i < min(a.count, b.count), a[i] == b[i] { i += 1 }
        if a.count < b.count { return a[i...] == b[(i + 1)...] }
        if a.count > b.count { return a[(i + 1)...] == b[i...] }
        if i == a.count || a[(i + 1)...] == b[(i + 1)...] { return true }
        return i + 1 < a.count && a[i + 1] == b[i] && b[i + 1] == a[i] && a[(i + 2)...] == b[(i + 2)...]
    }

    private func near(_ query: [String], _ names: [String]) -> Bool {
        let choices = names.flatMap { $0.split(separator: " ").map(String.init) }
        if whole && query.count != choices.count { return false }
        var edited = false
        for (i, word) in query.enumerated() {
            if whole ? choices[i] == word : choices.contains(word) { continue }
            if edited { return false }
            edited = true
            let match = whole ? Self.typo(word, choices[i]) : choices.contains { Self.typo(word, $0) }
            if !match { return false }
        }
        return true
    }

    func rank(_ track: Track) -> Int {
        rank([track.title, track.artist, track.album?.title ?? ""])
    }

    func rank(_ fields: [String]) -> Int {
        guard !tokens.isEmpty else {
            return !raw.isEmpty && fields.contains { Self.normalize($0) == raw } ? 0 : Self.noMatch
        }
        if raw.utf16.count == 1 {
            var best = Self.noMatch
            for (i, field) in fields.enumerated() {
                let name = Self.lower(field)
                guard name.contains(raw) else { continue }
                if Self.words(name) == tokens { return i == 0 ? 0 : 1 }
                if !whole { best = 2 }
            }
            return best
        }
        let names = fields.map { Self.words(Self.lower($0)).joined(separator: " ") }
        if names.first == text { return 0 }
        if names.contains(text) { return 1 }
        let haystack = names.joined(separator: " ")
        if !whole && tokens.allSatisfy({ haystack.contains($0) }) { return 2 }
        guard raw.utf16.count <= 120, tokens.count <= 12 else { return Self.noMatch }
        if variants.contains(where: { names.contains($0.joined(separator: " ")) }) { return 3 }
        let useLatin = transliterate && (Self.cyrillic(text) || Self.cyrillic(haystack))
        let aliases = useLatin ? names.map(Self.latin) : []
        if aliases.contains(roman.joined(separator: " ")) { return 4 }
        if !whole && variants.contains(where: { $0.allSatisfy { haystack.contains($0) } }) { return 5 }
        if !whole && useLatin && roman.allSatisfy({ token in aliases.contains { $0.contains(token) } }) { return 6 }
        if tokens.count == 1 && names.contains(where: { !$0.contains(" ") && Self.typo(text, $0) }) { return 7 }
        if near(tokens, names) { return 8 }
        if useLatin && near(roman, aliases) { return 9 }
        return Self.noMatch
    }

    /// На равных местах сохраняем порядок провайдера. Из версий одного ref оставляем лучшую
    /// после оценки, чтобы у каждой строки выдачи был собственный идентификатор.
    private func ordered<T>(_ list: [T], ref: KeyPath<T, String>, rank: (T) -> Int) -> [T] {
        var seen = Set<String>()
        return list.map { ($0, rank($0)) }.sorted { $0.1 < $1.1 }.map(\.0)
            .filter { seen.insert($0[keyPath: ref]).inserted }
    }

    func ordered(_ found: SearchResults) -> SearchResults {
        SearchResults(tracks: ordered(found.tracks, ref: \.ref, rank: rank),
                      artists: ordered(found.artists, ref: \.ref) { rank([$0.name]) },
                      albums: ordered(found.albums, ref: \.ref) { rank([$0.title, $0.artist]) },
                      playlists: ordered(found.playlists, ref: \.ref) { rank([$0.title, $0.owner]) })
    }
}

enum OfflineSearch {
    /// Снимок библиотеки, проверка файлов и подсказки обрабатываются вне главного актора.
    static func background<Value: Sendable>(_ work: @escaping @Sendable () -> Value) async -> Value {
        let job = Task.detached(priority: .userInitiated, operation: work)
        return await withTaskCancellationHandler(operation: { await job.value }, onCancel: { job.cancel() })
    }

    /// Сначала сравниваем все версии названия, потом убираем дубли между скачанным и кэшем волны.
    /// Равные места идут в порядке поступления. Отмена не публикует промежуточную выдачу.
    static func match(_ list: [Track], query: String, limit: Int = .max,
                      available: (String) -> Bool = { _ in true }) -> [Track] {
        guard limit > 0 else { return [] }
        let matcher = SearchMatch(query)
        var ranks = [[Int]](repeating: [], count: 10)
        for (i, track) in list.enumerated() {
            if Task.isCancelled { return [] }
            let rank = matcher.rank(track)
            if rank != SearchMatch.noMatch { ranks[rank].append(i) }
        }
        var seen = Set<String>(), result = [Track]()
        for rank in ranks {
            for i in rank {
                if Task.isCancelled { return [] }
                let track = list[i]
                guard seen.insert(track.ref).inserted, available(track.ref) else { continue }
                result.append(track)
                if result.count == limit { return result }
            }
        }
        return result
    }
}

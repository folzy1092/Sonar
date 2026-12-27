import Foundation

// Текст песни на телефоне — тот же формат, что в Windows (docs/LYRICS.md §1, `windows/src-tauri/src/lyrics/mod.rs`),
// только время — начало и конец вместо начала и длительности. Тексты ищет само приложение (SPEC §3.7б):
// lrclib → NetEase → Genius, порядок — `LyricsFinder`.

/// Слово с таймингом (караоке по словам). Секунды трека.
struct LyricWord: Sendable, Equatable, Codable {
    var start: Double
    var end: Double
    var text: String
    /// После слова пробел (при сборке строки из слов). У последнего слова строки — `false`.
    var spaceAfter: Bool = true
    /// Слово в скобках — бэк-вокал (меньше и тише).
    var isBackground: Bool = false

    var duration: Double { max(0, end - start) }
}

/// Строка текста. Пустой `text` — пауза (проигрыш, там «• • •»).
struct LyricLine: Sendable, Equatable, Codable, Identifiable {
    /// Порядковый номер строки в тексте (0, 1, 2…).
    var id: Int
    var start: Double
    var end: Double
    var text: String
    /// Пусто — построчная синхронизация.
    var words: [LyricWord]
    /// Строка целиком в скобках — бэк-вокал.
    var isBackground: Bool = false
    var agent: String? = nil

    var duration: Double { max(0, end - start) }
    var isPause: Bool { text.isEmpty }
}

struct Lyrics: Sendable, Equatable, Codable {
    var lines: [LyricLine]
    /// Есть время строк (lrclib synced, NetEase). Нет — обычный текст без подсветки и автопрокрутки.
    var synced: Bool
    /// Есть время слов (NetEase YRC, enhanced-LRC lrclib).
    var wordSynced: Bool
    /// «lrclib» / «NetEase» / «Genius» — так и показывается («Текст: Genius»).
    var source: String

    init(lines: [LyricLine], synced: Bool, wordSynced: Bool? = nil, source: String) {
        // номера строк — всегда по порядку
        self.lines = lines.enumerated().map { index, line in
            var line = line
            line.id = index
            return line
        }
        self.synced = synced
        self.wordSynced = wordSynced ?? (synced && lines.contains { !$0.words.isEmpty })
        self.source = source
    }

    static let lrclib = "lrclib"
    static let netease = "NetEase"
    static let genius = "Genius"
}

/// Аннотация Genius к фрагменту текста (кавычка у строки, свиток с пояснением).
struct LyricsAnnotation: Sendable, Equatable, Codable {
    /// Строки фрагмента, как на Genius.
    var lines: [String]
    var body: String
    /// Проверена редакцией Genius.
    var reviewed: Bool
}

// MARK: - Настройки вида (docs/SETTINGS.md «Текст песни», rawValue — значения ключей `lyrics.*`)

/// `lyrics.mode`: подсветка по словам или по строкам (как `LyricsMode` в Windows).
enum LyricsMode: String, CaseIterable, Sendable {
    case words, lines

    var title: String {
        switch self {
        case .words: "По словам"
        case .lines: "По строкам"
        }
    }
}

/// `lyrics.style` — стиль подсветки (как `lyricsStyles` в `lyrics.svelte.ts`).
enum LyricsTextStyle: String, CaseIterable, Sendable {
    case normal, scale, blur, cinema, shift

    var title: String {
        switch self {
        case .normal: "Без эффектов"
        case .scale: "Текущая крупнее"
        case .blur: "Размытие вокруг"
        case .cinema: "Разреженные буквы"
        case .shift: "Текущая со сдвигом"
        }
    }
}

/// `lyrics.animation` — смена строки и проявление слов (как `lyricsAnimations` в `lyrics.svelte.ts`).
enum LyricsAnimation: String, CaseIterable, Sendable {
    case normal, fade, blur, flip3d, bounce, wave, float, drift, zoom
    /// Строки подтягиваются вверх лесенкой — каждая следующая чуть позже («магнит»). Сами строки
    /// и слова ведут себя как в «Обычной».
    case ladder

    var title: String {
        switch self {
        case .normal: "Простая"
        case .fade: "Затухание"
        case .blur: "Размытие"
        case .flip3d: "Поворот в 3D"
        case .bounce: "С отскоком"
        case .wave: "Волна"
        case .float: "Всплытие"
        case .drift: "Наклон"
        case .zoom: "Приближение"
        case .ladder: "Лесенка"
        }
    }

    /// Как строки и слова выглядят: «Лесенка» — это прокрутка, остальное как у «Обычной».
    var look: LyricsAnimation { self == .ladder ? .normal : self }
}

/// `lyrics.size` — размер текста: S / M / L / XL = 1.25 / 1.6 / 2 / 2.5 rem.
enum LyricsSize: String, CaseIterable, Sendable {
    case s = "S", m = "M", l = "L", xl = "XL"

    var rem: Double {
        switch self {
        case .s: 1.25
        case .m: 1.6
        case .l: 2
        case .xl: 2.5
        }
    }

    /// В пунктах (rem × 16): 20 / 25.6 / 32 / 40.
    var points: CGFloat { CGFloat(rem * 16) }
}

/// Локальные метки в секундах записи. Пересчёт всегда идёт от времени поставщика.
struct LyricMark: Codable, Equatable, Sendable {
    let line: Int
    let at: Double
}

struct LyricsDrift: Codable, Equatable, Sendable {
    let first: LyricMark
    let last: LyricMark

    func apply(to source: Lyrics) -> Lyrics? {
        guard source.synced, source.lines.indices.contains(first.line), source.lines.indices.contains(last.line),
              first.at.isFinite, last.at.isFinite, first.at >= 0 else { return nil }
        let a = source.lines[first.line].start
        let b = source.lines[last.line].start
        let rate = (last.at - first.at) / (b - a)
        guard b - a >= 5, (0.8 ... 1.2).contains(rate) else { return nil }
        func time(_ value: Double) -> Double { max(0, first.at + (value - a) * rate) }
        var result = source
        result.lines = source.lines.map { line in
            var row = line
            row.start = time(line.start)
            row.end = time(line.end)
            row.words = line.words.map { word in
                var item = word
                item.start = time(word.start)
                item.end = time(word.end)
                return item
            }
            return row
        }
        return result
    }

    static func key(owner: String?, ref: String, source: Lyrics) -> String {
        let account = owner.map { "\($0.utf8.count):\($0)" } ?? "-"
        var stamp: UInt64 = 0
        for line in source.lines {
            stamp = stamp &* 31 &+ line.start.bitPattern
            for byte in line.text.utf8 { stamp = stamp &* 31 &+ UInt64(byte) }
        }
        return "\(account):\(ref.utf8.count):\(ref):\(source.source):\(stamp)"
    }
}

import Foundation

// Журнал переходов сведения (docs/BLEND_DIAG.md, 1.0.1): формат строк, ID перехода, снимок дека и разбор данных
// монитора рендера (`BlendDeckDSP.takeRenderReport`). Один формат на ПК, iPhone и Android — менять в трёх местах.
// Строки идут в `CrashLog.note` (→ `Journal`, «Отправить журнал»). Токенов и ссылок потока здесь нет — только ref трека.

/// Что известно о деке в момент события. Нет данных — nil, в строке будет «нет».
struct BlendDeckSnapshot: Equatable, Sendable {
    var title: String?
    var artist: String?
    /// nil — в деке нет трека перехода (`state=none` / `released`).
    var ref: String?
    /// Трек играет из резерва — через какой сервис.
    var via: ServiceID?
    var bpm: Double?
    var pos: Double?
    var dur: Double?
    var rate: Double?
    var vol: Double?
    /// `playing`, `paused`, `waiting(<причина>)`, `buffering`, `stopped`, `released`, `none`.
    var state = "none"
    /// Дек реально играет (для `decks=`).
    var playing = false
    /// Что известно о рендере: у HLS тапа нет — `нет(HLS)`.
    var render: String?
    var muted: Bool?
}

@MainActor
enum BlendTrace {
    private static var seq = 0

    /// ID перехода: `t<число>-<4 hex>` (счётчик процесса + случайный хвост).
    static func newId() -> String {
        seq += 1
        return "t\(seq)-" + String(Int.random(in: 0x1000 ... 0xFFFF), radix: 16)
    }

    /// Источник по префиксу ref: `SoundCloud sc:123`; ref без известного префикса — как есть.
    nonisolated static func source(of ref: String) -> String {
        guard let id = ServiceRegistry.service(of: ref) else { return ref }
        return "\(name(of: id)) \(ref)"
    }

    nonisolated static func name(of id: ServiceID) -> String {
        switch id {
        case .sc: return "SoundCloud"
        case .ym: return "Yandex Music"
        case .sp: return "Spotify"
        case .yt: return "YouTube Music"
        case .vk: return "VK"
        case .local: return "Файл"
        }
    }

    /// `op=<мс>` в начале `extra` (контроллер кладёт длительность операции туда) → (мс, остаток). Нет — 0.
    nonisolated static func splitOp(_ extra: String) -> (op: Int, rest: String) {
        guard extra.hasPrefix("op=") else { return (0, extra) }
        let body = extra.dropFirst(3)
        let digits = body.prefix { $0 >= "0" && $0 <= "9" }
        guard let op = Int(digits) else { return (0, extra) }
        return (op, String(body.dropFirst(digits.count).drop { $0 == " " }))
    }

    /// `"Название" — Исполнитель [SoundCloud sc:123] bpm=128.0 pos=61.20/184.00 rate=1.067 vol=0.84 state=playing`.
    nonisolated static func describe(_ s: BlendDeckSnapshot) -> String {
        guard let ref = s.ref else { return "state=\(s.state)" }
        func clean(_ text: String) -> String {
            text.replacingOccurrences(of: "|", with: "/").replacingOccurrences(of: "\n", with: " ")
        }
        var out = s.title.map { "\"\(clean($0))\"" } ?? "title=нет"
        out += " — " + (s.artist.map(clean) ?? "artist=нет")
        out += " [\(source(of: ref))" + (s.via.map { " via \(name(of: $0))" } ?? "") + "]"
        out += " bpm=" + (s.bpm.map { String(format: "%.1f", $0) } ?? "нет")
        if let pos = s.pos {
            out += " pos=\(String(format: "%.2f", pos))/" + (s.dur.map { String(format: "%.2f", $0) } ?? "нет")
        } else {
            out += " pos=нет"
        }
        out += " rate=" + (s.rate.map { String(format: "%.3f", $0) } ?? "нет")
        out += " vol=" + (s.vol.map { String(format: "%.2f", $0) } ?? "нет")
        out += " state=\(s.state)"
        if let muted = s.muted { out += muted ? " muted=1" : " muted=0" }
        if let render = s.render { out += " render=\(render)" }
        return out
    }

    /// `BLEND <EVENT> id=<tid> +<ms> op=<ms> active=<A|B>→<A|B> decks=<n> | A: <deck> | B: <deck> [| <extra>]`.
    nonisolated static func line(
        _ event: String, id: String, sinceMs: Int, opMs: Int, activeBefore: String, activeAfter: String,
        decks: Int, a: String, b: String, extra: String
    ) -> String {
        var out = "BLEND \(event) id=\(id) +\(sinceMs) op=\(opMs) active=\(activeBefore)→\(activeAfter) decks=\(decks)"
        out += " | A: \(a) | B: \(b)"
        if !extra.isEmpty { out += " | \(extra)" }
        return out
    }
}

/// Монитор рендера одного дека на главном потоке: забирает у `BlendDeckDSP` дырки и счётчики графа и решает, что из
/// этого — настоящая дыра. Пауза и ожидание буфера — не дыра: дека должен быть `.playing` весь отрезок.
@MainActor
final class BlendRenderWatch {
    struct Note: Equatable {
        let name: String
        let extra: String
    }

    /// Дырки старше этого (с) — копились, пока никто не забирал, — не пишем.
    static let staleSec = 5.0
    /// Запас на момент паузы относительно начала дырки: тик 50 мс видит паузу с опозданием.
    static let pauseSlackSec = 0.1
    /// Перестройка графа «посреди игры»: дек играл без перерыва не меньше стольких секунд.
    static let playedQuietSec = 0.2

    private var dspId: ObjectIdentifier?
    private var prepares = 0
    private var unprepares = 0
    /// Последний тик (`BlendClock`), на котором дек был не `.playing`.
    private var notPlayingAt = -Double.infinity

    /// Дека без тапа (HLS, нет дека): забирать нечего, помним только паузу.
    func skip(playing: Bool, now: Double) {
        dspId = nil
        if !playing { notPlayingAt = now }
    }

    func drain(_ dsp: BlendDeckDSP, deck: String, playing: Bool, now: Double) -> [Note] {
        process(dsp.takeRenderReport(), id: ObjectIdentifier(dsp), deck: deck, playing: playing, now: now)
    }

    /// Разбор отчёта (отдельно от DSP — для тестов). Первый отчёт нового DSP — только отправная точка.
    func process(_ report: BlendRenderReport, id: ObjectIdentifier, deck: String, playing: Bool, now: Double) -> [Note] {
        let known = dspId == id
        dspId = id
        // новый дек мы ещё не видели играющим подряд — считаем, что до сих пор он молчал
        if !playing || !known { notPlayingAt = now }
        guard known else {
            prepares = report.prepares
            unprepares = report.unprepares
            return []
        }
        var out: [Note] = []
        if report.prepares != prepares || report.unprepares != unprepares {
            if playing, now - notPlayingAt >= Self.playedQuietSec {
                out.append(Note(
                    name: "AUDIO_GRAPH_RESET",
                    extra: "deck=\(deck) prepare=\(report.prepares - prepares) unprepare=\(report.unprepares - unprepares)"
                ))
            }
            prepares = report.prepares
            unprepares = report.unprepares
        }
        for gap in report.gaps {
            guard now - gap.endSec < Self.staleSec else { continue }
            let start = gap.endSec - gap.ms / 1000
            // дек вставал на паузу / в ожидание внутри этого отрезка — это не дыра в рендере
            if notPlayingAt >= start - Self.pauseSlackSec { continue }
            out.append(Note(name: "AUDIO_GAP", extra: "deck=\(deck) ms=\(Int(gap.ms.rounded())) source=tap"))
        }
        return out
    }
}

/// Окно монитора рендера после `TRANSITION_COMPLETED`: цикл контроллера уже стоит, а дыра в момент передачи дека может
/// прийти со звукового потока позже. Часы — `BlendClock`, секунды.
struct BlendRenderTail: Equatable {
    /// Сколько секунд после конца перехода монитор ещё забирает отчёт.
    static let sec = 2.0
    private var until = -Double.infinity

    mutating func start(now: Double) {
        until = now + Self.sec
    }

    mutating func stop() {
        until = -.infinity
    }

    func isOpen(now: Double) -> Bool {
        now < until
    }
}

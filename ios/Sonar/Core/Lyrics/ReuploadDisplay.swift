import Foundation
import Observation
import SwiftUI

// Показ перезаливов (docs/TITLE_SPLIT.md «Показ», настройка `lyrics.reupload_display`): у трека, который залил не
// автор («juchen» — «gothviolence – не могу уснуть»), плеер показывает настоящего артиста и чистое название, а
// залившего — мелко «· залил …». Трек, ref, лайки и история не меняются — только показ.
// Порт `windows/src-tauri/src/lyrics/display.rs` — **правила менять в обоих местах**.

/// Что показать вместо исходных названия и артиста.
struct ReuploadView: Equatable, Sendable {
    var title: String
    var artist: String
}

enum ReuploadDisplay {
    static let settingKey = "lyrics.reupload_display"

    /// Перезаливы бывают только там, где трек заливает кто угодно: SoundCloud и YouTube.
    static func mayBeReupload(_ ref: String) -> Bool {
        ref.hasPrefix("sc:") || ref.hasPrefix("yt:")
    }

    /// Пара для показа или `nil` — показывать как есть. Ручная пара с `display` (админка «Тексты») важнее всего, затем список
    /// настоящих авторов (`authors`) — как есть, иначе разбор.
    static func view(rules: LyricsRuleSet, ref: String, artist: String, title: String) -> ReuploadView? {
        guard mayBeReupload(ref) else { return nil }
        let fold = TitleSplit.fold
        func trim(_ s: String) -> String { s.trimmingCharacters(in: .whitespacesAndNewlines) }
        if let pair = rules.pair(ref), pair.display {
            let same = fold(pair.artist) == fold(artist) && fold(pair.title) == fold(title)
            return same ? nil : ReuploadView(title: trim(pair.title), artist: trim(pair.artist))
        }
        // загрузивший — настоящий автор из списка `authors`: заливы — оригиналы, показываем как есть
        if rules.isAuthor(artist) { return nil }
        let best = TitleSplit.searchPair(artist: artist, title: title, dash: rules.dash)
        // тот же артист — это не перезалив, а хвост в названии («east coast - alex g»): показываем как есть
        guard fold(best.artist) != fold(artist), !trim(best.artist).isEmpty, !trim(best.title).isEmpty else { return nil }
        return ReuploadView(title: withVersion(best.title, original: title), artist: best.artist)
    }

    /// Хвостовая скобка с версией трека: «(Kygo Remix)», «[sped up]», «(Live)». Разбор для поиска текста её срезает,
    /// а в показе она нужна — иначе ремикс выглядит как оригинал. Мусор вроде «(official video)» сюда не попадает.
    private static let versionTail = try! NSRegularExpression(
        pattern: #"\s*([(\[][^()\[\]]*\b(?:remix|rmx|edit|mix|version|ver|sped ?up|slowed|reverb|nightcore|live|acoustic|cover|flip|bootleg|vip|extended|instrumental|mashup|remaster(?:ed)?)\b[^()\[\]]*[)\]])\s*$"#,
        options: [.caseInsensitive]
    )

    /// Название для показа: чистое из разбора плюс версия из исходного, если разбор её срезал.
    static func withVersion(_ clean: String, original: String) -> String {
        let range = NSRange(original.startIndex..., in: original)
        guard let match = versionTail.firstMatch(in: original, range: range),
              let tailRange = Range(match.range(at: 1), in: original) else { return clean }
        let tail = String(original[tailRange])
        if TitleSplit.fold(clean).contains(TitleSplit.fold(tail)) { return clean }
        return "\(clean.trimmingCharacters(in: .whitespacesAndNewlines)) \(tail)"
    }
}

/// Пара для играющего трека: считается при смене трека или настройки (`refresh`), плеер читает `view(for:)`.
@Observable
@MainActor
final class ReuploadStore {
    static let shared = ReuploadStore()

    private var shown: (ref: String, view: ReuploadView)?

    func view(for track: Track?) -> ReuploadView? {
        guard let track, let shown, shown.ref == track.ref else { return nil }
        return shown.view
    }

    /// Название для плеера: настоящее у перезалива, иначе исходное.
    func title(for track: Track) -> String { view(for: track)?.title ?? track.title }

    /// Артист для строки: настоящий у перезалива, иначе исходный.
    func artist(for track: Track) -> String { view(for: track)?.artist ?? track.artist }

    /// Мелкая приписка «· залил …» у перезалива (вид рисует её мельче и тусклее), иначе `nil`.
    func uploaderNote(for track: Track) -> String? {
        view(for: track) == nil ? nil : " · \(t("залил")) \(track.artist)"
    }

    /// Одной строкой — для бегущей строки мини-плеера, где вся строка и так мелкая.
    func artistLine(for track: Track) -> String { artist(for: track) + (uploaderNote(for: track) ?? "") }

    /// Строка артиста для полного плеера: «· залил …» мельче и тусклее настоящего артиста.
    func artistText(for track: Track) -> Text {
        let main = Text(artist(for: track))
        guard let note = uploaderNote(for: track) else { return main }
        return main + Text(note).font(.system(size: TypeScale.meta.size)).foregroundStyle(Theme.textTertiary)
    }

    /// Раз в сутки сначала перечитывает правила — пара из админки доходит и без поиска текста.
    func refresh(_ track: Track?, enabled: Bool, rules: LyricsRules = .shared,
                 transport: LyricsTransport = URLSessionLyricsTransport()) async {
        guard let track, enabled, ReuploadDisplay.mayBeReupload(track.ref) else {
            shown = nil
            return
        }
        await rules.refreshIfDue(transport: transport)
        let set = await rules.current
        let view = ReuploadDisplay.view(rules: set, ref: track.ref, artist: track.artist, title: track.title)
        guard !Task.isCancelled else { return }
        shown = view.map { (track.ref, $0) }
    }
}

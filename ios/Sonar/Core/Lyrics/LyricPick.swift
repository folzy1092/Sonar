import Foundation
import Observation

/// Выбор строк для карточки «как Genius» (docs/PACK_2.md §5): меню текста → «Карточка со строками» включает режим,
/// тап по строке её отмечает (не перематывает), до `LyricCardLayout.maxLines` штук. Как на ПК
/// (`windows/src/lyrics/lyric-pick.svelte.ts`).
@MainActor
@Observable
final class LyricPick {
    static let shared = LyricPick()

    private(set) var on = false
    /// Номера выбранных строк, по порядку в тексте.
    private(set) var picked: [Int] = []

    init() {}

    func start(_ first: Int? = nil) {
        picked = first.map { [$0] } ?? []
        on = true
    }

    func toggle(_ index: Int) {
        if picked.contains(index) {
            picked = picked.filter { $0 != index }
        } else if picked.count < LyricCardLayout.maxLines {
            picked = (picked + [index]).sorted()
        }
    }

    func cancel() {
        on = false
        picked = []
    }

    nonisolated static func eligible(_ line: LyricLine) -> Bool {
        !line.isPause && !line.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    /// Тексты выбранных строк; пустые и вышедшие за текст — мимо.
    func texts(in lines: [LyricLine]) -> [String] {
        picked.compactMap { lines.indices.contains($0) && Self.eligible(lines[$0]) ? lines[$0].text : nil }
    }
}

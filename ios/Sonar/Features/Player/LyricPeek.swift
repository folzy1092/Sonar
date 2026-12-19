import SwiftUI

/// Состояние строки в плеере с обложкой. Только непустая синхронная строка текущего трека занимает место.
struct LyricPeek: Equatable, Sendable {
    enum Phase: Equatable, Sendable, CaseIterable {
        /// Трек ещё не искали (хранилище текста стоит на другом треке) или поиск идёт.
        case loading
        /// Текст не найден.
        case none
        /// Поиск закончился ошибкой, не «не найдено».
        case error
        /// Текст есть, но без времени строк — подсвечивать нечего.
        case unsynced
        /// Синхронный текст: `line` — звучащая строка (или ближайшая следующая); пусто в конце песни и в проигрыше без следующей.
        case synced
    }

    /// Трек, для которого посчитано. Ответ для другого ref сюда не попадает.
    let ref: String
    let phase: Phase
    /// Показываемая строка; не пусто только в `.synced`.
    let line: String

    /// Чем закончился поиск (из `LyricsStore.failed`; `LyricsStore` на главном акторе, а чистая функция — нет).
    enum Failure: Equatable, Sendable { case notFound, other }

    var isVisible: Bool { phase == .synced && !line.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    /// - Parameters:
    ///   - currentRef: трек, который играет сейчас (`engine.current`).
    ///   - storeRef: трек, на котором стоит `LyricsStore` (`trackRef`); отличается, пока поиск не начался или ответ
    ///     пришёл для прошлого трека — тогда строка прошлой песни не показывается.
    ///   - loading / failed / lyrics: поля `LyricsStore`; `failed` — nil, пока ошибки нет.
    ///   - time: секунды трека уже со сдвигом синхронизации (`position + offset`).
    nonisolated static func resolve(currentRef: String, storeRef: String?, loading: Bool, failed: Failure?,
                                    lyrics: Lyrics?, time: Double) -> LyricPeek {
        func make(_ phase: Phase, _ line: String = "") -> LyricPeek { LyricPeek(ref: currentRef, phase: phase, line: line) }
        guard storeRef == currentRef else { return make(.loading) }
        if let lyrics {
            guard lyrics.synced else { return make(.unsynced) }
            return make(.synced, LyricsClock.peekLine(lyrics.lines, at: time) ?? "")
        }
        if loading { return make(.loading) }
        if let failed { return make(failed == .notFound ? .none : .error) }
        return make(.loading)
    }
}

/// Одна компактная строка под названием; сам родитель добавляет её только когда есть текст.
struct LyricPeekLine: View {
    let peek: LyricPeek
    let onTap: @MainActor () -> Void

    var body: some View {
        if peek.isVisible {
            Button(action: onTap) {
                Text(verbatim: peek.line)
                    .sonarFont(.body, weight: .semibold)
                    .foregroundStyle(Theme.textSecondary)
                    .lineLimit(1)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: .infinity)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityHint(t("Текст песни"))
            .id(peek.ref)
            .transition(.identity)
        }
    }
}

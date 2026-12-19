import SwiftUI

/// Что показывает строка текста под названием в обычном плеере (FullPlayerView). Чистое вычисление без UI:
/// состояние поиска текста + ref трека, который сейчас играет, → фаза и строка. Место под строку занято
/// всегда (`reservedLines`, `reservedHeight` — от фазы не зависят), поэтому обложка, название, «Далее» и кнопки
/// не двигаются, когда текст нашёлся, не нашёлся или пришёл без времени (докс — SONAR_PARALLEL_PLAYER_MIX_DEEP.md,
/// раздел B).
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

    /// Сколько рядов текста занято под строку — при любом исходе поиска одно и то же.
    nonisolated static func reservedLines(for phase: Phase) -> Int { 2 }

    /// Высота места под строку: `scaledMinHeight` (минимум, растущий с Dynamic Type) при любом исходе поиска. Рамка
    /// `LyricPeekLine` берёт высоту только отсюда — от фазы она не зависит.
    nonisolated static func reservedHeight(for phase: Phase, scaledMinHeight: CGFloat) -> CGFloat { scaledMinHeight }

    /// Строка видна (есть что показать).
    var isVisible: Bool { !line.isEmpty }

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

/// Строка под названием: два ряда текста зарезервированы по текущему шрифту и Dynamic Type (невидимый «Ag / Ag»
/// той же типографики плюс минимальная высота, растущая вместе с «Крупным текстом»). Синхронная строка
/// проявляется внутри этого места прозрачностью, ничего не сдвигая.
struct LyricPeekLine: View {
    let peek: LyricPeek
    let onTap: @MainActor () -> Void

    /// Прежние 44 pt при обычном размере текста; растут вместе с Dynamic Type.
    @ScaledMetric(relativeTo: .body) private var minHeight: CGFloat = 44

    var body: some View {
        // The current string can contain taller emoji or fallback glyphs. An overlay draws it inside
        // the reserved size instead of letting the string participate in the VStack's layout.
        let lines = LyricPeek.reservedLines(for: peek.phase)
        Text(verbatim: Array(repeating: "Ag", count: lines).joined(separator: "\n"))
            .sonarFont(.body, weight: .semibold)
            .lineLimit(lines)
            .hidden()
            .accessibilityHidden(true)
            .frame(maxWidth: .infinity,
                   minHeight: LyricPeek.reservedHeight(for: peek.phase, scaledMinHeight: minHeight))
            .overlay {
                Button(action: onTap) {
                    Text(verbatim: peek.line)
                        .sonarFont(.body, weight: .semibold)
                        .foregroundStyle(Theme.textSecondary)
                        .lineLimit(lines)
                        .multilineTextAlignment(.center)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .contentShape(Rectangle())
                        .contentTransition(.opacity)
                }
                .buttonStyle(.plain)
                .opacity(peek.isVisible ? 1 : 0)
                .animation(.easeInOut(duration: 0.3), value: peek.line)
                .accessibilityHidden(!peek.isVisible)
                .accessibilityHint(t("Текст песни"))
                .allowsHitTesting(peek.isVisible)
                // Never crossfade the old track's lyrics into a new track's empty placeholder.
                .id(peek.ref)
                .transition(.identity)
            }
            .clipped()
    }
}

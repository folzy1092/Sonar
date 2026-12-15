import CoreGraphics

/// Кнопки полного плеера (PACK_3 §3, PLAYER_D4 §2.1): транспорт — `🔁 ⏮ ⏯ ⏭ ⤮`, под ним одна капсула из пяти кнопок.
/// Меню трека — «⋮» в шапке (там «Скачать» / «Удалить загрузку»), на нём метка скачивания.
/// Состав кнопок iPhone свой (PLAYER_D4 §8): ♥ ＋ Т эквалайзер «1×»; на ПК — прежние (`windows/src/player/controls-layout.ts`).
/// Размеры групп ниже (`groupHeight`, `groupIcon`, `compact`) — прежние, их использует `FullPlayerView`; уйдут в Э2.
struct PlayerControlsLayout: Equatable {
    enum Button: String, CaseIterable {
        case repeatMode = "repeat", previous, play, next, shuffle
        case like, add, lyrics, equalizer, speed
    }

    static let transport: [Button] = [.repeatMode, .previous, .play, .next, .shuffle]
    /// Капсула значков под транспортом: ♥ ＋ Т эквалайзер «1×» (PLAYER_D4 §2.1). «⋯» нет: меню трека — «⋮» в шапке.
    static let capsule: [Button] = [.like, .add, .lyrics, .equalizer, .speed]

    /// Высота капсулы транспорта.
    let rowHeight: CGFloat
    /// Сторона кнопки «Играть» — круг внутри капсулы.
    let playSide: CGFloat
    /// ⏮ / ⏭.
    let skipIcon: CGFloat
    /// Повтор и перемешивание (`PlayerToggleIcon.size`).
    let toggleIcon: CGFloat
    /// Внутренние поля капсулы транспорта.
    let capsulePadding: CGFloat
    /// Прежние капсулы-группы (до Э2): высота; кнопка в них — квадрат этой стороны.
    let groupHeight: CGFloat
    /// Значки в капсулах-группах.
    let groupIcon: CGFloat

    static let regular = PlayerControlsLayout(rowHeight: 64, playSide: 56, skipIcon: 30, toggleIcon: 24,
                                              capsulePadding: 4, groupHeight: 48, groupIcon: 22)
    static let compact = PlayerControlsLayout(rowHeight: 52, playSide: 44, skipIcon: 24, toggleIcon: 20,
                                              capsulePadding: 4, groupHeight: 44, groupIcon: 20)

    static func current(lyricsOpen: Bool) -> Self { lyricsOpen ? .compact : .regular }

    /// «Играть» рисуется в размере 72 pt и масштабируется — так смена размера идёт одной анимацией.
    var playScale: CGFloat { playSide / Self.playDrawn }

    /// Самая узкая капсула транспорта: минимальные шаги.
    var transportMinimumWidth: CGFloat {
        transportWidth(step: minimumStep)
    }

    /// Самая узкая колонка под обложкой: в неё влезают и транспорт, и капсула значков.
    var columnMinimumWidth: CGFloat { max(transportMinimumWidth, Self.capsuleMinimumWidth) }

    /// Ширина кнопок транспорта без промежутков и полей.
    var transportContentWidth: CGFloat {
        let toggle = max(toggleIcon + Self.togglePad, Self.toggleHit)
        return toggle * 2 + (skipIcon + Self.skipPad) * 2 + playSide
    }

    /// Поле вокруг значка ⟲ / ⤮ внутри его рамки (рамка — не меньше 44 под палец).
    var togglePadding: CGFloat { (max(toggleIcon + Self.togglePad, Self.toggleHit) - toggleIcon) / 2 }
    /// Поле вокруг ⏮ / ⏭; у «Играть» поля нет — круг во всю рамку.
    var skipPadding: CGFloat { Self.skipPad / 2 }

    /// Самый малый видимый шаг: между рамками остаётся `minSpacing`.
    var minimumStep: CGFloat { Self.minSpacing + togglePadding + skipPadding }

    /// Шаг транспорта (FIXES Э5б §1.4): видимое расстояние между значками ⟲ ↔ ⏮ ↔ ▶ ↔ ⏭ ↔ ⤮ одно и то же. Считается из
    /// ширины ряда, не меньше `minimumStep` и не больше `maxStep` — капсула не шире нужного, ⟲ и ⤮ не уезжают к краям.
    /// Промежутки между рамками: ⟲–⏮ — шаг минус поля обоих, ⏮–▶ — шаг минус поле ⏮.
    func transportSpacing(width: CGFloat) -> (toggleSkip: CGFloat, skipPlay: CGFloat) {
        let fixed = capsulePadding * 2 + transportContentWidth - (togglePadding + skipPadding) * 2 - skipPadding * 2
        let step = min(Self.maxStep, max(minimumStep, (width - fixed) / 4))
        return (step - togglePadding - skipPadding, step - skipPadding)
    }

    /// Ширина капсулы при видимом шаге `step`.
    func transportWidth(step: CGFloat) -> CGFloat {
        let fixed = capsulePadding * 2 + transportContentWidth - (togglePadding + skipPadding) * 2 - skipPadding * 2
        return fixed + step * 4
    }

    /// Самая узкая капсула значков: пять кнопок по 44 и поля 10 с обеих сторон (PLAYER_D4 §2.1).
    static var capsuleMinimumWidth: CGFloat {
        CGFloat(PlayerMetrics.Bottom.IconCapsule.columns) * PlayerMetrics.Bottom.IconCapsule.button
            + PlayerMetrics.Bottom.IconCapsule.innerPadding * 2
    }

    static let playDrawn: CGFloat = 72
    /// Кружок вокруг значка повтора / перемешивания (`PlayerToggleIcon.pad`).
    static let togglePad: CGFloat = 18
    /// Цель касания повтора / перемешивания — 44 pt (Apple HIG), кружок при этом рисуется меньше.
    static let toggleHit: CGFloat = 44
    /// Место вокруг ⏮ / ⏭ под палец.
    static let skipPad: CGFloat = 20
    static let minSpacing: CGFloat = 4
    /// Самый большой видимый шаг между значками транспорта.
    static let maxStep: CGFloat = 32
    /// Прежние капсулы-группы (до Э2): поля слева и справа.
    static let groupPadding: CGFloat = 4
    /// Прежние капсулы-группы (до Э2): самый малый зазор между ними.
    static let groupGap: CGFloat = 12
}

/// Колонка под обложкой полного плеера (FIXES Э5б §1.3): название, полоса, время и капсулы — по краю картинки.
enum CoverColumn {
    /// Поля обложки в `coverArea`: «Обычный» — 10 по бокам и 18 сверху и снизу, «Пластинка» — 6 и 18.
    static func coverSide(area: CGSize, style: PlayerStyle) -> CGFloat? {
        switch style {
        case .large: nil
        case .standard: max(0, min(area.width - 20, area.height - 36))
        case .vinyl: max(0, min(area.width - 12, area.height - 36))
        }
    }

    /// Поле колонки с каждой стороны: край обложки, но не меньше `minimum` и не уже `narrowest` (кнопки влезают).
    static func inset(area: CGSize, style: PlayerStyle, minimum: CGFloat, narrowest: CGFloat) -> CGFloat {
        guard area.width > 0, let side = coverSide(area: area, style: style) else { return minimum }
        let edge = (area.width - side) / 2
        let widest = max(minimum, (area.width - narrowest) / 2)
        return min(widest, max(minimum, edge))
    }
}

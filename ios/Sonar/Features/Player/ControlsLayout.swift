import CoreGraphics

/// Кнопки полного плеера (PACK_3 §3): одна раскладка на обложку и текст песни. Транспорт — одной капсулой
/// `🔁 ⏮ ⏯ ⏭ ⤮`, под ней две капсулы-группы: слева «трек» (♥ ＋), справа «экран и звук» (Т ⚙︎ ⇄): ⇄ — сведение, правее звука (владелец 2026-12-07; на ПК — `BlendButton` в ряду плеера). Т — всегда в правой группе. Меню трека — «⋮» в шапке (там «Скачать» / «Удалить загрузку»), на нём метка скачивания.
/// С открытым текстом всё то же и на тех же местах, только мельче (капсула 52 вместо 64).
/// Порядок кнопок — общий с ПК (`windows/src/player/controls-layout.ts`), менять в обоих местах.
struct PlayerControlsLayout: Equatable {
    enum Button: String, CaseIterable {
        case repeatMode = "repeat", previous, play, next, shuffle
        case like, add
        case lyrics, sound, blend
    }

    static let transport: [Button] = [.repeatMode, .previous, .play, .next, .shuffle]
    /// «⋯» здесь нет (владелец 2026-12-07: «⋯ в двух местах — нелогично»): меню трека — только «⋮» в шапке, на нём и
    /// метка загрузки. На ПК шапочного «⋯» нет, поэтому там он остаётся в группе (`controls-layout.ts`).
    static let trackGroup: [Button] = [.like, .add]
    static let screenGroup: [Button] = [.lyrics, .sound, .blend]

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
    /// Высота капсул-групп; кнопка в них — квадрат этой стороны.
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

    /// Самая узкая колонка под обложкой: в неё влезают и транспорт, и обе группы.
    var columnMinimumWidth: CGFloat { max(transportMinimumWidth, groupsMinimumWidth) }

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

    /// Ряд двух капсул-групп без растяжки между ними.
    var groupsMinimumWidth: CGFloat {
        let cells = CGFloat(Self.trackGroup.count + Self.screenGroup.count) * groupHeight
        return cells + Self.groupPadding * 4 + Self.groupGap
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
    /// Поля капсулы-группы слева и справа.
    static let groupPadding: CGFloat = 4
    /// Самый малый зазор между группами.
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

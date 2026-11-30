import CoreGraphics

/// Кнопки полного плеера (PACK_3 §3): одна раскладка на обложку и текст песни. Транспорт — одной капсулой
/// `🔁 ⏮ ⏯ ⏭ ⤮`, под ней две капсулы-группы: слева «трек» (♥ ＋ ⬇), справа «экран и звук» (Т ⚙︎). Т — всегда справа.
/// С открытым текстом всё то же и на тех же местах, только мельче (капсула 52 вместо 64).
/// Порядок кнопок — общий с ПК (`windows/src/player/controls-layout.ts`), менять в обоих местах.
struct PlayerControlsLayout: Equatable {
    enum Button: String, CaseIterable {
        case repeatMode = "repeat", previous, play, next, shuffle
        case like, add, download
        case lyrics, sound
    }

    static let transport: [Button] = [.repeatMode, .previous, .play, .next, .shuffle]
    static let trackGroup: [Button] = [.like, .add, .download]
    static let screenGroup: [Button] = [.lyrics, .sound]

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

    /// Самая узкая капсула транспорта: минимальные промежутки.
    var transportMinimumWidth: CGFloat {
        let toggle = max(toggleIcon + Self.togglePad, Self.toggleHit)
        let skip = skipIcon + Self.skipPad
        return capsulePadding * 2 + toggle * 2 + skip * 2 + playSide + Self.minSpacing * 4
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
    /// Поля капсулы-группы слева и справа.
    static let groupPadding: CGFloat = 4
    /// Самый малый зазор между группами.
    static let groupGap: CGFloat = 12
}

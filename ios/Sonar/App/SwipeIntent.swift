import CoreGraphics

/// Направление выбирается один раз по началу движения. Даже если палец
/// свернул в конце, закрытие шторки не должно превратиться в смену трека.
enum SwipeIntent: Equatable {
    case undecided, edge, carousel, sheet, blocked

    static let edgeWidth: CGFloat = 24

    mutating func begin(x: CGFloat, dx: CGFloat, dy: CGFloat, horizontal: Bool, vertical: Bool) {
        guard self == .undecided else { return }
        if abs(dx) > abs(dy) * 1.4 {
            self = x < Self.edgeWidth ? .edge : horizontal ? .carousel : .blocked
        } else if dy > abs(dx) * 1.2, vertical {
            self = .sheet
        } else {
            self = .blocked
        }
    }

    func canPresentPlayerSheet(dragging: Bool, presenting: Bool) -> Bool {
        self == .undecided && !dragging && !presenting
    }

    static func canPop(depth: Int, transitioning: Bool, presented: Bool) -> Bool {
        depth > 1 && !transitioning && !presented
    }
}

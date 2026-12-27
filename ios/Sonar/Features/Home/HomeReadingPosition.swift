import SwiftUI

/// Координаты внутри содержимого, поэтому обычная прокрутка не меняет словарь.
private struct HomeFrames: PreferenceKey {
    static let space = "home.feed"
    static let defaultValue: [HomeSectionID: CGRect] = [:]
    static func reduce(value: inout [HomeSectionID: CGRect], nextValue: () -> [HomeSectionID: CGRect]) {
        value.merge(nextValue(), uniquingKeysWith: { _, frame in frame })
    }
}

extension View {
    func homeSection(_ section: HomeSectionID) -> some View {
        background {
            GeometryReader { proxy in
                Color.clear.preference(key: HomeFrames.self,
                                       value: [section: proxy.frame(in: .named(HomeFrames.space))])
            }
        }
    }

    func homeContent() -> some View { coordinateSpace(name: HomeFrames.space) }

    func homeReadingPosition(_ scroll: Binding<ScrollPosition>) -> some View {
        modifier(HomeReadingPosition(scroll: scroll))
    }
}

struct HomeReadingAnchor {
    var frames: [HomeSectionID: CGRect] = [:]
    var offset: CGFloat = 0
    var scrolling = false

    mutating func refresh(_ next: [HomeSectionID: CGRect]) -> CGFloat? {
        defer { frames = next }
        guard !scrolling, offset > 0,
              let current = frames.first(where: { $0.value.minY <= offset && offset < $0.value.maxY }) else {
            return nil
        }
        let target: CGFloat
        if let new = next[current.key], new.height > 0 {
            // Сохраняем и сам раздел, и прочитанную часть внутри него.
            target = new.minY + min(offset - current.value.minY, max(0, new.height - 1))
        } else {
            // Исчез весь раздел. Привязываемся к соседнему уцелевшему разделу.
            let remaining = frames.filter { next[$0.key]?.height ?? 0 > 0 }
            let following = remaining.filter { $0.value.minY >= current.value.maxY }.min { $0.value.minY < $1.value.minY }
            guard let key = following?.key ?? remaining.max(by: { $0.value.minY < $1.value.minY })?.key,
                  let frame = next[key] else { return nil }
            target = frame.minY
        }
        guard abs(offset - target) >= 0.5 else { return nil }
        offset = target
        return target
    }
}

private struct HomeReadingPosition: ViewModifier {
    @Binding var scroll: ScrollPosition
    // Отсчёты пролистывания не должны перерисовывать ленту.
    private final class Position { var value = HomeReadingAnchor() }
    @State private var anchor = Position()

    func body(content: Content) -> some View {
        content
            .scrollPosition($scroll)
            .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, y in
                anchor.value.offset = y
            }
            .onScrollPhaseChange { _, phase in anchor.value.scrolling = phase != .idle }
            .onPreferenceChange(HomeFrames.self) { frames in
                if let target = anchor.value.refresh(frames) { scroll.scrollTo(y: target) }
            }
    }
}

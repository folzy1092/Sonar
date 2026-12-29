import SwiftUI
import UIKit

/// Реальный размер содержимого, а не количество строк: подсказки и длинные названия тоже занимают место.
struct PlaylistMenuContentHeight: PreferenceKey {
    static let defaultValue: CGFloat = 0
    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) {
        value = max(value, nextValue())
    }
}

/// Только прокрутка меню: не меняем appearance и не затрагиваем список позади него.
/// SwiftUI scrollBounceBehavior(.basedOnSize) разрешает резинку у длинных списков.
struct PlaylistMenuScrollBounds: UIViewRepresentable {
    func makeUIView(context: Context) -> Marker {
        let marker = Marker(frame: .zero)
        marker.isUserInteractionEnabled = false
        marker.isAccessibilityElement = false
        return marker
    }

    func updateUIView(_ uiView: Marker, context: Context) { uiView.refresh() }
    static func dismantleUIView(_ uiView: Marker, coordinator: ()) { uiView.detach() }

    final class Marker: UIView {
        private weak var boundedScroll: UIScrollView?
        private var originalBounce: Bool?
        private var active = true

        override func didMoveToSuperview() { super.didMoveToSuperview(); refresh() }
        override func didMoveToWindow() { super.didMoveToWindow(); refresh() }
        override func layoutSubviews() { super.layoutSubviews(); refresh() }

        func refresh() {
            guard active else { return }
            // Маркер внутри content, поэтому берём только ближайшую прокрутку.
            var ancestor = superview
            while let view = ancestor, !(view is UIScrollView) { ancestor = view.superview }
            let scroll = ancestor as? UIScrollView
            if boundedScroll !== scroll {
                restore()
                boundedScroll = scroll
                originalBounce = scroll?.bounces
            }
            if scroll?.bounces == true { scroll?.bounces = false }
        }

        func detach() { active = false; restore() }

        private func restore() {
            if let originalBounce { boundedScroll?.bounces = originalBounce }
            boundedScroll = nil
            originalBounce = nil
        }
    }
}

/// Меню принадлежит конкретному открытию плейлиста. Когда экран ушел или выбрано
/// действие, прежний обработчик не может закрыть новое меню либо повторить действие.
@MainActor @Observable
final class PlaylistMenuPresenter {
    struct Entry {
        let id: UUID
        let makeSheet: @MainActor () -> PlaylistSheet
    }

    private(set) var entry: Entry?

    func present(id: UUID, makeSheet: @escaping @MainActor () -> PlaylistSheet) {
        entry = Entry(id: id, makeSheet: makeSheet)
    }

    @discardableResult
    func close(id: UUID, then action: @MainActor () -> Void = {}) -> Bool {
        guard entry?.id == id else { return false }
        entry = nil
        action()
        return true
    }
}

/// Поверх вкладки и мини-плеера. Прозрачная область перехватывает нажатие, но
/// не рисует подложку. Без отдельного системного контроллера сам плейлист не меняет размер.
struct PlaylistMenuPanel<Content: View>: View {
    let preferredHeight: CGFloat
    let close: () -> Void
    @ViewBuilder let content: () -> Content
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(SettingsStore.self) private var settings
    @AccessibilityFocusState private var handleFocused: Bool
    @State private var expanded = false
    @State private var measuredContentHeight: CGFloat = 0

    static var handleHeight: CGFloat { 44 }

    static func height(available: CGFloat, preferred: CGFloat, content: CGFloat, expanded: Bool) -> CGFloat {
        let maximum = max(0, available)
        // Пока первая раскладка не измерена, сохраняем первоначальную высоту.
        let natural = content > 0 ? content + handleHeight : maximum
        let limit = expanded ? maximum : min(preferred, maximum)
        return max(0, min(natural, limit))
    }

    var body: some View {
        GeometryReader { proxy in
            let available = max(0, proxy.size.height - 8)
            let collapsedHeight = Self.height(available: available, preferred: preferredHeight,
                                              content: measuredContentHeight, expanded: false)
            let expandedHeight = Self.height(available: available, preferred: preferredHeight,
                                             content: measuredContentHeight, expanded: true)
            ZStack(alignment: .bottom) {
                Color.clear
                    .contentShape(Rectangle())
                    .ignoresSafeArea(.container)
                    .onTapGesture(perform: close)
                    .accessibilityHidden(true)

                VStack(spacing: 0) {
                    Button(action: close) {
                        Capsule().fill(Theme.textSecondary)
                            .frame(width: 36, height: 5)
                            .frame(maxWidth: .infinity, minHeight: Self.handleHeight)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(t("Закрыть"))
                    .accessibilityFocused($handleFocused)
                    .keyboardShortcut(.cancelAction)
                    .simultaneousGesture(DragGesture(minimumDistance: 15).onEnded { drag in
                        let y = drag.translation.height
                        guard abs(y) > abs(drag.translation.width) else { return }
                        if y > 36 {
                            if expanded, expandedHeight > collapsedHeight { expanded = false } else { close() }
                        } else if y < -36, expandedHeight > collapsedHeight {
                            expanded = true
                        }
                    })
                    content()
                }
                .frame(maxWidth: .infinity)
                .frame(height: expanded ? expandedHeight : collapsedHeight)
                .onPreferenceChange(PlaylistMenuContentHeight.self) { height in
                    if height > 0 { measuredContentHeight = height }
                }
                .contentShape(Rectangle())
                .background {
                    UnevenRoundedRectangle(topLeadingRadius: 30, topTrailingRadius: 30)
                        .fill(Theme.background)
                        .ignoresSafeArea(.container, edges: .bottom)
                }
                .animation(reduceMotion || !settings.bool(LookKey.animations) ? nil : Motion.spring, value: expanded)
                .accessibilityAction(.escape, close)
                .onAppear { handleFocused = true }
            }
            .frame(width: proxy.size.width, height: proxy.size.height, alignment: .bottom)
        }
    }
}

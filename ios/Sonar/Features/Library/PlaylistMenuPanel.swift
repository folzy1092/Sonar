import SwiftUI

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

    var body: some View {
        GeometryReader { proxy in
            let available = max(0, proxy.size.height - 8)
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
                            .frame(maxWidth: .infinity, minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(t("Закрыть"))
                    .accessibilityFocused($handleFocused)
                    .keyboardShortcut(.cancelAction)
                    .simultaneousGesture(DragGesture(minimumDistance: 15).onEnded { drag in
                        if drag.translation.height > 36 {
                            if expanded { expanded = false } else { close() }
                        } else if drag.translation.height < -36, preferredHeight < available {
                            expanded = true
                        }
                    })
                    content()
                }
                .frame(maxWidth: .infinity)
                .frame(height: expanded ? available : min(preferredHeight, available))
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

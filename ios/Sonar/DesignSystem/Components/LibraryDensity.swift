import SwiftUI

/// Локальная плотность треков. Размер области нажатия и масштаб шрифта от неё не зависят.
enum LibraryDensity: String, CaseIterable, Sendable {
    case compact, regular, spacious

    var minHeight: CGFloat {
        switch self {
        case .compact: Ctl.l
        case .regular: Ctl.l + Sp.s2
        case .spacious: Ctl.l + Sp.s4 + Sp.s1
        }
    }

    @MainActor var title: String {
        switch self {
        case .compact: t("Компактно")
        case .regular: t("Обычно")
        case .spacious: t("Свободно")
        }
    }

    var icon: IconName {
        switch self {
        case .compact: .listCollapse
        case .regular: .listCheck
        case .spacious: .listExpand
        }
    }
}

extension EnvironmentValues {
    @Entry var libraryDensity = LibraryDensity.regular
}

#if os(iOS)
/// Список видимых целей SwiftUI может отставать от фактической прокрутки на кадр.
/// Храним точное вхождение только на верхней границе, без обновления на каждый пиксель.
@MainActor @Observable
private final class LibraryAlignment<ID: Hashable & Sendable> {
    var top: ID?
    var requested: ID?
}
#endif

struct LibraryRowAnchor<ID: Hashable & Sendable>: ViewModifier {
    let id: ID
    #if os(iOS)
    @Environment(LibraryAlignment<ID>.self) private var alignment: LibraryAlignment<ID>?
    #endif

    func body(content: Content) -> some View {
        #if os(iOS)
        content
            .onGeometryChange(for: CGFloat?.self) { proxy in
                abs(proxy.frame(in: .scrollView).minY) < 1 ? proxy.size.height : nil
            } action: { height in
                if height != nil {
                    alignment?.top = id
                    alignment?.requested = nil
                } else if alignment?.top == id {
                    alignment?.top = nil
                }
            }
            .onDisappear {
                if alignment?.top == id { alignment?.top = nil }
            }
        #else
        content
        #endif
    }
}

/// Якорь живёт у прокрутки, не у всего экрана. На плейлисте это PlaylistSpot,
/// а не ref, поэтому вторая копия песни не переезжает к первой.
struct LibraryList<ID: Hashable & Sendable>: ViewModifier {
    @State private var firstVisible: ID?
    #if os(iOS)
    @State private var alignment = LibraryAlignment<ID>()
    @State private var position = ScrollPosition(idType: ID.self)
    @State private var belowStart = false
    @State private var pending: ID?
    @State private var displayed: LibraryDensity?
    #endif
    @AppStorage(LookKey.libraryDensity) private var density = LibraryDensity.regular

    func body(content: Content) -> some View {
        #if os(iOS)
        content
            .scrollPosition($position, anchor: .top)
            .onScrollGeometryChange(for: Bool.self) { $0.contentOffset.y + $0.contentInsets.top > 0.5 } action: { _, scrolled in
                belowStart = scrolled
            }
            // Между строками сохраняем прежнее правило видимости наполовину.
            .onScrollTargetVisibilityChange(idType: ID.self, threshold: 0.5) { ids in
                firstVisible = ids.first
            }
            .onScrollPhaseChange { _, phase in
                if phase == .tracking || phase == .interacting {
                    pending = nil
                    alignment.requested = nil
                }
            }
            .onChange(of: density, initial: true) {
                pending = belowStart ? (alignment.top ?? alignment.requested ?? firstVisible) : nil
                displayed = density
            }
            .onScrollGeometryChange(for: CGFloat.self) { $0.contentSize.height } action: { _, _ in
                // Дожидаемся новой геометрии. До пересчёта высоты SwiftUI привязывает старую строку.
                if let row = pending {
                    pending = nil
                    // Между уходом старой строки и первым кадром новой SwiftUI
                    // ещё может сообщать индекс из предыдущей раскладки.
                    alignment.requested = row
                    position.scrollTo(id: row, anchor: .top)
                }
            }
            .environment(alignment)
            .environment(\.libraryDensity, displayed ?? density)
        #else
        // На macOS привязку при изменении высоты выполняет сама прокрутка.
        content
            .scrollPosition(id: $firstVisible, anchor: .top)
            .environment(\.libraryDensity, density)
        #endif
    }
}

struct LibraryDensityPicker: View {
    @AppStorage(LookKey.libraryDensity) private var density = LibraryDensity.regular

    var body: some View {
        Picker(t("Плотность списка"), selection: $density) {
            ForEach(LibraryDensity.allCases, id: \.self) { item in
                Text(item.title).tag(item)
            }
        }
        .pickerStyle(.menu)
    }
}

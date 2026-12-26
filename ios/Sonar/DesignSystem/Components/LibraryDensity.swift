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

/// Якорь живёт у прокрутки, не у всего экрана. На плейлисте это PlaylistSpot,
/// а не ref, поэтому вторая копия песни не переезжает к первой.
struct LibraryList<ID: Hashable & Sendable>: ViewModifier {
    @State private var firstVisible: ID?
    @AppStorage(LookKey.libraryDensity) private var density = LibraryDensity.regular

    func body(content: Content) -> some View {
        content
            .scrollPosition(id: $firstVisible, anchor: .top)
            .environment(\.libraryDensity, density)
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

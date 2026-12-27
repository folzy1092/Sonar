import SwiftUI

/// На широком iPad вкладки занимают левую колонку. У каждой прежний стек.
struct TabletSidebar: View {
    let selection: Tab
    let activate: @MainActor (Tab) -> Void

    var body: some View {
        ViewThatFits(in: .vertical) {
            tabs.fixedSize(horizontal: false, vertical: true)
            ScrollView { tabs }
        }
        .frame(maxHeight: .infinity, alignment: .top)
        .background(Theme.card.ignoresSafeArea())
    }

    private var tabs: some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            ForEach(Tab.allCases) { tab in
                let selected = selection == tab
                Button { activate(tab) } label: {
                    HStack(spacing: Sp.s3) {
                        SonarIcon(tab.icon, filled: selected, size: 24)
                        Text(t(tab.title)).sonarFont(.body, weight: selected ? .semibold : .regular)
                            .multilineTextAlignment(.leading)
                            .fixedSize(horizontal: false, vertical: true)
                        Spacer(minLength: 0)
                    }
                    .foregroundStyle(selected ? Theme.text : Theme.textSecondary)
                    .padding(.horizontal, Sp.s3)
                    .padding(.vertical, Sp.s2)
                    .frame(minHeight: Ctl.l)
                    .background(selected ? Theme.text.opacity(0.09) : Color.clear,
                                in: RoundedRectangle(cornerRadius: Sp.s3))
                    .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle(scale: 0.98))
                .accessibilityAddTraits(selected ? .isSelected : [])
                .keyboardShortcut(tab.shortcut, modifiers: .command)
                .onboardingTip(tab.tipID)
            }
        }
        .padding(Sp.s3)
    }
}

extension Tab {
    var shortcut: KeyEquivalent {
        switch self {
        case .home: "1"
        case .library: "2"
        case .search: "3"
        case .profile: "4"
        }
    }
}

enum TabletLayout {
    /// При смене размера сохраняем хотя бы 500 pt для открытого экрана.
    /// Крупному тексту оставляем больше места под подписи вкладок.
    static func sidebarWidth(window: CGFloat, tablet: Bool, regular: Bool, largeText: Bool) -> CGFloat {
        let preferred: CGFloat = largeText ? 304 : 232
        guard tablet, regular, window.isFinite, window >= preferred + 500 else { return 0 }
        return preferred
    }
}

struct TabletColumns<Content: View>: View {
    let width: CGFloat
    let selection: Tab
    let activate: @MainActor (Tab) -> Void
    @ViewBuilder let content: Content

    var body: some View {
        HStack(spacing: 0) {
            if width > 0 {
                TabletSidebar(selection: selection, activate: activate)
                    .frame(width: width)
            }
            // Область справа всегда находится на одном месте в дереве SwiftUI.
            // Ни стек пути, ни представленный лист, ни ScrollView не создаются заново.
            content.frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }
}

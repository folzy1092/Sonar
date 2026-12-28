import SwiftUI

struct BlendSettingsCard: View {
    private enum Pick: String, Identifiable {
        case kind
        var id: String { rawValue }
    }

    @Environment(SettingsStore.self) private var settings
    @Environment(PlaybackEngine.self) private var engine
    @State private var picker: Pick?

    var body: some View {
        let opts = engine.settings()
        PlayerCard(title: t("Сведение")) {
            PlayerPickRow(title: t("Вид сведения"), value: t(BlendView.kindText(opts.type).name),
                          icon: Self.icon(opts.type)) { picker = .kind }
            hint(t(BlendView.kindText(opts.type).about))
        }
        .choiceSheet(item: $picker, height: { _ in ChoiceSheet.height(BlendPrefs.types.count, subtitles: true) }) { _ in
            ChoiceSheet(title: t("Вид сведения"), items: Self.kindItems, selected: opts.type.rawValue) {
                settings.set("audio.blend_type", .string($0))
            }
        }
    }

    private static var kindItems: [ChoiceItem] {
        BlendPrefs.types.map {
            ChoiceItem(id: $0.rawValue, icon: icon($0), title: t(BlendView.kindText($0).name),
                       subtitle: t(BlendView.kindText($0).about))
        }
    }

    private static func icon(_ type: BlendType) -> IconName {
        switch type {
        case .auto: .crossfade
        case .bass: .volume
        case .filter: .filter
        case .echo: .waveLine
        case .smooth: .wave
        case .drop: .bolt
        }
    }

    private func hint(_ text: String) -> some View {
        Text(text)
            .sonarFont(.meta)
            .foregroundStyle(Theme.textTertiary)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, 22)
            .padding(.top, -10)
            .padding(.bottom, 12)
            .contentTransition(.opacity)
    }
}

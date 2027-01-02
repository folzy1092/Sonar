import SwiftUI

struct BlendSettingsCard: View {
    private enum Pick: String, Identifiable {
        case kind
        var id: String { rawValue }
    }

    @Environment(SettingsStore.self) private var settings
    @Environment(PlaybackEngine.self) private var engine
    @State private var picker: Pick?
    @AppStorage("audio.blend_airpods_prime") private var airPodsPrime = false
    @AppStorage("audio.handoff_probe") private var handoffProbe = 0

    private var probeControl: some View {
        VStack(alignment: .leading, spacing: 5) {
            Picker(t("Проверка звука Bluetooth"), selection: $handoffProbe) {
                Text(t("Выключено")).tag(0)
                Text(t("Перемотка на текущую позицию")).tag(1)
                Text(t("Без varispeed на 3 секунды")).tag(2)
                Text(t("Без обработки на 3 секунды")).tag(3)
            }
            .pickerStyle(.menu)
            if handoffProbe != 0 {
                Text(airPodsPrime ? t("Для проверки выключи подготовку звука для AirPods.") :
                     t("После сведения на скорости 1× возможна пауза или смена громкости. Начни с тихого звука."))
                    .font(.footnote)
            }
        }
    }

    var inline = false

    var body: some View {
        let opts = engine.settings()
        if inline {
            VStack(alignment: .leading, spacing: 8) {
                Text(t("Вид сведения"))
                    .sonarFont(.small, weight: .semibold)
                    .foregroundStyle(Theme.textSecondary)
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 3), spacing: 8) {
                    ForEach(BlendPrefs.types, id: \.self) { type in
                        let selected = opts.type == type
                        Button {
                            guard AudioTransitionControls.mode(in: settings) == .blend,
                                  !RemoteFlags.shared.isOff(RemoteFlags.blend),
                                  !SonarDeep.locked(SonarDeep.mine()) else { return }
                            withAnimation(Motion.spring) {
                                settings.set("audio.blend_type", .string(type.rawValue))
                            }
                            Haptics.select()
                        } label: {
                            Text(t(BlendView.kindText(type).name))
                                .sonarFont(.small, weight: .semibold)
                                .multilineTextAlignment(.center)
                                .fixedSize(horizontal: false, vertical: true)
                                .padding(.horizontal, 6)
                                .padding(.vertical, 7)
                                .frame(maxWidth: .infinity, minHeight: 44)
                                .foregroundStyle(selected ? Theme.accentInk : Theme.text)
                                .background(selected ? Theme.accent : Theme.plate, in: Capsule())
                        }
                        .buttonStyle(PressableStyle(scale: 0.94))
                        .accessibilityAddTraits(selected ? .isSelected : [])
                        .accessibilityHint(t(BlendView.kindText(type).about))
                    }
                }
                probeControl
            }
            .padding(14)
            .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        } else {
            pickerCard(opts)
        }
    }

    private func pickerCard(_ opts: BlendSettings) -> some View {
        PlayerCard(title: t("Сведение")) {
            PlayerPickRow(title: t("Вид сведения"), value: t(BlendView.kindText(opts.type).name),
                          icon: Self.icon(opts.type)) { picker = .kind }
            hint(t(BlendView.kindText(opts.type).about))
            PlayerToggleRow(icon: .volume, title: t("Подготовка звука для AirPods"),
                            subtitle: t("При пропаже звука при сведении. Коротко запускает следующий трек без звука перед переходом."),
                            isOn: $airPodsPrime)
            probeControl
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

import SwiftUI

enum PlayerSoundSection: CaseIterable {
    case equalizer, blend

    var title: String {
        switch self {
        case .equalizer: "Эквалайзер"
        case .blend: "Сведение"
        }
    }
}

/// Состояние только текущего показа. Открытие и переключение раздела не меняют настройки звука.
struct PlayerSoundPanelState {
    var isPresented = false
    var selection: PlayerSoundSection = .equalizer

    mutating func open() {
        selection = .equalizer
        isPresented = true
    }
}

/// Одна шторка: переключатель остаётся сверху, прокручивается сам выбранный раздел.
/// Не прячем оба экрана через opacity: уход с эквалайзера завершает удержание пресета.
struct PlayerSoundPanel: View {
    @Binding var selection: PlayerSoundSection

    var body: some View {
        VStack(spacing: 0) {
            SystemSegments(
                options: PlayerSoundSection.allCases.map { .init(id: $0, title: t($0.title)) },
                selection: $selection
            )
            .padding(.horizontal, Theme.gutter)
            .padding(.top, 24)
            switch selection {
            case .equalizer: EqualizerSheet(embeddedInSoundPanel: true)
            case .blend: BlendSheet()
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
    }
}

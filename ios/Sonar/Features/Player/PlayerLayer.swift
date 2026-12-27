import SwiftUI

extension View {
    /// Отдельный слой над настоящим стеком вкладки: сдвиг плеера открывает ту же страницу
    /// с той же прокруткой. Предыдущий экран не получает нажатия и фокус VoiceOver.
    func playerLayer<Player: View>(isPresented: Bool, animations: Bool,
                                   @ViewBuilder player: @escaping () -> Player) -> some View {
        modifier(PlayerLayer(isPresented: isPresented, animations: animations, player: player))
    }
}

private struct PlayerLayer<Player: View>: ViewModifier {
    let isPresented: Bool
    let animations: Bool
    let player: () -> Player
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func body(content: Content) -> some View {
        content
            .disabled(isPresented)
            .allowsHitTesting(!isPresented)
            .accessibilityHidden(isPresented)
            .overlay {
                // ZStack не снимается при закрытии: transition заканчивается поверх исходной страницы.
                ZStack {
                    if isPresented {
                        player()
                            .accessibilityAddTraits(.isModal)
                            .transition(reduceMotion || !animations ? .opacity : .move(edge: .bottom))
                    }
                }
                .animation(reduceMotion || !animations ? Motion.quick : Motion.spring, value: isPresented)
            }
    }
}

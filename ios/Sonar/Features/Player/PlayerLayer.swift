import SwiftUI

extension View {
    /// Отдельный слой над настоящим стеком вкладки: сдвиг плеера открывает ту же страницу
    /// с той же прокруткой. Предыдущий экран не получает нажатия и фокус VoiceOver.
    func playerLayer<Player: View>(isPresented: Bool, animations: Bool, artworkTransition: Bool = false,
                                   @ViewBuilder player: @escaping () -> Player) -> some View {
        modifier(PlayerLayer(isPresented: isPresented, animations: animations, artworkTransition: artworkTransition, player: player))
    }
}

private struct PlayerLayer<Player: View>: ViewModifier {
    let isPresented: Bool
    let animations: Bool
    let artworkTransition: Bool
    // Обложка уже движется из мини-плеера. Оставляем точку назначения неподвижной.
    private var transition: AnyTransition {
        guard animations else { return .identity }
        if reduceMotion { return .opacity }
        if VisualBeta.enabled && artworkTransition { return .opacity }
        if artworkTransition { return .asymmetric(insertion: .opacity, removal: .move(edge: .bottom)) }
        return .move(edge: .bottom)
    }

    private var transitionAnimation: Animation? {
        guard animations else { return nil }
        if reduceMotion { return Motion.quick }
        if VisualBeta.enabled && artworkTransition { return .easeInOut(duration: isPresented ? 0.26 : 0.21) }
        if artworkTransition { return .easeOut(duration: isPresented ? 0.2 : 0.24) }
        return Motion.spring
    }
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
                            .transition(transition)
                    }
                }
                .animation(transitionAnimation, value: isPresented)
            }
    }
}

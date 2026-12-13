import SwiftUI
import UIKit

/// Оформление профиля, заданное на ПК (`profile.color`, `profile.background`; `docs/SETTINGS.md`): iPhone его читает
/// и показывает, редактора здесь нет. Нет картинки и цвета — страница как была, без своего фона.
/// **Цвета — как `PROFILE_COLORS` в `windows/src/lib/profile-look.ts`: менять в обоих местах.**
enum ProfileLook {
    static let colors: [String: (r: Double, g: Double, b: Double)] = [
        "red": (1.000, 0.353, 0.373), "orange": (1.000, 0.624, 0.263), "yellow": (1.000, 0.824, 0.247),
        "lime": (0.639, 0.902, 0.208), "green": (0.180, 0.800, 0.443), "teal": (0.133, 0.827, 0.773),
        "blue": (0.298, 0.553, 1.000), "violet": (0.545, 0.361, 0.965), "pink": (0.957, 0.447, 0.714),
        "white": (0.957, 0.957, 0.961),
    ]

    /// Цвет профиля по id; пусто или неизвестное — nil (берётся цвет темы).
    static func color(_ id: String) -> Color? {
        colors[id].map { Color(red: $0.r, green: $0.g, blue: $0.b) }
    }
}

/// Фон профиля: картинка из оформления, затемнённая и растворяющаяся в фон приложения к низу шапки.
/// Картинка разбирается один раз на значение (строка data URL большая).
struct ProfileBackdrop: View {
    @Environment(SettingsStore.self) private var settings

    var body: some View {
        let raw = settings.string(LookKey.profileBackground)
        if let image = ProfileBackdropCache.image(for: raw) {
            GeometryReader { proxy in
                Image(uiImage: image)
                    .resizable()
                    .scaledToFill()
                    .frame(width: proxy.size.width, height: 360)
                    .clipped()
                    .blur(radius: 6)
                    .overlay(Color.black.opacity(Theme.isLight ? 0.25 : 0.5))
                    .mask(LinearGradient(stops: [.init(color: .black, location: 0.45), .init(color: .clear, location: 1)],
                                         startPoint: .top, endPoint: .bottom))
                    .frame(maxHeight: .infinity, alignment: .top)
            }
            .ignoresSafeArea()
            .allowsHitTesting(false)
            .accessibilityHidden(true)
            .transition(.opacity)
        }
    }
}

@MainActor
private enum ProfileBackdropCache {
    private static var last: (key: String, image: UIImage?)?

    static func image(for dataURL: String) -> UIImage? {
        if dataURL.isEmpty { return nil }
        if let last, last.key == dataURL { return last.image }
        let image = LocalProfile.imageData(dataURL).flatMap(UIImage.init(data:))
        last = (dataURL, image)
        return image
    }
}

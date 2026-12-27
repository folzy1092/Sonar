import Foundation

/// Короткий переход по реальным рамкам в общей системе координат. Вторая часть
/// может стартовать из текущей точки первой, если мини-плеер открыли сразу.
struct CoverFlight: Equatable {
    enum Target { case mini, player }

    struct Key: Equatable {
        let ref: String
        let generation: Int
    }

    struct Frame: Equatable {
        let rect: CGRect
        let radius: CGFloat

        var usable: Bool {
            rect.minX.isFinite && rect.minY.isFinite && rect.width.isFinite && rect.height.isFinite &&
                rect.width > 1 && rect.height > 1 && radius.isFinite && radius >= 0
        }
    }

    struct Sample: Equatable {
        let frame: Frame
        let opacity: Double
    }

    let id = UUID()
    let key: Key
    let origin: Frame
    let target: Target
    let began: TimeInterval
    var duration: TimeInterval { target == .mini ? 0.26 : 0.34 }

    init?(key: Key, from origin: Frame, to target: Target, now: TimeInterval, enabled: Bool) {
        guard enabled, origin.usable, !key.ref.isEmpty, now.isFinite else { return nil }
        self.key = key
        self.origin = origin
        self.target = target
        self.began = now
    }

    func sample(at now: TimeInterval, key current: Key?, landing: Frame?, viewport: CGRect) -> Sample? {
        let progress = (now - began) / duration
        guard current == key, progress >= 0, progress <= 1, let landing, landing.usable,
              viewport.intersects(origin.rect), viewport.intersects(landing.rect) else { return nil }
        let p = CGFloat(progress * progress * (3 - 2 * progress))
        func mix(_ from: CGFloat, _ to: CGFloat) -> CGFloat { from + (to - from) * p }
        let a = origin.rect, b = landing.rect
        let rect = CGRect(x: mix(a.minX,b.minX), y: mix(a.minY,b.minY),
                          width: mix(a.width,b.width), height: mix(a.height,b.height))
        let frame = Frame(rect: rect, radius: mix(origin.radius,landing.radius))
        // Поверх большого фона быстро отдать место уже видимым кнопкам и подписям.
        let fadeAt = target == .mini ? 0.8 : 0.54
        return Sample(frame: frame, opacity: min(1, (1 - progress) / (1 - fadeAt)))
    }
}

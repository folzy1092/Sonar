import SwiftUI

/// Геометрию запоминаем без публикации каждого сдвига в SwiftUI.
@MainActor final class CoverPosition {
    private(set) var rect = CGRect.zero
    private weak var transit: CoverTransit?
    private var flightID: UUID?
    private var initial = CGPoint.zero

    func watch(_ transit: CoverTransit) {
        self.transit = transit
        flightID = transit.active?.flight.id
        initial = rect.origin
    }

    func move(to frame: CGRect) {
        rect = frame
        guard let transit, let flightID, transit.active?.flight.id == flightID else { return }
        if hypot(frame.minX - initial.x, frame.minY - initial.y) > 10 {
            transit.cancel()
            self.transit = nil
        }
    }
}

@MainActor @Observable final class CoverTransit {
    struct Endpoint: Equatable {
        let ref: String
        let frame: CoverFlight.Frame
    }
    struct Active {
        let flight: CoverFlight
        let image: UIImage
    }

    @ObservationIgnored var mini: Endpoint?
    @ObservationIgnored var player: Endpoint?
    @ObservationIgnored var viewport = CGRect.zero
    private(set) var active: Active?

    static var now: TimeInterval { ProcessInfo.processInfo.systemUptime }

    func cancel() { if active != nil { active = nil } }

    func frame(_ target: CoverFlight.Target, ref: String) -> CoverFlight.Frame? {
        let endpoint = target == .mini ? mini : player
        return endpoint?.ref == ref ? endpoint?.frame : nil
    }

    func start(_ track: Track, generation: Int, from origin: CoverFlight.Frame, to target: CoverFlight.Target,
               scale: CGFloat) {
        let key = CoverFlight.Key(ref: track.ref, generation: generation)
        let time = Self.now
        let prior = active
        cancel()
        let continuing = target == .player && prior?.flight.target == .mini && prior?.flight.key == key
        let sample = continuing ? prior?.flight.sample(at: time, key: key, landing: origin, viewport: viewport) : nil
        guard let url = CoverImage.source(track.coverURL), origin.usable, viewport.intersects(origin.rect),
              let flight = CoverFlight(key: key, from: sample?.frame ?? origin, to: target, now: time, enabled: true) else { return }
        let px = CoverSize.neededPx(max(origin.rect.width, origin.rect.height), scale: scale)
        // Анимация не запускает загрузку изображения и не убирает исходную строку.
        guard let image = (continuing ? prior?.image : nil) ?? ImageLoader.shared.cached(url, px: px)
            ?? ImageLoader.shared.cached(url, px: CoverImage.rowPx) else { return }
        active = Active(flight: flight, image: image)
    }
}

extension EnvironmentValues {
    @Entry var coverTransit: CoverTransit?
}

extension View {
    func coverDestination(_ target: CoverFlight.Target, ref: String?, radius: CGFloat, inset: CGFloat = 0) -> some View {
        modifier(CoverDestination(target: target, ref: ref, radius: radius, inset: inset))
    }
}

private struct CoverDestination: ViewModifier {
    let target: CoverFlight.Target
    let ref: String?
    let radius: CGFloat
    let inset: CGFloat
    @Environment(\.coverTransit) private var transit
    @State private var last: CoverTransit.Endpoint?

    func body(content: Content) -> some View {
        content
            .onGeometryChange(for: CoverTransit.Endpoint?.self) { proxy in
                guard let ref else { return nil }
                let rect = proxy.frame(in: .global).insetBy(dx: inset, dy: inset)
                return .init(ref: ref, frame: .init(rect: rect, radius: radius))
            } action: { endpoint in
                clear()
                last = endpoint
                update()
            }
            .onChange(of: transit != nil, initial: true) { _, _ in update() }
            .onDisappear { clear() }
    }

    private func update() {
        guard let last else { return }
        if target == .mini { transit?.mini = last } else { transit?.player = last }
    }

    private func clear() {
        if target == .mini, transit?.mini == last { transit?.mini = nil }
        if target == .player, transit?.player == last { transit?.player = nil }
    }
}

struct CoverFlightLayer: ViewModifier {
    let open: Bool
    let enabled: Bool
    @Environment(PlaybackEngine.self) private var engine
    @Environment(\.displayScale) private var scale
    @Environment(\.accessibilityReduceMotion) private var reduced
    @Environment(\.scenePhase) private var phase
    @State private var transit = CoverTransit()

    private var allowed: Bool { enabled && !reduced && phase == .active && !RemoteControl.shared.isActive }
    private var key: CoverFlight.Key? {
        engine.current.map { .init(ref: $0.ref, generation: engine.timelineGeneration) }
    }

    func body(content: Content) -> some View {
        content
            .environment(\.coverTransit, allowed ? transit : nil)
            .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { rect in
                if transit.viewport != rect { transit.cancel(); transit.viewport = rect }
            }
            .onChange(of: open) { _, value in
                guard allowed, value || VisualBeta.enabled, let track = engine.current,
                      let origin = transit.frame(value ? .mini : .player, ref: track.ref) else { transit.cancel(); return }
                transit.start(track, generation: engine.timelineGeneration, from: origin,
                              to: value ? .player : .mini, scale: scale)
            }
            .onChange(of: allowed) { _, value in if !value { transit.cancel() } }
            .onChange(of: ListeningSession.current) { _, _ in transit.cancel() }
            .onChange(of: key) { _, current in if transit.active?.flight.key != current { transit.cancel() } }
            .overlay {
                if allowed, let active = transit.active {
                    CoverFlightOverlay(active: active, transit: transit, key: key)
                        .id(active.flight.id)
                        .allowsHitTesting(false)
                        .accessibilityHidden(true)
                        .transition(.identity)
                        .transaction { $0.animation = nil }
                }
            }
    }
}

private struct CoverFlightOverlay: View {
    let active: CoverTransit.Active
    let transit: CoverTransit
    let key: CoverFlight.Key?

    var body: some View {
        let flight = active.flight
        TimelineView(.animation(minimumInterval: 1 / 60)) { _ in
            let viewport = transit.viewport
            let endpoint = transit.frame(flight.target, ref: flight.key.ref)
            if let sample = flight.sample(at: CoverTransit.now, key: key, landing: endpoint, viewport: viewport) {
                let rect = sample.frame.rect
                Image(uiImage: active.image).resizable().scaledToFill()
                    .frame(width: rect.width, height: rect.height)
                    .clipShape(RoundedRectangle(cornerRadius: sample.frame.radius, style: .continuous))
                    .opacity(sample.opacity)
                    .position(x: rect.midX - viewport.minX, y: rect.midY - viewport.minY)
            }
        }
        .task {
            try? await Task.sleep(for: .seconds(flight.duration))
            if !Task.isCancelled, transit.active?.flight.id == flight.id { transit.cancel() }
        }
    }
}

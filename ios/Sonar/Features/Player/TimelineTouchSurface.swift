import SwiftUI
import UIKit
import UIKit.UIGestureRecognizerSubclass

/// Сенсорная поверхность отдельно от рисунка полосы и ее accessibility.
/// Tap и drag — один распознаватель: второй seek на отпускании невозможен.
struct TimelineTouchSurface: UIViewRepresentable {
    struct Actions {
        let playback: @MainActor () -> RelativeTimelineScrub.Playback?
        let preview: @MainActor (Double?) -> Void
        let seek: @MainActor (Double, RelativeTimelineScrub.Key) -> Void
    }

    let actions: Actions

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> UIView {
        let view = UIView()
        view.backgroundColor = .clear
        view.isAccessibilityElement = false
        view.isMultipleTouchEnabled = true
        view.addGestureRecognizer(context.coordinator.recognizer)
        return view
    }

    func updateUIView(_ uiView: UIView, context: Context) {
        context.coordinator.recognizer.actions = actions
    }

    @MainActor
    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        lazy var recognizer: TimelineTouchRecognizer = {
            let recognizer = TimelineTouchRecognizer(target: self, action: #selector(deliver(_:)))
            recognizer.delegate = self
            return recognizer
        }()

        func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer,
                               shouldBeRequiredToFailBy otherGestureRecognizer: UIGestureRecognizer) -> Bool {
            // На пульте системный ScrollView ждет определения направления
            // на самой полосе: вертикаль проваливает распознаватель уже за 8 pt.
            guard let scroll = otherGestureRecognizer.view as? UIScrollView,
                  let surface = gestureRecognizer.view else { return false }
            return otherGestureRecognizer === scroll.panGestureRecognizer && surface.isDescendant(of: scroll)
        }

        @objc private func deliver(_ recognizer: TimelineTouchRecognizer) {
            recognizer.deliver()
        }
    }
}

@MainActor
final class TimelineTouchRecognizer: UIGestureRecognizer {
    var actions: TimelineTouchSurface.Actions?
    private weak var touch: UITouch?
    private var scrub: RelativeTimelineScrub?
    private var pending: RelativeTimelineScrub.Result = .none

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
        guard touch == nil, touches.count == 1, let touch = touches.first, let view,
              let playback = actions?.playback() else {
            reject()
            return
        }
        let p = touch.location(in: view)
        guard let scrub = RelativeTimelineScrub(playback: playback, width: Double(view.bounds.width),
                                               x: Double(p.x), y: Double(p.y), timestamp: touch.timestamp) else {
            reject()
            return
        }
        self.touch = touch
        self.scrub = scrub
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent) {
        if let touch, touches.contains(touch) { sample(touch, ended: false) }
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent) {
        if let touch, touches.contains(touch) { sample(touch, ended: true) }
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent) {
        reject()
    }

    override func reset() {
        super.reset()
        touch = nil
        scrub = nil
        pending = .none
    }

    private func sample(_ touch: UITouch, ended: Bool) {
        guard let view, var scrub else {
            reject()
            return
        }
        let p = touch.location(in: view)
        pending = scrub.sample(x: Double(p.x), y: Double(p.y), timestamp: touch.timestamp,
                               key: actions?.playback()?.key, ended: ended)
        self.scrub = scrub
        switch pending {
        case .none:
            break
        case .reject:
            // Вертикаль не должна мешать родительскому жесту/прокрутке.
            reject()
        case .preview:
            state = state == .possible ? .began : .changed
        case .commit:
            state = .ended
        }
    }

    private func reject() {
        switch state {
        case .possible:
            _ = scrub?.cancel()
            pending = .reject
            state = .failed
        case .began, .changed:
            _ = scrub?.cancel()
            pending = .reject
            state = .cancelled
        default:
            break
        }
    }

    func deliver() {
        let event = pending
        pending = .none
        if state == .cancelled {
            actions?.preview(nil)
            return
        }
        guard let actions, let scrub, actions.playback()?.key == scrub.playback.key else {
            actions?.preview(nil)
            return
        }
        switch event {
        case let .preview(position):
            actions.preview(position)
        case let .commit(position):
            actions.seek(position, scrub.playback.key)
            actions.preview(nil)
        case .none, .reject:
            break
        }
    }
}

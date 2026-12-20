import SwiftUI
import UIKit
import UIKit.UIGestureRecognizerSubclass

/// Дискретный жест: обрабатывает отпускание обложки, а свайп отдает родителю.
struct CoverTapGesture: UIGestureRecognizerRepresentable {
    let playback: @MainActor () -> CoverPlaybackPress.Key?
    let begin: @MainActor () -> Void
    let release: @MainActor (CoverPlaybackPress.Key) -> Void
    let cancel: @MainActor () -> Void

    func makeUIGestureRecognizer(context: Context) -> CoverTapRecognizer {
        let recognizer = CoverTapRecognizer()
        recognizer.cancelsTouchesInView = false
        updateUIGestureRecognizer(recognizer, context: context)
        return recognizer
    }

    func updateUIGestureRecognizer(_ recognizer: CoverTapRecognizer, context: Context) {
        recognizer.playback = playback
        recognizer.begin = begin
        recognizer.cancel = cancel
    }

    func handleUIGestureRecognizerAction(_ recognizer: CoverTapRecognizer, context: Context) {
        guard recognizer.state == .recognized, let key = recognizer.takeTap() else { return }
        release(key)
    }
}

@MainActor
final class CoverTapRecognizer: UIGestureRecognizer {
    var playback: (@MainActor () -> CoverPlaybackPress.Key?)?
    var begin: (@MainActor () -> Void)?
    var cancel: (@MainActor () -> Void)?
    private weak var touch: UITouch?
    private var press: CoverPlaybackPress?
    private var tap: CoverPlaybackPress.Key?

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
        guard press == nil, touches.count == 1, let touch = touches.first, let key = playback?() else {
            reject()
            return
        }
        let p = touch.location(in: nil)
        self.touch = touch
        press = CoverPlaybackPress(key: key, x: Double(p.x), y: Double(p.y), timestamp: touch.timestamp)
        begin?()
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent) {
        if let touch, touches.contains(touch) { sample(touch, ended: false) }
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent) {
        if let touch, touches.contains(touch) { sample(touch, ended: true) }
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent) { reject() }

    override func reset() {
        super.reset()
        clearPress()
        tap = nil
    }

    private func sample(_ touch: UITouch, ended: Bool) {
        guard var press else { return }
        let p = touch.location(in: nil)
        switch press.sample(x: Double(p.x), y: Double(p.y), timestamp: touch.timestamp, key: playback?(), ended: ended) {
        case .waiting:
            self.press = press
        case let .tap(key):
            self.press = nil
            self.touch = nil
            tap = key
            state = .recognized
        case .reject:
            reject()
        }
    }

    private func reject() {
        clearPress()
        if state == .possible { state = .failed }
    }

    private func clearPress() {
        let pending = press != nil
        touch = nil
        press = nil
        if pending { cancel?() }
    }

    func takeTap() -> CoverPlaybackPress.Key? {
        defer { tap = nil }
        return tap
    }
}

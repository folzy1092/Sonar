import XCTest
@testable import Sonar

/// Из приложения подставляются проверка окончания, подтверждение карты и условие показа плеером.
/// Компоненты UIKit, устройство и учётная запись не нужны.
@MainActor private final class SetPresentationDeck {
    struct PlayedSet {
        var pendingID: UUID? = UUID()
        var current = true
        var run: SetTransitionRun
    }
    var playedSet: PlayedSet?
    var queueEnded = false, isInAuto = false, order = [0, 1], pos = 1
    // ENGINE_DECISIONS
}

@MainActor private final class SetPresentationScreen {
    enum Phase { case active, background }
    struct Dialogs { var busy = false }
    enum RemoteControl { static let shared = State(); struct State { let isActive = false } }
    enum LyricPick { static let shared = State(); struct State { let on = false } }
    let engine = SetPresentationDeck()
    var swipeIntent = SwipeIntent.undecided
    var dialogs = Dialogs(), scenePhase = Phase.active
    var dragging = false, headerDragging = false, coverOnly = false, readingTools = false
    // VIEW_DECISIONS
    var offer: UUID? { pendingSet }
}

@MainActor final class SetPresentationHostTests: XCTestCase {
    func testReviewWhilePlayingDoesNotConsumeFinishedMapAndLateCallbackCannotConsumeAnotherSet() throws {
        let screen = SetPresentationScreen()
        let player = screen.engine
        let a = BlendFixtures.track("sc:1"), b = BlendFixtures.track("sc:2")
        let slots = [a, b].enumerated().map { index, track in
            SetTransition.Slot(makeTrack(track.ref, "A"), index: index, sourceRef: track.ref, itemID: nil)
        }
        var run = SetTransitionRun(source: nil, slots: slots)
        let plan = BlendFixtures.planOf(.bass)
        run.accepted(from: 0, to: 1, a: a, b: b, plan: plan, curves: BlendMix.curvesFor(plan, nyquist: 24000))
        player.playedSet = .init(run: run)
        let first = try XCTUnwrap(player.playedSet?.pendingID)
        XCTAssertNil(screen.offer)
        player.shownSetTransitions(first)
        player.queueEnded = true
        screen.scenePhase = .background
        XCTAssertNil(screen.offer)
        screen.scenePhase = .active
        screen.swipeIntent = .sheet
        XCTAssertNil(screen.offer)
        screen.swipeIntent = .undecided
        screen.dialogs.busy = true
        XCTAssertNil(screen.offer)
        screen.dialogs.busy = false
        XCTAssertEqual(screen.offer, first)
        player.playedSet = .init(run: run)
        let second = try XCTUnwrap(screen.offer)
        XCTAssertNotEqual(second, first)
        player.shownSetTransitions(first)
        XCTAssertEqual(screen.offer, second)
        player.playedSet?.current = false
        XCTAssertNil(screen.offer)
        player.shownSetTransitions(second)
        player.playedSet?.current = true
        XCTAssertEqual(screen.offer, second)
        player.shownSetTransitions(second)
        XCTAssertNil(screen.offer)
    }
}

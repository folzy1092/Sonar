import XCTest
import WebKit
@testable import Sonar

@MainActor
final class SoundCloudWidgetTests: XCTestCase {
    private func request(_ changes: [String: JSONValue] = [:], id: String = "42") -> SoundCloudWidgetRequest? {
        var card: [String: JSONValue] = [
            "id": .int(42), "sharing": .string("public"), "embeddable_by": .string("all"),
            "policy": .string("MONETIZE"), "streamable": .bool(true),
            "track_authorization": .string("not-for-widget"),
            "media": .object(["transcodings": .array([.object([
                "snipped": .bool(false), "format": .object(["protocol": .string("ctr-encrypted-hls")])
            ])])])
        ]
        card.merge(changes) { _, new in new }
        return SoundCloudWidgetRequest(.object(card), id: id)
    }

    func testOnlyPublicEmbeddableFullTracks() async throws {
        let allowed = try XCTUnwrap(request())
        XCTAssertTrue(allowed.html.contains("https://w.soundcloud.com/player/api.js"))
        XCTAssertTrue(allowed.html.contains("tracks%2F42"))
        XCTAssertFalse(allowed.html.contains("not-for-widget"))
        XCTAssertFalse(allowed.html.contains("encrypted-hls"))
        for changes: [String: JSONValue] in [
            ["id":.int(41)], ["sharing":.string("private")], ["policy":.string("SNIP")],
            ["policy":.string("BLOCK")], ["policy":.string("OTHER")], ["access":.string("preview")],
            ["access":.string("blocked")], ["streamable":.bool(false)], ["media":.null],
            ["embeddable_by":.string("me")], ["embeddable_by":.null]
        ] { XCTAssertNil(request(changes)) }
        for id in ["", "042", "42/", "42'"] { XCTAssertNil(request(["id": .string(id)], id: id)) }
    }

    func testLateEventsAndInvalidClockCannotRestartPlayer() async throws {
        let player = SoundCloudWidgetPlayer(request: try XCTUnwrap(request()))
        var events: [SoundCloudWidgetPlayer.Event] = []
        player.receive = { event, _ in events.append(event) }
        player.accept(.play, ms: 0)
        player.accept(.ready, ms: 123000)
        player.accept(.ready, ms: 123000)
        player.accept(.finish, ms: 0)
        player.accept(.play, ms: 0)
        player.accept(.progress, ms: .nan)
        player.accept(.progress, ms: -1)
        player.accept(.error, ms: 0)
        player.accept(.play, ms: 0)
        XCTAssertEqual(player.state, .failed)
        player.stop()
        player.accept(.ready, ms: 123000)
        XCTAssertEqual(events, [.ready, .play, .error])
    }

    // Выполняется реальный JS-мост. Вместо внешнего сайта локальный объект с API виджета.
    func testWebKitControlsAndFinish() async throws {
        let item = try XCTUnwrap(request())
        let player = SoundCloudWidgetPlayer(request: item)
        defer { player.stop() }
        var events: [SoundCloudWidgetPlayer.Event] = []
        var times: [Double] = []
        player.receive = { event, seconds in events.append(event); times.append(seconds) }
        player.seek(5)
        let html = """
        <!doctype html><script>
        const handlers = {};
        const api = {bind(key,cb){handlers[key]=cb},getCurrentSound(cb){cb({id:42})},
          getDuration(cb){cb(123000)},setVolume(n){},play(){handlers.PLAY()},
          pause(){handlers.PAUSE()},seekTo(t){handlers.SEEK({currentPosition:t})}};
        window.SC={Widget:()=>api};SC.Widget.Events=new Proxy({},{get:(_,k)=>k});
        \(item.bridge)
        handlers.READY();
        </script>
        """
        player.webView.loadHTMLString(html, baseURL: URL(string: "https://try-sonar.ru/"))
        func wait(_ event: SoundCloudWidgetPlayer.Event) async throws {
            for _ in 0..<200 {
                if events.last == event { return }
                try await Task.sleep(for: .milliseconds(25))
            }
            XCTFail("Не получено событие \(event)")
        }
        try await wait(.seek)
        player.play()
        try await wait(.play)
        _ = try await player.webView.evaluateJavaScript("handlers.PLAY_PROGRESS({currentPosition:6750}); true")
        try await wait(.progress)
        player.pause()
        try await wait(.pause)
        player.play()
        try await wait(.play)
        _ = try await player.webView.evaluateJavaScript("handlers.FINISH(); true")
        try await wait(.finish)
        player.accept(.finish, ms: 0)
        XCTAssertEqual(events, [.ready, .seek, .play, .progress, .pause, .play, .finish])
        XCTAssertEqual(Array(times.prefix(4)), [123, 5, 0, 6.75])

        // Виджет переключился на другую запись. Очередью по-прежнему управляет Sonar.
        player.webView.evaluateJavaScript("api.getCurrentSound = cb => cb({id:43}); handlers.PLAY()",
                                          completionHandler: nil)
        try await wait(.error)
        XCTAssertEqual(player.state, .failed)
        XCTAssertEqual(events.filter { $0 == .play }.count, 2)
    }
}

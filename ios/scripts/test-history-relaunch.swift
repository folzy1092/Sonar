/// Подключается test-history-relaunch.py только на изолированном стенде.
@MainActor
final class QueueRelaunchScreenTests: XCTestCase {
    private var root: URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("QueueScreen-__RUN_ID__", isDirectory: true)
    }
    private var disk: PlaybackSnapshotStore {
        .init(root: root, legacyFile: root.appendingPathComponent("unused"))
    }
    private var pid: URL { root.appendingPathComponent("pid") }

    func testWriteQueueOnFirstLaunch() throws {
        let duplicate = makeTrack("sc:101", "Контур", title: "Два берега")
        let tracks = [duplicate, makeTrack("sc:102", "Контур", title: "Переход"), duplicate,
                      makeTrack("sc:103", "Контур", title: "Завтра"), makeTrack("sc:104", "Контур", title: "После дождя")]
        let saved = PlaybackSnapshot(tracks: tracks, order: [0,1,2,3,4], pos: 2, position: 42,
                                     context: "Дорога", shuffle: false, repeatMode: .off, autoRefs: [],
                                     marks: QueueMarks(manual: [3]))
        let body = try XCTUnwrap(SnapshotCodec.encode(saved, account: "test", seq: 1, savedAt: Date()))
        XCTAssertTrue(try disk.save(account: "test", seq: 1, body: body))
        try String(ProcessInfo.processInfo.processIdentifier).write(to: pid, atomically: true, encoding: .utf8)
    }

    private func screenshot(_ engine: PlaybackEngine, _ name: String) async throws -> Data {
        let screen = QueueSheet(panel: QueueSheet.Panel())
            .environment(engine).environment(SettingsStore.shared)
            .environment(Router()).environment(ChromeState())
            .transaction { $0.disablesAnimations = true }
            .preferredColorScheme(.dark)
        let host = UIHostingController(rootView: screen)
        let size = CGRect(x: 0, y: 0, width: 390, height: 844)
        let window: UIWindow
        if let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first {
            window = UIWindow(windowScene: scene)
            window.frame = size
        } else { window = UIWindow(frame: size) }
        window.rootViewController = host
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()
        host.view.layoutIfNeeded()
        try await Task.sleep(for: .milliseconds(350))
        func list(_ view: UIView) -> UICollectionView? {
            if let rows = view as? UICollectionView { return rows }
            for child in view.subviews { if let rows = list(child) { return rows } }
            return nil
        }
        let rows = try XCTUnwrap(list(host.view))
        rows.setContentOffset(CGPoint(x: 0, y: -rows.adjustedContentInset.top), animated: false)
        host.view.layoutIfNeeded()
        try await Task.sleep(for: .milliseconds(150))
        let image = UIGraphicsImageRenderer(bounds: host.view.bounds).image { _ in
            host.view.drawHierarchy(in: host.view.bounds, afterScreenUpdates: true)
        }
        let attachment: XCTAttachment = XCTAttachment(image: image)
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
        XCTAssertGreaterThanOrEqual(rows.visibleCells.count, 5)
        return try XCTUnwrap(image.pngData())
    }

    func testHistoryOnSecondLaunch() async throws {
        let previous = try String(contentsOf: pid, encoding: .utf8)
        defer { try? FileManager.default.removeItem(at: root) }
        XCTAssertNotEqual(previous, String(ProcessInfo.processInfo.processIdentifier))
        XCTAssertNil(disk.startup(account: "other", mode: .queue).snapshot)
        let saved = try XCTUnwrap(disk.startup(account: "test", mode: .queue).snapshot)
        let engine = PlaybackEngine(historyInspection: saved)
        XCTAssertFalse(engine.isPlaying)
        XCTAssertEqual(engine.position, 42)
        XCTAssertEqual(engine.history.count, 2)
        XCTAssertEqual(engine.pos, 2)
        XCTAssertEqual(engine.upNext.map(\.ref), ["sc:103", "sc:104"])
        let before = try await screenshot(engine, "IOS05-history")
        let first = try XCTUnwrap(engine.historySelection(at: 0))
        engine.jump(toHistory: first)
        XCTAssertEqual(engine.pos, 0)
        XCTAssertEqual(engine.selectedForInspection.map(\.slot), [0])
        XCTAssertEqual(engine.selectedForInspection.map(\.start), [0])
        XCTAssertEqual(engine.order, [0,1,2,3,4])
        XCTAssertTrue(engine.history.isEmpty)
        XCTAssertEqual(engine.upNext.map(\.ref), ["sc:102", "sc:101", "sc:103", "sc:104"])
        XCTAssertEqual(engine.currentSnapshot()?.marks.manual, [3])
        let after = try await screenshot(engine, "IOS05-history-replay")
        XCTAssertNotEqual(before, after)
        let other = PlaybackEngine(historyInspection: saved)
        let late = try XCTUnwrap(other.historySelection(at: 0))
        other.toggleShuffle()
        let order = other.order
        XCTAssertEqual(order.first, 2)
        XCTAssertEqual(order.sorted(), [0,1,2,3,4])
        other.jump(toHistory: late)
        XCTAssertTrue(other.selectedForInspection.isEmpty)
        XCTAssertEqual(other.pos, 0)
        XCTAssertEqual(other.order, order)
        XCTAssertEqual(other.position, 42)
        XCTAssertFalse(other.isPlaying)
        _ = try await screenshot(other, "IOS05-history-shuffle")
    }
}

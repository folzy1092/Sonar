import XCTest
@testable import Sonar

/// Раздел «Плеер»: значения настроек и умолчания (`PlayerPrefs.swift`, `SettingsDefaults+Player.swift`),
/// правка очереди жестами (`QueueMath`), снимок для «Продолжить с прошлого раза» (`PlaybackSnapshot`).
@MainActor
final class PlayerSettingsTests: XCTestCase {
    private func track(_ ref: String) -> Track {
        Track(ref: ref, title: "Song \(ref)", artist: "A", artists: [], album: nil, durationMs: 200_000, coverURL: nil,
              url: nil, explicit: false, available: true, plays: nil, tags: nil)
    }

    private func store() -> SettingsStore {
        let name = "player-settings-\(UUID().uuidString)"
        return SettingsStore(storage: UserDefaults(suiteName: name)!)
    }

    // MARK: - Значения и умолчания

    func testVisualHomeReorderPreservesHiddenSections() {
        var layout = HomeSectionLayout("recent,mixes|mixes")
        layout.reorder(IndexSet(integer: 0), to: 2)
        XCTAssertEqual(Array(layout.order.prefix(2)), [.mixes, .recent])
        let restored = HomeSectionLayout(layout.encoded)
        XCTAssertEqual(restored.hidden, [.mixes])
        XCTAssertEqual(restored.visible.first, .recent)
        XCTAssertEqual(restored.order, layout.order)
        XCTAssertEqual(Set(restored.order), Set(HomeSectionID.allCases))
        layout.reorder(IndexSet(integer: 1), to: 0)
        XCTAssertEqual(layout.order.first, .recent)
    }

    func testVisualMiniStyleSelectionRoundTrip() throws {
        let settings = store()
        XCTAssertEqual(Set(MiniStyle.Preset.shown), Set(MiniStyle.presets.keys))
        XCTAssertEqual(MiniStyle.Preset.shown.count, MiniStyle.presets.count)
        if VisualBeta.enabled { XCTAssertEqual(MiniStyle.current(settings).preset, .custom) }
        for preset in MiniStyle.Preset.shown {
            try XCTUnwrap(MiniStyle.presets[preset]).save(settings)
            XCTAssertEqual(MiniStyle.current(settings).preset, preset)
        }
    }

    func testDefaultsMatchSettingsDoc() {
        let settings = store()
        XCTAssertTrue(settings.bool("audio.gapless"))
        XCTAssertTrue(settings.bool("audio.normalize"), "на iPhone нормализация включена сразу")
        XCTAssertTrue(settings.bool("storage.wave_offline"))
        XCTAssertFalse(settings.bool("player.wave_why"), "причина — в меню трека, под названием по желанию (FIXES Э5б §1.1)")
        XCTAssertEqual(PlayerPrefs.crossfade(settings), 0)
        XCTAssertEqual(InterruptionMode.current(settings), .duck)
        XCTAssertTrue(settings.bool(Equalizer.enabledKey))
        XCTAssertEqual(Equalizer.parse(settings.string(Equalizer.gainsKey)), Equalizer.flat)
        XCTAssertEqual(PlayerStyle.current(settings), VisualBeta.enabled ? .standard : .large)
        XCTAssertEqual(TitleAlign.current(settings), .left, "по умолчанию слева, как в макете «Д4»")
        XCTAssertEqual(SliderStyle.current(settings), .normal)
        XCTAssertEqual(PlayButtonStyle.current(settings), VisualBeta.enabled ? .clean : .circle)
        XCTAssertTrue(settings.bool("player.artist_avatars"))
        XCTAssertEqual(settings.bool("queue.preview"), !VisualBeta.enabled)
        XCTAssertTrue(settings.bool("queue.add_following"))
        XCTAssertEqual(QueueView.current(settings), .extended)
        XCTAssertEqual(RestoreMode.current(settings), .queue)
        // каждое умолчание раздела — из своего перечисления
        for (key, value) in SettingsDefaults.player {
            XCTAssertEqual(settings.value(key), value, key)
        }
    }

    func testVisualDefaultsRespectExplicitPlayerChoices() {
        let settings = store()
        PlayerStyle.vinyl.save(settings)
        PlayButtonStyle.square.save(settings)
        settings.set("queue.preview", true)
        let preset = MiniStyle.presets[.capsule]!
        preset.save(settings)
        XCTAssertEqual(PlayerStyle.current(settings), .vinyl)
        XCTAssertEqual(PlayButtonStyle.current(settings), .square)
        XCTAssertTrue(settings.bool("queue.preview"))
        XCTAssertEqual(MiniStyle.current(settings), preset)
        XCTAssertEqual(BottomChrome.visibleHeight(hasMini: true, collapsed: false),
                       BottomChrome.barHeight + BottomChrome.miniHeight + BottomChrome.gap)
    }

    func testCompactChromeLeavesRoomForLastRowAndKeepsHitTargets() {
        let full = BottomChrome.visibleHeight(hasMini: true, collapsed: false)
        let nested = BottomChrome.visibleHeight(hasMini: true, collapsed: false, nested: true)
        let collapsed = BottomChrome.visibleHeight(hasMini: true, collapsed: true)
        XCTAssertEqual(full, VisualBeta.enabled ? 108 : 114)
        XCTAssertGreaterThanOrEqual(collapsed, 44)
        XCTAssertGreaterThanOrEqual(nested, 44)
        XCTAssertGreaterThan(BottomChrome.rootListInset, full)
        XCTAssertGreaterThan(BottomChrome.nestedListInset, nested)
        XCTAssertEqual(BottomChrome.visibleHeight(hasMini: false, collapsed: true), BottomChrome.barHeight)
        XCTAssertEqual(BottomChrome.visibleHeight(hasMini: false, collapsed: false, nested: true), 0)
    }

    func testCompactMixKeepsWaveAtAllAnimationPhases() {
        let grid = FieldGrid(size: CGSize(width: 180, height: 142), step: 6)
        for phase in [0.0, 6.7, 10, 19, 26.5] {
            let frame = FieldFrame(grid: grid, t: phase, playing: true, waveOnly: true)
            XCTAssertEqual(frame.index, 2)
            XCTAssertEqual(frame.k, 0)
            let hasDots = (0 ..< grid.rows).contains { row in
                (0 ..< grid.cols).contains { col in frame.value(col: col, row: row, logo: []) > 0.3 }
            }
            XCTAssertTrue(hasDots, "Пустая волна на фазе \(phase)")
        }
    }

    func testUnknownValuesFallBack() {
        XCTAssertEqual(PlayerStyle.from("hologram"), .large)
        XCTAssertEqual(SliderStyle.from("wave_bars"), .wave_bars)
        XCTAssertEqual(SliderStyle.from(""), .normal)
        XCTAssertEqual(PlayerBackground.from("cover_color"), .cover_color)
        XCTAssertEqual(RestoreMode.from("everything"), .queue)
    }

    func testSavedTitleAlignIsKept() {
        // умолчание «слева» не трогает тех, у кого выбор сохранён явно
        let settings = store()
        TitleAlign.center.save(settings)
        XCTAssertEqual(TitleAlign.current(settings), .center)
        TitleAlign.right.save(settings)
        XCTAssertEqual(TitleAlign.current(settings), .right)
        XCTAssertEqual(TitleAlign.from("мусор"), .left, "неизвестное значение — умолчание")
    }

    func testCrossfadeReadsIntOrDoubleAndClamps() {
        let settings = store()
        settings.set("audio.crossfade", .int(6))
        XCTAssertEqual(PlayerPrefs.crossfade(settings), 6)
        settings.set("audio.crossfade", .double(3.6))
        XCTAssertEqual(PlayerPrefs.crossfade(settings), 4, "ПК может прислать дробное")
        settings.set("audio.crossfade", .int(40))
        XCTAssertEqual(PlayerPrefs.crossfade(settings), Fades.maxCrossfade)
        settings.set("audio.crossfade", .int(-2))
        XCTAssertEqual(PlayerPrefs.crossfade(settings), 0)
    }

    func testWaveBarsStablePerTrack() {
        let a = SliderStyle.bars(count: 48, seed: "sc:1")
        XCTAssertEqual(a.count, 48)
        XCTAssertEqual(a, SliderStyle.bars(count: 48, seed: "sc:1"), "у трека столбики не прыгают")
        XCTAssertNotEqual(a, SliderStyle.bars(count: 48, seed: "ym:2"))
        XCTAssertTrue(a.allSatisfy { $0 >= 0.3 && $0 <= 1 })
    }

    // MARK: - Очередь

    func testUpcomingActionCannotRemoveReplacementAtSameOffset() throws {
        let shown = try XCTUnwrap(QueueUpcomingSelection(queue: 5, order: [0, 1, 2], pos: 0, offset: 0))
        XCTAssertEqual(shown.offset(queue: 5, order: [0, 1, 2], pos: 0), 0)
        XCTAssertEqual(shown.offset(queue: 5, order: [0, 3, 1, 2], pos: 0), 1)
        XCTAssertNil(shown.offset(queue: 5, order: [0, 4, 2], pos: 0))
        XCTAssertNil(shown.offset(queue: 6, order: [0, 1, 2], pos: 0))
        XCTAssertNil(shown.offset(queue: 5, order: [0, 1, 2], pos: 1))
        XCTAssertNil(QueueUpcomingSelection(queue: 5, order: [0, 1], pos: 0, offset: -1))
        XCTAssertNil(QueueUpcomingSelection(queue: 5, order: [0, 1], pos: 0, offset: .max))
        XCTAssertNil(QueueUpcomingSelection(queue: 5, order: [], pos: 0, offset: 0))
    }

    func testHistoryReplayKeepsExactOccurrenceAndTail() throws {
        // Current B is a different occurrence of the same ref as history B.
        let tracks = ["A", "B", "B", "C", "D"]
        let order = [4, 1, 3, 2, 0]
        let selected = QueueHistorySelection(queue: 5, trackIndex: 1)
        let target = try XCTUnwrap(selected.target(queue: 5, order: order, pos: 3))
        XCTAssertEqual(target, 1)
        XCTAssertEqual(order[target...].map { tracks[$0] }, ["B", "C", "B", "A"])
        XCTAssertEqual(QueueMath.nextPos(target, length: order.count, repeat: .off, manual: false), 2)
        XCTAssertEqual(QueueMath.nextPos(target, length: order.count, repeat: .all, manual: false), 2)
        XCTAssertEqual(QueueMath.nextPos(target, length: order.count, repeat: .one, manual: false), target)
        XCTAssertNil(selected.target(queue: 6, order: order, pos: 3))
        XCTAssertNil(selected.target(queue: 5, order: order, pos: 1))
        XCTAssertNil(selected.target(queue: 5, order: order, pos: 0))
        XCTAssertNil(selected.target(queue: 5, order: [4, 3, 2, 0], pos: 3))
        XCTAssertNil(selected.target(queue: 5, order: order, pos: order.count))
        XCTAssertEqual(selected.target(queue: 5, order: [1, 4, 3, 2, 0], pos: 3), 0)
    }

    func testRemoveUpcoming() {
        // играет позиция 1; «Далее»: 2, 3, 4
        let order = [0, 1, 2, 3, 4]
        XCTAssertEqual(QueueMath.removeUpcoming(order: order, pos: 1, offset: 0), [0, 1, 3, 4])
        XCTAssertEqual(QueueMath.removeUpcoming(order: order, pos: 1, offset: 2), [0, 1, 2, 3])
        XCTAssertEqual(QueueMath.removeUpcoming(order: order, pos: 1, offset: 3), order, "за концом — ничего")
        XCTAssertEqual(QueueMath.removeUpcoming(order: order, pos: 1, offset: -1), order, "текущий не трогаем")
    }

    func testToggleShuffleDoesNotReviveRemovedOccurrence() throws {
        // [A, B, B, C]: удаляем только первое вхождение B; два B имеют одинаковый ref.
        let tracks = ["A", "B", "B", "C"]
        let afterRemoval = QueueMath.removeUpcoming(order: [0, 1, 2, 3], pos: 0, offset: 0)
        let on = try XCTUnwrap(QueueMath.toggledOrder(afterRemoval, pos: 1, shuffle: true))
        XCTAssertEqual(on.order.sorted(), [0, 2, 3])
        XCTAssertEqual(on.order[on.pos], 2)
        XCTAssertEqual(on.order.filter { tracks[$0] == "B" }.count, 1)
        let off = try XCTUnwrap(QueueMath.toggledOrder(on.order, pos: on.pos, shuffle: false))
        XCTAssertEqual(off.order, [0, 2, 3])
        XCTAssertEqual(off.pos, 1)
    }

    func testMoveUpcoming() {
        let order = [0, 1, 2, 3, 4]
        XCTAssertEqual(QueueMath.moveUpcoming(order: order, pos: 1, offset: 2, toEnd: false), [0, 1, 4, 2, 3], "следующим")
        XCTAssertEqual(QueueMath.moveUpcoming(order: order, pos: 1, offset: 0, toEnd: true), [0, 1, 3, 4, 2], "в конец")
        XCTAssertEqual(QueueMath.moveUpcoming(order: order, pos: 4, offset: 0, toEnd: false), order)
    }

    // MARK: - Снимок

    private func snapshot() -> PlaybackSnapshot {
        PlaybackSnapshot(tracks: (0 ..< 5).map { track("sc:\($0)") }, order: [4, 2, 0, 1, 3], pos: 1, position: 42,
                         context: "Любимые", shuffle: true, repeatMode: .all, autoRefs: ["sc:3"])
    }

    func testRestoreModes() {
        let full = snapshot()
        XCTAssertEqual(full.current?.ref, "sc:2")
        XCTAssertNil(full.restored(.none))
        XCTAssertEqual(full.restored(.queue), full)
        XCTAssertEqual(full.restored(.queue)?.order, [4, 2, 0, 1, 3], "перемешанный порядок сохраняется")
        XCTAssertEqual(full.restored(.queue)?.autoRefs, ["sc:3"], "отметки автоплея сохраняются")
        let single = full.restored(.track)
        XCTAssertEqual(single?.tracks.map(\.ref), ["sc:2"])
        XCTAssertEqual(single?.order, [0])
        XCTAssertEqual(single?.position, 42, "с той же секунды")
        XCTAssertEqual(single?.repeatMode, .all, "повтор в режиме «Трек» сохраняется")
        XCTAssertEqual(single?.shuffle, true, "шаффл в режиме «Трек» сохраняется")
    }

    func testBrokenSnapshotIsIgnored() {
        var broken = snapshot()
        broken.order = [0, 9]
        XCTAssertNil(broken.restored(.queue))
        broken.order = []
        XCTAssertNil(broken.restored(.track))
    }

    func testTrimKeepsQueueOf500AndItsCurrent() {
        let tracks = (0 ..< 500).map { track("sc:\($0)") }
        let long = PlaybackSnapshot(tracks: tracks, order: Array(0 ..< 500), pos: 200, position: 1, context: "Волна",
                                    shuffle: false, repeatMode: .off, autoRefs: ["sc:0", "sc:210"])
        let trimmed = long.trimmed()
        XCTAssertEqual(trimmed.order, long.order)
        XCTAssertEqual(trimmed.tracks.count, 500)
        XCTAssertEqual(trimmed.current?.ref, "sc:200")
        XCTAssertEqual(trimmed.tracks.first?.ref, "sc:0")
        XCTAssertEqual(trimmed.autoRefs, ["sc:0", "sc:210"])
    }

    func testSnapshotFileRoundTrip() throws {
        let dir = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("player-state-\(UUID().uuidString)")
        addTeardownBlock { try? FileManager.default.removeItem(at: dir) }
        let store = PlaybackSnapshotStore(root: dir.appendingPathComponent("player"), legacyFile: dir.appendingPathComponent("player-state.json"))
        XCTAssertNil(store.load(account: "u_1").cur)
        let body = try XCTUnwrap(SnapshotCodec.encode(snapshot(), account: "u_1", seq: 1, savedAt: Date()))
        XCTAssertTrue(try store.save(account: "u_1", seq: 1, body: body))
        let restored = SnapshotCodec.parse(store.load(account: "u_1").cur, account: "u_1")
        XCTAssertEqual(restored?.order, snapshot().order)
        XCTAssertEqual(restored?.tracks.map(\.ref), snapshot().tracks.map(\.ref))
        store.clear(account: "u_1")
        XCTAssertNil(store.load(account: "u_1").cur)
    }
}

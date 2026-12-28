import XCTest
@testable import Sonar

final class BlendPreviewTests: XCTestCase {
    private func tool(_ kind: BlendKind = .bass, stable: Bool = true,
                      edit: (inout TransitionPlan) -> Void = { _ in }) -> BlendPreview {
        let plan = BlendFixtures.planOf(kind) {
            $0.bars = 8
            $0.tempoA = 120
            $0.tempoB = 120
            $0.outMs = 84000
            $0.endAMs = 100000
            if kind == .bass { $0.bassSwapBar = 4 }
            edit(&$0)
        }
        return .init(plan: plan, bpmA: 120, bpmB: 120, durationA: 120000, durationB: 120000,
                     stableA: stable, stableB: true)
    }

    private let marks = BlendPreview.Marks(start: 1, end: 31, swap: 17.015625)
    private let first = BlendRecipe.digest(Data("local-A0".utf8))
    private let second = BlendRecipe.digest(Data("local-B0".utf8))

    func testClipFollowsFractionalMarkersAndMaterialLimits() throws {
        let value = tool()
        let clip = try XCTUnwrap(value.clip(marks))
        XCTAssertEqual(clip.points[1].firstMs, 84500)
        XCTAssertEqual(clip.endA, 99500)
        XCTAssertEqual(clip.first.curves.endBar, 7.5)
        XCTAssertEqual(clip.frames, 42 * TransitionClip.rate)
        XCTAssertEqual(clip.points.last?.secondMs, 30000)
        let shifted = BlendPreview.Marks(start: 1.015625, end: 31, swap: 17.015625)
        let exact = try XCTUnwrap(value.clip(shifted))
        XCTAssertEqual(exact.first.curves.endBar, 7.49609375)
        XCTAssertEqual(exact.points[1].firstMs, 84507.8125)
        XCTAssertEqual(try XCTUnwrap(exact.points.last?.firstMs), 99500, accuracy: 0.001)
        XCTAssertFalse(tool(stable: false).editable)
        XCTAssertFalse(tool(.echo).editable)
        XCTAssertFalse(tool(.filter) { $0.inAtBar = 1 }.editable)
        XCTAssertNil(tool { $0.inMs = 105000 }.clip(marks))
        XCTAssertNil(tool(.smooth).clip(marks))
        XCTAssertNil(value.clip(.init(start: 1, end: 31, swap: 31)))
        XCTAssertNil(value.clip(.init(start: -8.015625, end: 31, swap: 24)))
        XCTAssertNil(value.clip(.init(start: 0, end: .nan, swap: 16)))
    }

    func testUndoRestoresExactStepAndOriginalKeepsPlaybackPlanUntouched() {
        var draft = BlendPreview.Draft()
        let value = tool()
        draft.replace(marks, snap: false)
        draft.snap(true, in: value)
        XCTAssertEqual(draft.state.marks?.swap, 17)
        draft.undo()
        XCTAssertFalse(draft.state.snap)
        XCTAssertEqual(draft.state.marks, marks)
        draft.replace(nil, snap: true)
        XCTAssertNil(draft.state.marks)
        draft.undo()
        draft.set(.swap, to: 17.03125, in: value)
        XCTAssertEqual(draft.state.marks?.swap, 17.03125)
        XCTAssertEqual(value.plan.bassSwapBar, 4)
    }

    func testOwnerOrderDuplicateReplacementAndStaleWrite() throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        func store(_ owner: String, id: String = "a", row: Int = 0, reverse: Bool = false) throws -> BlendPreviewStore {
            let a = BlendPreviewStore.Slot(ref: "p:first", index: row, playlist: "my-list", occurrence: id)
            let b = BlendPreviewStore.Slot(ref: "p:second", index: 1, playlist: "my-list", occurrence: "b")
            return try .init(.init(owner: owner, context: "private-list", a: reverse ? b : a, b: reverse ? a : b),
                             directory: directory)
        }
        let target = try store("my-user"), value = tool()
        let original = BlendRecipe.edition(value, first: first, second: second)
        XCTAssertEqual(try target.change(value, edition: original, expected: nil, save: marks), marks)
        let snapshot = try XCTUnwrap(target.snapshot())
        XCTAssertEqual(try store("my-user").change(value, edition: original, expected: snapshot, save: nil), marks)
        XCTAssertFalse(String(decoding: snapshot, as: UTF8.self).contains("my-user"))
        XCTAssertNil(try store("another").snapshot())
        XCTAssertNil(try store("my-user", reverse: true).snapshot())
        XCTAssertNil(try store("my-user", id: "copy").snapshot())
        XCTAssertNil(try store("my-user", row: 2).snapshot())
        let replaced = BlendRecipe.edition(value, first: second, second: second)
        XCTAssertThrowsError(try target.change(value, edition: replaced, expected: snapshot, save: nil))
        XCTAssertThrowsError(try target.change(value, edition: original, expected: nil, save: value.original))
        XCTAssertEqual(try target.snapshot(), snapshot)
    }

    func testExactProtocolAndBadDraftRejectedBeforeAnyReads() throws {
        let value = tool()
        let code = #"{"version":1,"kind":"bass","start":1,"end":31,"swap":17.015625,"salt":"01010101010101010101010101010101","pair":"9bd68408fe86fe02ac8c11de32c8a391fd568ec2e47f27932fb60c7d997bf7ad"}"#
        let edition = BlendRecipe.edition(value, first: first, second: second)
        let result = try BlendRecipe.Import(code, tool: value)
        XCTAssertEqual(try result.checked(edition: edition), marks)
        XCTAssertThrowsError(try result.checked(edition: BlendRecipe.edition(value, first: second, second: first)))
        for (from, to) in [("{", #"{"version":1,"#), ("{", #"{"url":"extra","#), ("1,", "2,"),
                           ("17.015625", "17.01"), ("17.015625", "0"), ("17.015625", "true"), ("31,", "99,")] {
            XCTAssertThrowsError(try BlendRecipe.Import(code.replacingOccurrences(of: from, with: to), tool: value))
        }
        XCTAssertThrowsError(try BlendRecipe.Import(code + String(repeating: " ", count: 256), tool: value))
        let exported = try BlendRecipe.export(value, marks: marks, edition: edition)
        XCTAssertNotEqual(exported, try BlendRecipe.export(value, marks: marks, edition: edition))
        XCTAssertEqual(try BlendRecipe.Import(exported, tool: value).checked(edition: edition), marks)
        for term in ["local-", "https", "sc:", first, second, edition] { XCTAssertFalse(exported.contains(term)) }
        XCTAssertEqual(BlendRecipe.number(-0.0), "0")
        XCTAssertEqual(BlendRecipe.number(1e-6), "0.000001")
        XCTAssertEqual(BlendRecipe.number(1e-7), "1e-7")
    }

    #if os(macOS)
    func testSharedWindowsRecipesAgainstExactFileBytes() throws {
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().appendingPathComponent("shared/studio/recipes.json")
        struct Fixture: Decodable {
            let first, second, code: String
            let durationA, durationB, bpmA, bpmB: Double
            let markers: BlendPreview.Marks
            let plan: TransitionPlan
        }
        let root = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [[String: Any]])
        XCTAssertGreaterThanOrEqual(root.count, 3)
        for var item in root {
            var plan = try XCTUnwrap(item["plan"] as? [String: Any])
            plan["parts"] = [String: Double]()
            plan["score"] = 1.0
            item["plan"] = plan
            let row = try JSONDecoder().decode(Fixture.self, from: JSONSerialization.data(withJSONObject: item))
            let choice = BlendPreview(plan: row.plan, bpmA: row.bpmA, bpmB: row.bpmB, durationA: row.durationA,
                                      durationB: row.durationB, stableA: true, stableB: true)
            let id = BlendRecipe.edition(choice, first: BlendRecipe.digest(Data(row.first.utf8)),
                                         second: BlendRecipe.digest(Data(row.second.utf8)))
            XCTAssertEqual(try BlendRecipe.Import(row.code, tool: choice).checked(edition: id), row.markers)
        }
    }
    #endif
}

extension BlendPreviewTests {
    func testTwoLanesShareRenderClockAndNeverInventVocalsOrBars() throws {
        let value = tool()
        let cues = BlendVocalTiming(confidence: 0.75, spans: [
            .init(startMs: 81000, endMs: 86000, role: .main),
            .init(startMs: 92000, endMs: 104000, role: .adlib),
            .init(startMs: 105000, endMs: 107000, role: .main)
        ])
        let edited = BlendPreview.Marks(start: 0, end: 32, swap: 17)
        let graph = try XCTUnwrap(BlendPreviewLanes(value, marks: edited, a: cues, b: nil))
        XCTAssertEqual(graph.bars, (0...8).map { Double($0) / 8 })
        XCTAssertEqual(graph.a.offset, 84000)
        XCTAssertEqual(graph.b.offset, 0)
        XCTAssertEqual(graph.seconds, 16)
        XCTAssertEqual(try XCTUnwrap(graph.swap) * graph.seconds, 8.5)
        XCTAssertEqual(value.ms(edited.swap), 92500)
        XCTAssertEqual(graph.a.voices.map(\.left), [0, 0.5])
        XCTAssertEqual(graph.a.voices.map(\.right), [0.125, 1])
        XCTAssertEqual(graph.a.voices.map(\.role), [.main, .adlib])
        XCTAssertTrue(graph.a.timed)
        XCTAssertFalse(graph.b.timed)
        XCTAssertEqual(graph.a.gain.map(\.x), graph.b.gain.map(\.x))
        XCTAssertEqual(graph.a.gain.first?.gain, 1)
        XCTAssertEqual(graph.b.gain.first?.gain, 0)
        let delayed = tool(.filter, stable: false) { $0.inAtBar = 2 }
        let weak = BlendVocalTiming(confidence: 0.74, spans: cues.spans)
        let late = try XCTUnwrap(BlendPreviewLanes(delayed, marks: nil, a: weak, b: nil))
        XCTAssertFalse(late.a.timed)
        XCTAssertTrue(late.bars.isEmpty)
        XCTAssertEqual(late.b.gain.first?.x, 0.25)
        XCTAssertNil(late.swap)
    }
}

extension BlendPreviewTests {
    @MainActor
    func testRoomSkipHandoffAndOwnerChangesDuringFileReadRejectTheOldDraft() async throws {
        let a = BlendPreviewStore.Slot(ref: "sc:1", index: 2, playlist: "L", occurrence: "third")
        func ticket(slot: Int = 3, generation: Int = 8, room: Int = 5, handoff: Int = 2,
                    session: String = "owner", revision: UInt64 = 90, privacy: UInt64 = 1, entry: UUID? = nil) -> BlendPreviewLease {
            let b = BlendPreviewStore.Slot(ref: "sc:1", index: slot, playlist: "L", occurrence: "copy-\(slot)")
            return .init(address: .init(owner: "owner", context: "L", a: a, b: b), session: session,
                         position: 10, queue: 12, selection: generation, plan: 4, handoff: handoff,
                         room: room, privacy: privacy, revision: revision, intent: 0, entryA: nil, entryB: entry)
        }
        let opened = ticket()
        let changes: [BlendPreviewLease?] = [
            nil, ticket(room: 6), ticket(handoff: 3), ticket(generation: 9), ticket(slot: 4),
            ticket(session: "owner:2"), ticket(revision: 91), ticket(privacy: 3), ticket(entry: UUID())
        ]
        for next in changes {
            for firstFile in [true, false] {
                var now: BlendPreviewLease? = opened
                var reads = 0
                do {
                    _ = try await opened.edition(tool(), current: { now }, read: { head in
                        reads += 1
                        await Task.yield()
                        if firstFile == head { now = next }
                        return head ? first : second
                    })
                    XCTFail("Завершена операция старой пробы")
                } catch BlendRecipe.Failure.changed {}
                XCTAssertEqual(reads, firstFile ? 1 : 2)
                XCTAssertEqual(now, next)
            }
        }
    }

    @MainActor
    func testRealFileContentAtSamePathAndSizeIsRequiredForSavedAndImportedDraft() async throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: url) }
        let bytes = Data(repeating: 17, count: 300001)
        try bytes.write(to: url)
        let one = try await BlendRecipe.fileDigest(url, bytes: Int64(bytes.count))
        XCTAssertEqual(one, BlendRecipe.digest(bytes))
        let key = BlendRecipe.edition(tool(), first: one, second: second)
        let recipe = try BlendRecipe.export(tool(), marks: marks, edition: key)
        let imported = try BlendRecipe.Import(recipe, tool: tool())
        XCTAssertEqual(try imported.checked(edition: key), marks)
        var replaced = bytes
        replaced[300000] ^= 1
        try replaced.write(to: url)
        let two = try await BlendRecipe.fileDigest(url, bytes: Int64(bytes.count))
        XCTAssertNotEqual(one, two)
        let changed = BlendRecipe.edition(tool(), first: two, second: second)
        XCTAssertThrowsError(try imported.checked(edition: changed))
        for count in [300000, 300002] {
            do {
                _ = try await BlendRecipe.fileDigest(url, bytes: Int64(count))
                XCTFail("Принята другая длина файла")
            } catch BlendRecipe.Failure.changed {}
        }
    }
}

extension BlendPreviewTests {
    func testSyncUsesHeldTempoThroughLastMarkerThenActualDeckReturn() throws {
        let value = tool(.bass) { $0.sync = true; $0.tempoB = 126 }
        let clip = try XCTUnwrap(value.clip(nil))
        XCTAssertEqual(clip.frames, 43 * TransitionClip.rate)
        let end = clip.points[clip.points.count - 2]
        XCTAssertEqual(end.frame, 28 * TransitionClip.rate)
        XCTAssertEqual(end.firstMs, 100_000, accuracy: 0.001)
        XCTAssertEqual(end.secondMs, value.plan.inMs + 16_000, accuracy: 0.001)
        let change = try XCTUnwrap(clip.returnPoint)
        XCTAssertEqual(change.frame, 30 * TransitionClip.rate)
        XCTAssertEqual(change.secondMs, end.secondMs + 2000, accuracy: 0.001)
        XCTAssertEqual(clip.playbackPoints.dropLast().last?.frame, change.frame)
        XCTAssertEqual(try XCTUnwrap(clip.points.last).secondMs, change.secondMs + 13_650, accuracy: 0.001)
        let edited = try XCTUnwrap(value.clip(marks))
        XCTAssertEqual(edited.frames, 42 * TransitionClip.rate)
        XCTAssertEqual(try XCTUnwrap(BlendPreviewLanes(value, marks: marks, a: nil, b: nil)).seconds, 15)
        var direct = value
        direct.directReturn = true
        let rendered = try XCTUnwrap(direct.clip(nil))
        XCTAssertNil(rendered.returnPoint)
        XCTAssertEqual(try XCTUnwrap(rendered.points.last).secondMs, end.secondMs + 15_750, accuracy: 0.001)
        XCTAssertNil(try XCTUnwrap(tool(.bass) { $0.tempoB = 120.1 }.clip(nil)).returnPoint)
    }

    func testIndependentDeckAtNinetyBpmFinishesAtTheFourthBarOfA() throws {
        let a = BlendFixtures.track("A", bpm: 120)
        let b = BlendFixtures.track("B", bpm: 90)
        // Для Smooth планировщик удваивает базовую длину (два такта → четыре).
        let options = BlendFixtures.opts { $0.type = .smooth; $0.lengthSec = 4 }
        let plan = try XCTUnwrap(BlendPlanner.plan(a, b, opts: options).first)
        XCTAssertFalse(plan.sync)
        XCTAssertEqual(plan.bars, 4)
        XCTAssertEqual(plan.tempoA, 120)
        XCTAssertEqual(plan.tempoB, 90)
        XCTAssertEqual(plan.beatRatio, 1)
        XCTAssertEqual(plan.inAtBar, 0)
        let volume = pow(10, plan.gainDb / 20)
        let clip = try TransitionClip(plan, a: a, b: b)
        let end = plan.inMs + 8000
        XCTAssertEqual(clip.frames, TransitionClip.rate * 35)
        XCTAssertEqual(clip.points[clip.points.count - 2].secondMs, end, accuracy: 0.001)
        XCTAssertEqual(BlendTimeline.expectedB(plan, b, bar: 4), end, accuracy: 0.001)
        XCTAssertEqual(BlendBarMap.b(plan, b).bar(atMs: end), 4, accuracy: 1e-6)
        XCTAssertEqual(clip.second.values(atMs: end).gain, volume, accuracy: 1e-6)
        let value = BlendPreview(plan: plan, bpmA: a.bpm, bpmB: b.bpm, durationA: a.durationMs,
                                 durationB: b.durationMs, stableA: true, stableB: true)
        let graph = try XCTUnwrap(BlendPreviewLanes(value, marks: nil, a: nil, b: nil))
        XCTAssertEqual(graph.seconds, 8, accuracy: 0.001)
        XCTAssertEqual(try XCTUnwrap(graph.b.gain.last).gain, volume, accuracy: 1e-6)
        let shortened = try XCTUnwrap(value.clip(.init(start: 0.5, end: 14, swap: 8)))
        XCTAssertEqual(shortened.second.values(atMs: plan.inMs + 6750).gain, volume, accuracy: 1e-6)
    }

    func testIndependentLateEntryAndSynchronizedHalfTempoKeepSeparateClocks() throws {
        let a = BlendFixtures.track("A", bpm: 120)
        let b = BlendFixtures.track("B", bpm: 90)
        var plan = BlendFixtures.planOf(.smooth) {
            $0.sync = false
            $0.bars = 4
            $0.inAtBar = 1
            $0.inMs = 1000
            $0.tempoA = 120
            $0.tempoB = 90
            $0.endAMs = $0.outMs + 8000
        }
        let clip = try TransitionClip(plan, a: a, b: b)
        XCTAssertEqual(clip.cue, 14 * TransitionClip.rate)
        XCTAssertEqual(BlendTimeline.startBar(plan, b), 1)
        XCTAssertEqual(BlendTimeline.expectedB(plan, b, bar: 4), 7000, accuracy: 0.001)
        XCTAssertEqual(clip.second.map.bar(atMs: 7000), 4, accuracy: 1e-6)
        XCTAssertEqual(clip.second.values(atMs: 7000).gain, 1, accuracy: 1e-6)
        plan.tempoB = 150
        XCTAssertGreaterThanOrEqual(BlendMix.barsOf(plan, 0.02), 0.01)
        plan.sync = true
        plan.beatRatio = 0.5
        let half = BlendFixtures.track("B", bpm: 60)
        XCTAssertEqual(BlendTimeline.startBar(plan, half), 0.5)
        XCTAssertEqual(BlendTimeline.expectedB(plan, half, bar: 4), 7000)
        XCTAssertEqual(BlendBarMap.b(plan, half).bar(atMs: 7000), 4)
    }
}

extension BlendPreviewTests {
    func testEdgeSwapHasStrictlyIncreasingKeysOnBothDecks() throws {
        let value = tool()
        for beat in [1.0, 1.015625, 16, 30.984375, 31] {
            let clip = try XCTUnwrap(value.clip(.init(start: 0, end: 32, swap: beat)))
            for side in BlendSide.allCases {
                for curve in clip.first.curves[side].values {
                    for (x, y) in zip(curve, curve.dropFirst()) {
                        XCTAssertLessThan(x.bar, y.bar, "\(side) · \(beat)")
                    }
                }
            }
        }
    }
}

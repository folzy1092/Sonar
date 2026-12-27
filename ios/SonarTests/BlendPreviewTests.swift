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

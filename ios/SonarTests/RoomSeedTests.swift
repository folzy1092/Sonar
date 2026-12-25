import XCTest
@testable import Sonar

@MainActor
final class RoomSeedTests: XCTestCase {
    private func source(_ count: Int) -> PlaybackSnapshot {
        var rows = (0 ..< count).map { makeTrack("sc:\($0 + 1)", "A") }
        if count > 36 { rows[36] = rows[0] }
        var order = Array(rows.indices)
        if count > 36 { order.swapAt(1, 35) }
        return PlaybackSnapshot(tracks: rows, order: order, pos: count > 36 ? 36 : 0,
                                position: 31, context: "Личное", shuffle: true, repeatMode: .off, autoRefs: [])
    }

    func testChunkBoundariesAndCurrentDuplicate() async throws {
        for count in [0, 1, 255, 1000] {
            let queue = source(count)
            let seed = RoomSeed(queue, playing: true, generation: 4, mode: count == 0 ? .empty : .all)
            var parts: [RoomSeed.Part] = []
            var manifest: RoomSeed.Manifest?
            let room = try await seed.send(invite: ["ann"], post: { part in
                XCTAssertEqual(part.part, parts.count)
                XCTAssertEqual(part.total, count)
                XCTAssertEqual(part.refs.count, min(100, count - parts.count * 100))
                XCTAssertEqual(part.requestID, seed.requestID)
                parts.append(part)
                return .init(part: part.part, total: count)
            }, finish: { body in
                manifest = body
                return RoomCore.newRoom(id: "r", host: RoomMember(username: "me"),
                                        queue: parts.flatMap(\.refs), serverNow: 0)
            }, active: { true })
            let body = try XCTUnwrap(manifest)
            XCTAssertEqual(parts.count, (count + 99) / 100)
            XCTAssertEqual(room.queue.map(\.ref), queue.order.map { queue.tracks[$0].ref })
            XCTAssertEqual(body.invite, ["ann"])
            XCTAssertEqual(body.requestID, seed.requestID)
            XCTAssertEqual(body.positionMs, count == 0 ? 0 : 31_000)
            XCTAssertEqual(body.playing, count > 0)
            XCTAssertEqual(body.pos, count > 36 ? 36 : 0)
            if count > 36 {
                XCTAssertEqual(room.queue[body.pos].entryID, "q36")
                XCTAssertEqual(room.queue[body.pos].ref, room.queue[0].ref)
            }
            let json = try XCTUnwrap(JSONSerialization.jsonObject(with: JSONEncoder().encode(body)) as? [String: Any])
            XCTAssertEqual(Set(json.keys), ["request_id", "total", "position_ms", "playing", "pos", "invite"])
        }
    }

    func testSkipsLocalAndUnavailableWithoutChangingSelectedCopy() throws {
        var queue = source(255)
        queue.tracks[1] = makeTrack("local:1", "A")
        queue.tracks[2] = makeTrack("ym:10", "B", available: false)
        queue.tracks[3] = makeTrack("sc:999\n", "C")
        queue.tracks[4] = makeTrack("file:///fixture", "D")
        let seed = RoomSeed(queue, playing: true, generation: 0, mode: .all)
        XCTAssertEqual(seed.skipped, 4)
        XCTAssertEqual(seed.pos, 32)
        XCTAssertEqual(seed.refs[32], "sc:1")
        let current = RoomSeed(queue, playing: true, generation: 0, mode: .current)
        XCTAssertEqual(current.refs, ["sc:1"])
        XCTAssertEqual(current.positionMs, 31_000)
        queue.order.swapAt(0, 36)
        XCTAssertFalse(seed.sameSelection(as: RoomSeed(queue, playing: true, generation: 0, mode: .all)))
        queue.pos = 2
        let missing = RoomSeed(queue, playing: true, generation: 0, mode: .current)
        XCTAssertFalse(missing.valid)
        XCTAssertFalse(missing.playing)
        XCTAssertEqual(missing.positionMs, 0)
    }

    func testIncompleteQueueInvalidSizeAndSelectionChangeNeverFinish() async {
        for kind in ["badAck", "wrongTotal", "lost", "changed", "tooMany", "noRows"] {
            let count = kind == "tooMany" ? 1001 : kind == "noRows" ? 0 : 255
            let seed = RoomSeed(source(count), playing: true, generation: 1, mode: .all)
            var valid = true
            var requests = 0
            do {
                _ = try await seed.send(invite: [], post: { part in
                    requests += 1
                    if kind == "lost" { throw URLError(.networkConnectionLost) }
                    if kind == "changed" { valid = false }
                    return .init(part: kind == "badAck" ? 9 : part.part, total: kind == "wrongTotal" ? 0 : part.total)
                }, finish: { _ in
                    XCTFail("Часть очереди не подтверждена")
                    throw URLError(.badServerResponse)
                }, active: { valid })
                XCTFail(kind)
            } catch {
                XCTAssertEqual(requests, count > 1000 || count == 0 ? 0 : 1)
            }
        }
    }

    func testLostFinalReplyRetriesIdenticalManifest() async throws {
        let seed = RoomSeed(source(255), playing: true, generation: 1, mode: .all)
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        var bodies: [Data] = []
        for index in 0 ... 1 {
            do {
                _ = try await seed.send(invite: ["friend"], post: { part in
                    let json = try XCTUnwrap(JSONSerialization.jsonObject(with: encoder.encode(part)) as? [String: Any])
                    XCTAssertEqual(Set(json.keys), ["request_id", "total", "part", "refs"])
                    return .init(part: part.part, total: part.total)
                }, finish: { manifest in
                    bodies.append(try encoder.encode(manifest))
                    if index == 0 { throw URLError(.timedOut) }
                    return RoomCore.newRoom(id: "r", host: .init(username: "me"), queue: seed.refs, serverNow: 0)
                }, active: { true })
                XCTAssertEqual(index, 1)
            } catch { XCTAssertEqual(index, 0) }
        }
        XCTAssertEqual(bodies.count, 2)
        XCTAssertEqual(bodies.first, bodies.last)
    }

    func testQueueEndpointsUseRealClientAndNeverFallBackOn404() async throws {
        let seed = RoomSeed(source(255), playing: true, generation: 1, mode: .all)
        let base = try XCTUnwrap(URL(string: "https://example.invalid/api"))
        for supported in [false, true] {
            let client = APIClient(base: base) { request in
                XCTAssertEqual(request.httpMethod, "POST")
                XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/json")
                let data = try XCTUnwrap(request.httpBody)
                let body = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
                XCTAssertEqual(body["request_id"] as? String, seed.requestID)
                XCTAssertEqual(body["total"] as? Int, seed.refs.count)
                switch request.url?.path {
                case "/api/rooms/queue/part":
                    guard supported else { return (Data(), 404) }
                    let part = try XCTUnwrap(body["part"] as? Int)
                    let expected = Array(seed.refs.dropFirst(part * 100).prefix(100))
                    XCTAssertEqual(body["refs"] as? [String], expected)
                    return (try JSONSerialization.data(withJSONObject: ["part": part, "total": 255]), 200)
                case "/api/rooms/queue/create":
                    XCTAssertTrue(supported)
                    XCTAssertEqual(body["invite"] as? [String], ["ann"])
                    XCTAssertEqual(body["pos"] as? Int, 36)
                    XCTAssertEqual(body["position_ms"] as? Int, 31_000)
                    let room = RoomCore.newRoom(id: "r", host: .init(username: "me"), queue: seed.refs, serverNow: 1)
                    return (try JSONEncoder().encode(room), 201)
                default:
                    XCTFail("Запрещён переход на старое создание пустой комнаты")
                    return (Data(), 400)
                }
            }
            do {
                let result = try await seed.send(invite: ["ann"], post: { try await client.stageRoomQueue($0) },
                    finish: { try await client.createRoom($0) }, active: { true })
                XCTAssertTrue(supported)
                XCTAssertEqual(result.queue.map(\.ref), seed.refs)
            } catch let error as APIError {
                XCTAssertFalse(supported)
                XCTAssertEqual(error.status, 404)
            }
        }
    }
}

import XCTest
@testable import Sonar

/// Перенос скачанного с ПК (`PCFileTransfer`) и его сообщения (`file_list` / `file_chunk`).
@MainActor
final class PCFileTransferTests: XCTestCase {
    /// ПК без сети: файлы в памяти, кусками по `chunk` байт.
    final class FakePC: PCFileSource {
        var files: [String: (track: Track, data: Data)] = [:]
        var order: [String] = []
        var chunk = 4
        var pageSize = 100
        var asked: [(ref: String, offset: Int64)] = []
        var closed = false
        /// В списке есть, а файл уже удалили (`not_found` на запрос куска).
        var gone: Set<String> = []
        /// Подменить файл после первого куска — как будто на ПК его перекачали.
        var replaceAfterFirst: Data?

        func add(_ track: Track, _ data: Data) {
            files[track.ref] = (track, data)
            order.append(track.ref)
        }

        func fileList(from: Int) async throws -> (files: [PCFile], next: Int?) {
            let page = order.dropFirst(from).prefix(pageSize).map { ref -> PCFile in
                let file = files[ref]!
                return PCFile(ref: ref, size: Int64(file.data.count), mime: "audio/mpeg", track: file.track)
            }
            let next = from + page.count < order.count ? from + page.count : nil
            return (page, next)
        }

        func fileChunk(ref: String, offset: Int64) async throws -> PCFileChunk {
            asked.append((ref, offset))
            guard !gone.contains(ref), var file = files[ref] else { throw RemoteSyncError.refused("not_found") }
            if asked.count == 2, let replaced = replaceAfterFirst {
                file.data = replaced
                files[ref] = file
                replaceAfterFirst = nil
            }
            let size = Int64(file.data.count)
            let end = min(size, offset + Int64(chunk))
            let data = offset < size ? file.data.subdata(in: Int(offset)..<Int(end)) : Data()
            return PCFileChunk(ref: ref, offset: offset, size: size, mime: "audio/mpeg", data: data, done: end >= size)
        }

        func close() { closed = true }
    }

    private func makeStore(_ dir: URL) -> DownloadStore {
        let store = DownloadStore(fetcher: FakeFetcher(body: Data()), directory: dir.appendingPathComponent("dl"))
        store.fetchesCovers = false
        return store
    }

    private let mp3 = Data("ID3 это mp3 с ПК".utf8)

    func testCopiesMissingFilesInPages() async throws {
        let dir = tempDirectory()
        let store = makeStore(dir)
        let pc = FakePC()
        pc.pageSize = 1
        pc.add(makeTrack("sc:1", "A"), mp3)
        pc.add(makeTrack("ym:2", "B"), Data("fLaC flac".utf8))
        let transfer = PCFileTransfer(store: store, parts: dir.appendingPathComponent("parts"))
        transfer.isOffline = { false }

        await transfer.run(source: pc)

        XCTAssertNil(transfer.lastError)
        XCTAssertEqual(transfer.lastCount, 2)
        XCTAssertTrue(pc.closed)
        let url = try XCTUnwrap(store.localURL("sc:1"))
        XCTAssertEqual(try Data(contentsOf: url), mp3)
        XCTAssertEqual(store.quality("sc:1"), "С ПК")
        XCTAssertEqual(store.localURL("ym:2")?.pathExtension, "flac", "расширение по содержимому")
    }

    func testResumesFromPart() async throws {
        let dir = tempDirectory()
        let parts = dir.appendingPathComponent("parts")
        try FileManager.default.createDirectory(at: parts, withIntermediateDirectories: true)
        try mp3.prefix(8).write(to: parts.appendingPathComponent(DownloadStore.fileName(ref: "sc:1", ext: "part")))
        let store = makeStore(dir)
        let pc = FakePC()
        pc.add(makeTrack("sc:1", "A"), mp3)
        let transfer = PCFileTransfer(store: store, parts: parts)
        transfer.isOffline = { false }

        await transfer.run(source: pc)

        XCTAssertEqual(pc.asked.first?.offset, 8, "докачка с размера .part")
        XCTAssertEqual(try Data(contentsOf: try XCTUnwrap(store.localURL("sc:1"))), mp3)
    }

    func testSkipsDownloadedAndRemovedOnPC() async throws {
        let dir = tempDirectory()
        let store = makeStore(dir)
        let first = PCFileTransfer(store: store, parts: dir.appendingPathComponent("parts"))
        first.isOffline = { false }
        let pc = FakePC()
        pc.add(makeTrack("sc:1", "A"), mp3)
        await first.run(source: pc)
        XCTAssertTrue(store.isDownloaded("sc:1"))

        let again = FakePC()
        again.add(makeTrack("sc:1", "A"), mp3)
        again.add(makeTrack("sc:gone", "B"), mp3)
        again.gone = ["sc:gone"]
        let second = PCFileTransfer(store: store, parts: dir.appendingPathComponent("parts"))
        second.isOffline = { false }
        await second.run(source: again)

        XCTAssertFalse(again.asked.contains { $0.ref == "sc:1" }, "уже скачанное не тянем")
        XCTAssertNil(second.lastError, "удалённый на ПК файл — не ошибка")
        XCTAssertEqual(second.lastCount, 0)
        XCTAssertEqual(second.total, 0)
    }

    func testFileChangedOnPCRestarts() async throws {
        let dir = tempDirectory()
        let store = makeStore(dir)
        let pc = FakePC()
        pc.add(makeTrack("sc:1", "A"), mp3)
        let fresh = Data("ID3 новая версия файла подлиннее".utf8)
        pc.replaceAfterFirst = fresh
        let transfer = PCFileTransfer(store: store, parts: dir.appendingPathComponent("parts"))
        transfer.isOffline = { false }

        await transfer.run(source: pc)

        XCTAssertNil(transfer.lastError)
        XCTAssertEqual(try Data(contentsOf: try XCTUnwrap(store.localURL("sc:1"))), fresh, "начали заново с новой версией")
    }

    func testOfflineDoesNothing() async {
        let dir = tempDirectory()
        let pc = FakePC()
        pc.add(makeTrack("sc:1", "A"), mp3)
        let transfer = PCFileTransfer(store: makeStore(dir), parts: dir.appendingPathComponent("parts"))
        transfer.isOffline = { true }
        await transfer.run(source: pc)
        XCTAssertTrue(pc.asked.isEmpty)
        XCTAssertNotNil(transfer.lastError)
        XCTAssertTrue(pc.closed)
    }

    // MARK: - Сообщения

    func testEncodesRequests() {
        XCTAssertEqual(RemoteSync.fileList(from: 3, id: "m1"),
                       #"{"body":{"from":3},"id":"m1","type":"file_list","v":\#(RemoteProtocol.version)}"#)
        XCTAssertEqual(RemoteSync.fileGet(ref: "sc:1", offset: 262_144, id: "m2"),
                       #"{"body":{"offset":262144,"ref":"sc:1"},"id":"m2","type":"file_get","v":\#(RemoteProtocol.version)}"#)
    }

    func testDecodesReplies() throws {
        let v = RemoteProtocol.version
        let track = String(decoding: try JSONEncoder().encode(makeTrack("sc:1", "A")), as: UTF8.self)
        let list = #"{"v":\#(v),"type":"file_list","re":"m1","body":{"files":[{"ref":"sc:1","size":3,"mime":"audio/mp4","track":\#(track)}],"next":null}}"#
        let (re, reply) = try RemoteSync.decode(list)
        XCTAssertEqual(re, "m1")
        guard case let .fileList(files, next) = reply else { return XCTFail("\(reply)") }
        XCTAssertEqual(files.map(\.ref), ["sc:1"])
        XCTAssertEqual(files.first?.size, 3)
        XCTAssertNil(next)

        let chunk = #"{"v":\#(v),"type":"file_chunk","re":"m2","body":{"ref":"sc:1","offset":0,"size":3,"mime":"audio/mp4","data":"YWJj","done":true}}"#
        guard case let .fileChunk(got) = try RemoteSync.decode(chunk).reply else { return XCTFail() }
        XCTAssertEqual(got.data, Data("abc".utf8))
        XCTAssertTrue(got.done)

        let error = #"{"v":\#(v),"type":"error","re":"m3","body":{"code":"not_found"}}"#
        XCTAssertEqual(try RemoteSync.decode(error).reply, .error(code: "not_found"))
        XCTAssertThrowsError(try RemoteSync.decode(#"{"v":\#(v),"type":"file_chunk","body":{"ref":1}}"#))
    }
}

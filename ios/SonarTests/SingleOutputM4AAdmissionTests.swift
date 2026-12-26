import Foundation
import XCTest
@testable import Sonar

final class SingleOutputM4AAdmissionTests: XCTestCase {
    typealias Admission = SingleOutputM4AAdmission

    private func u32(_ n: UInt32) -> Data {
        Data([UInt8(n >> 24), UInt8(truncatingIfNeeded: n >> 16),
              UInt8(truncatingIfNeeded: n >> 8), UInt8(truncatingIfNeeded: n)])
    }
    private func u64(_ n: UInt64) -> Data {
        u32(UInt32(n >> 32)) + u32(UInt32(truncatingIfNeeded: n))
    }
    private func atom(_ type: String, _ payload: Data = Data()) -> Data {
        u32(UInt32(payload.count + 8)) + Data(type.utf8) + payload
    }
    private func desc(_ tag: UInt8, _ payload: Data) -> Data {
        precondition(payload.count < 128)
        return Data([tag, UInt8(payload.count)]) + payload
    }
    private var ftyp: Data { atom("ftyp", Data("M4A ".utf8) + u32(0)) }

    /// Byte-only structural fixtures, NOT encoded or decoded musical content.
    private func movie(offset: UInt64, secondOffset: UInt64? = nil,
                       refFlag: UInt32 = 1, refType: String = "url ",
                       extraLocation: Data = Data(), refCount: UInt32 = 1,
                       descriptionIndex: UInt8 = 1, mapIndex: UInt32 = 1,
                       entryType: String = "mp4a", esFlags: UInt8 = 0,
                       objectType: UInt8 = 0x40, streamFlags: UInt8 = 0x15,
                       fixedSizes: Bool = false, co64: Bool = false,
                       sampleCount: UInt32 = 4, extraMovie: Data = Data(),
                       extraTrack: Data = Data()) -> Data {
        let local = atom(refType, u32(refFlag) + extraLocation)
        let dref = atom("dref", u32(0) + u32(refCount) + local)
        let dinf = atom("dinf", dref)
        let config = desc(5, Data([0x12, 0x10]))
        let decoder = desc(4, Data([objectType, streamFlags]) + Data(repeating: 0, count: 11) + config)
        let es = desc(3, Data([0, 1, esFlags]) + decoder + desc(6, Data([2])))
        let esds = atom("esds", u32(0) + es)
        var sampleFields = Data(repeating: 0, count: 28)
        sampleFields[7] = descriptionIndex
        let stsd = atom("stsd", u32(0) + u32(1) + atom(entryType, sampleFields + esds))
        let stts = atom("stts", u32(0) + u32(1) + u32(4) + u32(1024))
        let stsc = atom("stsc", u32(0) + u32(1) + u32(1) + u32(2) + u32(mapIndex))
        let variable = u32(4) + u32(5) + u32(6) + u32(7)
        let stsz = atom("stsz", u32(0) + u32(fixedSizes ? 4 : 0) + u32(sampleCount) + (fixedSizes ? Data() : variable))
        let next = secondOffset ?? offset + (fixedSizes ? 8 : 9)
        let offsets = co64 ? u64(offset) + u64(next) : u32(UInt32(offset)) + u32(UInt32(next))
        let stco = atom(co64 ? "co64" : "stco", u32(0) + u32(2) + offsets)
        let stbl = atom("stbl", stsd + stts + stsc + stsz + stco)
        let minf = atom("minf", atom("smhd") + dinf + stbl)
        let handler = atom("hdlr", u32(0) + u32(0) + Data("soun".utf8) + Data(repeating: 0, count: 12))
        let mdia = atom("mdia", atom("mdhd") + handler + minf)
        let trak = atom("trak", atom("tkhd") + mdia + extraTrack)
        return atom("moov", atom("mvhd") + trak + extraMovie)
    }

    private func fixture(_ moov: (UInt64) -> Data, payloadCount: Int = 32) -> Data {
        ftyp + atom("mdat", Data(repeating: 0, count: payloadCount)) + moov(UInt64(ftyp.count + 8))
    }
    private func inspect(_ data: Data) throws -> Admission.Proof {
        try Admission.inspect(length: UInt64(data.count)) { offset, count in
            data.subdata(in: Int(offset)..<(Int(offset) + count))
        }
    }
    private func rejects(_ data: Data, _ failure: Admission.Failure, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertThrowsError(try inspect(data), file: file, line: line) {
            XCTAssertEqual($0 as? Admission.Failure, failure, file: file, line: line)
        }
    }

    func testLocalDrefAndAllChunkExtentsValidatedWith32And64BitOffsets() throws {
        for wide in [false, true] {
            for fixed in [false, true] {
                let proof = try inspect(fixture { self.movie(offset: $0, fixedSizes: fixed, co64: wide) })
                XCTAssertEqual(proof.sampleCount, 4)
                XCTAssertEqual(proof.chunkCount, 2)
                XCTAssertEqual(proof.mediaBytes, fixed ? 16 : 22)
                XCTAssertLessThan(proof.bytesInspected, 4096)
            }
        }
    }

    func testAACAcceptsOnlyAppleAndConventionalLocalAudioStreamFlags() throws {
        // Both actual native Apple 0x4014 and conventional 0x4015 keep local
        // AudioStream type 5 and upstream bit zero. All other octets fail closed.
        for raw in UInt8.min...UInt8.max {
            let data = fixture { movie(offset: $0, streamFlags: raw) }
            if raw == 0x14 || raw == 0x15 {
                XCTAssertEqual(try inspect(data).sampleCount, 4)
                XCTAssertEqual(try inspect(data).mediaBytes, 22)
            } else {
                rejects(data, .unsupported)
            }
        }
        for streamFlags in [UInt8(0x14), UInt8(0x15)] {
            for objectType in UInt8.min...UInt8.max where objectType != 0x40 {
                rejects(fixture { movie(offset: $0, objectType: objectType, streamFlags: streamFlags) }, .unsupported)
            }
            rejects(fixture { movie(offset: $0, refFlag: 0, streamFlags: streamFlags) }, .externalReference)
            rejects(fixture { movie(offset: $0, esFlags: 0x40, streamFlags: streamFlags) }, .externalReference)
        }
    }

    func testExternalReferencesAndEncryptedOrAmbiguousDescriptionsRejected() {
        rejects(fixture { movie(offset: $0, refFlag: 0) }, .externalReference)
        rejects(fixture { movie(offset: $0, refFlag: 3) }, .externalReference)
        rejects(fixture { movie(offset: $0, extraLocation: Data("local.m4a\0".utf8)) }, .externalReference)
        rejects(fixture { movie(offset: $0, refType: "urn ") }, .externalReference)
        rejects(fixture { movie(offset: $0, refCount: 2) }, .externalReference)
        rejects(fixture { movie(offset: $0, descriptionIndex: 2) }, .externalReference)
        rejects(fixture { movie(offset: $0, descriptionIndex: 0) }, .externalReference)
        rejects(fixture { movie(offset: $0, mapIndex: 2) }, .externalReference)
        rejects(fixture { movie(offset: $0, esFlags: 0x40) }, .externalReference)
        rejects(fixture { movie(offset: $0, entryType: "enca") }, .unsupported)
    }

    func testFragmentedReferenceAndMultitrackStructuresRejected() {
        rejects(fixture { movie(offset: $0, extraMovie: atom("mvex")) }, .unsupported)
        rejects(fixture { movie(offset: $0, extraMovie: atom("rmra")) }, .unsupported)
        rejects(fixture { movie(offset: $0, extraMovie: atom("cmov")) }, .unsupported)
        rejects(fixture { movie(offset: $0, extraMovie: atom("trak")) }, .malformed)
        rejects(fixture { movie(offset: $0, extraTrack: atom("tref")) }, .unsupported)
        rejects(fixture { movie(offset: $0) } + atom("moof"), .unsupported)
        let meta = atom("meta", u32(0) + atom("iloc"))
        rejects(fixture { movie(offset: $0, extraMovie: meta) }, .unsupported)
    }

    func testUnsupportedDiagnosticPreservesRejectionAndReportsOnlyStageAndHexBox() {
        let data = fixture { movie(offset: $0, extraTrack: atom("tref", Data(repeating: 0x41, count: 32))) }
        var sites: [Admission.UnsupportedSite] = []
        XCTAssertThrowsError(try Admission.inspect(length: UInt64(data.count), onUnsupported: {
            sites.append($0)
        }) { offset, count in
            data.subdata(in: Int(offset)..<(Int(offset) + count))
        }) { XCTAssertEqual($0 as? Admission.Failure, .unsupported) }
        XCTAssertEqual(sites.count, 1)
        XCTAssertEqual(sites.first?.stage, "child.trak")
        XCTAssertEqual(sites.first?.boxTypeHex, "74726566")
        XCTAssertNil(sites.first?.value)
        XCTAssertEqual(sites.first?.description, "child.trak box=74726566")
    }

    func testLocalByteBoundsAndMalformedTablesRejected() {
        rejects(fixture { _ in movie(offset: 0) }, .malformed)
        rejects(fixture { movie(offset: $0, secondOffset: $0 + 1) }, .malformed)
        rejects(fixture { movie(offset: $0, secondOffset: $0 + 30) }, .malformed)
        rejects(fixture({ movie(offset: $0) }, payloadCount: 16), .malformed)
        rejects(fixture { movie(offset: $0, sampleCount: 3) }, .malformed)
        rejects(fixture { movie(offset: $0, sampleCount: UInt32(Admission.maximumSamples + 1)) }, .limit)
        var truncated = fixture { movie(offset: $0) }
        truncated.removeLast()
        rejects(truncated, .malformed)
        rejects(ftyp + u32(1) + Data("mdat".utf8) + u64(UInt64.max), .malformed)
        rejects(ftyp + u32(0) + Data("moov".utf8), .unsupported)
    }

    func testSparseGigabyteMediaIsSkippedAndReadBoundEnforced() throws {
        let mdatSize: UInt32 = 1_000_000_000
        let prefix = ftyp + u32(mdatSize) + Data("mdat".utf8)
        let movieStart = UInt64(ftyp.count) + UInt64(mdatSize)
        let suffix = movie(offset: UInt64(prefix.count), co64: true)
        let length = movieStart + UInt64(suffix.count)
        var readBytes = 0
        let proof = try Admission.inspect(length: length) { offset, count in
            XCTAssertLessThanOrEqual(count, Admission.maximumReadSize)
            readBytes += count
            if offset + UInt64(count) <= UInt64(prefix.count) {
                return prefix.subdata(in: Int(offset)..<(Int(offset) + count))
            }
            if offset >= movieStart {
                let local = Int(offset - movieStart)
                return suffix.subdata(in: local..<(local + count))
            }
            // No parser read is permitted inside the giant media payload.
            XCTFail("unexpected media payload read")
            throw Admission.Failure.malformed
        }
        XCTAssertEqual(proof.mediaBytes, 22)
        XCTAssertEqual(proof.bytesInspected, readBytes)
        XCTAssertLessThan(readBytes, 4096)
        var calls = 0
        XCTAssertThrowsError(try Admission.inspect(length: Admission.maximumFileBytes + 1) { _, _ in
            calls += 1
            return Data()
        })
        XCTAssertEqual(calls, 0)
    }

    func testBoxCountAndReaderShortReadLimits() {
        var tooMany = Data()
        for _ in 0...Admission.maximumBoxes { tooMany += atom("free") }
        rejects(tooMany, .limit)
        XCTAssertThrowsError(try Admission.inspect(length: 16) { _, _ in Data([0, 0]) }) {
            XCTAssertEqual($0 as? Admission.Failure, .malformed)
        }
    }

    func testFileAdmissionRequiresExactLocalLengthAndRejectsSymlink() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let data = fixture { movie(offset: $0) }
        let file = root.appendingPathComponent("test.m4a")
        try data.write(to: file)
        XCTAssertEqual(try Admission.inspect(url: file, expectedBytes: Int64(data.count)).sampleCount, 4)
        XCTAssertThrowsError(try Admission.inspect(url: file, expectedBytes: Int64(data.count + 1)))
        let symlink = root.appendingPathComponent("symlink.m4a")
        try FileManager.default.createSymbolicLink(at: symlink, withDestinationURL: file)
        XCTAssertThrowsError(try Admission.inspect(url: symlink, expectedBytes: Int64(data.count)))
        let nonlocal = try XCTUnwrap(URL(string: "https://example.invalid/test.m4a"))
        XCTAssertThrowsError(try Admission.inspect(url: nonlocal, expectedBytes: Int64(data.count))) {
            XCTAssertEqual($0 as? Admission.Failure, .notLocal)
        }
    }
}

import Foundation

/// Bounded ISO BMFF proof for the local bytes of one ordinary AAC audio track.
/// Not a decoder or DRM check. The caller must separately enforce immutable
/// DownloadStore authorization and AVURLAsset forbidAll + protected-content checks.
enum SingleOutputM4AAdmission {
    enum Failure: Error, Equatable { case notLocal, sizeMismatch, malformed, unsupported, externalReference, limit }
    /// Optional structural diagnostic for authorized synthetic-file tests. Never includes
    /// filename, metadata values, URLs, media bytes or descriptor payloads. Runtime callers
    /// supply no callback; public Failure categories and admission decisions are unchanged.
    struct UnsupportedSite: Equatable, Sendable, CustomStringConvertible {
        let stage: String
        let boxTypeHex: String?
        let value: UInt32?
        var description: String {
            stage + (boxTypeHex.map { " box=\($0)" } ?? "") + (value.map { " value=\($0)" } ?? "")
        }
    }
    struct Proof: Equatable, Sendable {
        let sampleCount: Int
        let chunkCount: Int
        let mediaBytes: UInt64
        let bytesInspected: Int
    }
    static let maximumFileBytes: UInt64 = 8 * 1024 * 1024 * 1024
    static let maximumReadBytes = 8 * 1024 * 1024
    static let maximumReadSize = 4096
    static let maximumBoxes = 4096
    static let maximumSamples = 1_000_000
    static let maximumChunks = 65_536

    static func inspect(url: URL, expectedBytes: Int64,
                        onUnsupported: ((UnsupportedSite) -> Void)? = nil) throws -> Proof {
        guard url.isFileURL, (url.host ?? "").isEmpty || url.host == "localhost",
              let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey]),
              values.isRegularFile == true, values.isSymbolicLink != true else { throw Failure.notLocal }
        guard expectedBytes > 0 else { throw Failure.sizeMismatch }
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        let length = try file.seekToEnd()
        guard UInt64(expectedBytes) == length else { throw Failure.sizeMismatch }
        return try inspect(length: length, onUnsupported: onUnsupported) { offset, count in
            try file.seek(toOffset: offset)
            return try file.read(upToCount: count) ?? Data()
        }
    }

    /// Test-only injection seam; a read closure never conveys authorization.
    static func inspect(length: UInt64, readAt: @escaping (UInt64, Int) throws -> Data) throws -> Proof {
        try inspect(length: length, onUnsupported: nil, readAt: readAt)
    }

    static func inspect(length: UInt64, onUnsupported: ((UnsupportedSite) -> Void)?,
                        readAt: @escaping (UInt64, Int) throws -> Data) throws -> Proof {
        guard length >= 8 else { throw Failure.malformed }
        guard length <= maximumFileBytes else { throw Failure.limit }
        return try Parser(length: length, readAt: readAt, onUnsupported: onUnsupported).run()
    }

    private struct Box {
        let type: String
        let payload, end: UInt64
        var count: UInt64 { end - payload }
    }
    private struct Mapping { let firstChunk, samplesPerChunk: Int }

    private final class Parser {
        let length: UInt64
        let readAt: (UInt64, Int) throws -> Data
        private var bytesRead = 0
        private var boxCount = 0
        private let onUnsupported: ((UnsupportedSite) -> Void)?
        init(length: UInt64, readAt: @escaping (UInt64, Int) throws -> Data,
             onUnsupported: ((UnsupportedSite) -> Void)?) {
            self.length = length; self.readAt = readAt; self.onUnsupported = onUnsupported
        }
        private func unsupported(_ stage: String, box: String? = nil, value: UInt32? = nil) -> Failure {
            // Fixed stage IDs; hex avoids accidental control characters even for malformed FourCC.
            if let onUnsupported {
                let hex = box.map { String($0.utf8.prefix(12).map { String(format: "%02x", $0) }.joined()) }
                onUnsupported(UnsupportedSite(stage: stage, boxTypeHex: hex, value: value))
            }
            return .unsupported
        }
        private func bytes(_ offset: UInt64, _ count: Int) throws -> [UInt8] {
            try Task.checkCancellation()
            guard count > 0, count <= maximumReadSize else { throw Failure.limit }
            guard offset <= length, UInt64(count) <= length - offset else { throw Failure.malformed }
            guard bytesRead <= maximumReadBytes - count else { throw Failure.limit }
            bytesRead += count
            let data = try readAt(offset, count)
            guard data.count == count else { throw Failure.malformed }
            return Array(data)
        }
        private static func u32(_ b: [UInt8], _ i: Int = 0) -> UInt32 {
            b[i..<(i + 4)].reduce(0) { ($0 << 8) | UInt32($1) }
        }
        private static func u64(_ b: [UInt8], _ i: Int = 0) -> UInt64 {
            b[i..<(i + 8)].reduce(0) { ($0 << 8) | UInt64($1) }
        }
        private static func type(_ b: [UInt8], _ i: Int = 0) -> String {
            String(decoding: b[i..<(i + 4)], as: UTF8.self)
        }
        private func box(_ start: UInt64, limit: UInt64, top: Bool = false) throws -> Box {
            guard start <= limit, limit - start >= 8 else { throw Failure.malformed }
            guard boxCount < maximumBoxes else { throw Failure.limit }
            boxCount += 1
            let h = try bytes(start, 8)
            let raw = Self.u32(h), type = Self.type(h, 4)
            let size, head: UInt64
            if raw == 1 {
                guard limit - start >= 16 else { throw Failure.malformed }
                size = Self.u64(try bytes(start + 8, 8)); head = 16
            } else if raw == 0 {
                guard top && type == "mdat" else { throw unsupported("box.openEnded", box: type) }
                size = limit - start; head = 8
            } else { size = UInt64(raw); head = 8 }
            guard size >= head, size <= limit - start else { throw Failure.malformed }
            return Box(type: type, payload: start + head, end: start + size)
        }
        private func children(from start: UInt64, to end: UInt64, top: Bool = false) throws -> [Box] {
            guard start <= end else { throw Failure.malformed }
            var result: [Box] = []
            var next = start
            while next < end {
                let b = try box(next, limit: end, top: top)
                result.append(b); next = b.end
            }
            return result
        }
        private func children(_ parent: Box, allowed: Set<String>) throws -> [Box] {
            let list = try children(from: parent.payload, to: parent.end)
            if let unexpected = list.first(where: { !allowed.contains($0.type) }) {
                throw unsupported("child." + parent.type, box: unexpected.type)
            }
            return list
        }
        private func unique(_ list: [Box], _ type: String) throws -> Box {
            let found = list.filter { $0.type == type }
            guard found.count == 1, let box = found.first else { throw Failure.malformed }
            return box
        }
        private func optionalUnique(_ list: [Box], _ type: String) throws -> Box? {
            let found = list.filter { $0.type == type }
            guard found.count <= 1 else { throw Failure.malformed }
            return found.first
        }
        private func table(_ box: Box, stride: UInt64, maximum: Int) throws -> Int {
            guard box.count >= 8 else { throw Failure.malformed }
            let h = try bytes(box.payload, 8)
            guard Self.u32(h) == 0 else { throw unsupported("table.fullBox", box: box.type, value: Self.u32(h)) }
            let n = Int(Self.u32(h, 4))
            guard n > 0 else { throw Failure.malformed }
            guard n <= maximum else { throw Failure.limit }
            guard UInt64(n) * stride == box.count - 8 else { throw Failure.malformed }
            return n
        }
        /// Apple tags/artwork are opaque; never interpret metadata values or follow links.
        /// Reject unknown metadata structure (including item location/reference tables).
        private func metadata(_ box: Box) throws {
            if box.type == "udta" {
                let list = try children(box, allowed: ["meta", "free", "skip"])
                if let meta = try optionalUnique(list, "meta") { try metadata(meta) }
            } else {
                guard box.count >= 4 else { throw unsupported("metadata.size") }
                let versionFlags = Self.u32(try bytes(box.payload, 4))
                guard versionFlags == 0 else { throw unsupported("metadata.fullBox", value: versionFlags) }
                let list = try children(from: box.payload + 4, to: box.end)
                if let unexpected = list.first(where: { !["hdlr", "ilst", "keys", "free", "skip"].contains($0.type) }) {
                    throw unsupported("metadata.child", box: unexpected.type)
                }
                for kind in ["hdlr", "keys", "ilst"] { _ = try optionalUnique(list, kind) }
            }
        }
        private func reference(_ dinf: Box) throws {
            let dref = try unique(children(dinf, allowed: ["dref", "free", "skip"]), "dref")
            guard dref.count >= 8 else { throw Failure.malformed }
            let h = try bytes(dref.payload, 8)
            guard Self.u32(h) == 0 else { throw unsupported("dref.fullBox", value: Self.u32(h)) }
            guard Self.u32(h, 4) == 1 else { throw Failure.externalReference }
            let entry = try box(dref.payload + 8, limit: dref.end)
            // version 0, flags exactly 1 and no location string (including local aliases).
            guard entry.type == "url ", entry.count == 4, entry.end == dref.end,
                  Self.u32(try bytes(entry.payload, 4)) == 1 else { throw Failure.externalReference }
        }
        /// ES descriptors can themselves carry an external URL even when dref
        /// is self-contained. Accept only the ordinary local MPEG-4 AAC ES shape.
        private func checkESDS(_ esds: Box) throws {
            guard esds.count >= 8, esds.count <= UInt64(maximumReadSize) else { throw unsupported("esds.size") }
            let data = try bytes(esds.payload, Int(esds.count))
            guard Self.u32(data) == 0 else { throw unsupported("esds.fullBox", value: Self.u32(data)) }
            func desc(_ start: Int, limit: Int) throws -> (tag: UInt8, payload: Int, end: Int) {
                guard start < limit else { throw Failure.malformed }
                var pos = start + 1, n = 0
                for _ in 0..<4 {
                    guard pos < limit else { throw Failure.malformed }
                    let b = data[pos]
                    pos += 1
                    n = n * 128 + Int(b & 0x7f)
                    if b & 0x80 == 0 {
                        guard n <= limit - pos else { throw Failure.malformed }
                        return (data[start], pos, pos + n)
                    }
                }
                throw Failure.malformed
            }
            let es = try desc(4, limit: data.count)
            guard es.tag == 3, es.end == data.count, es.end - es.payload >= 3 else { throw unsupported("esds.es", value: UInt32(es.tag)) }
            let flags = data[es.payload + 2]
            guard flags & 0x40 == 0 else { throw Failure.externalReference }
            guard flags & 0xa0 == 0 else { throw unsupported("esds.flags", value: UInt32(flags)) }
            let decoder = try desc(es.payload + 3, limit: es.end)
            guard decoder.tag == 4, decoder.end - decoder.payload >= 13 else {
                throw unsupported("esds.decoderShape", value: UInt32(decoder.tag))
            }
            let objectType = data[decoder.payload], streamFlags = data[decoder.payload + 1]
            // MPEG-4 audio OTI 0x40, AudioStream 0x05, upstream=0. Permit only the
            // reserved bit to vary: native Apple AAC writer emits 0x14 (verified on
            // simulator), conventional encoder 0x15. Neither changes local dref/ES
            // URL restrictions, and AVFoundation independently checks actual AAC.
            guard objectType == 0x40, streamFlags == 0x14 || streamFlags == 0x15 else {
                throw unsupported("esds.decoderType", value: UInt32(objectType) * 256 + UInt32(streamFlags))
            }
            let specific = try desc(decoder.payload + 13, limit: decoder.end)
            guard specific.tag == 5, specific.payload < specific.end, specific.end == decoder.end else {
                throw unsupported("esds.specific", value: UInt32(specific.tag))
            }
            let sl = try desc(decoder.end, limit: es.end)
            guard sl.tag == 6, sl.end - sl.payload == 1, sl.end == es.end else {
                throw unsupported("esds.slShape", value: UInt32(sl.tag))
            }
            guard data[sl.payload] == 2 else { throw unsupported("esds.slConfig", value: UInt32(data[sl.payload])) }
        }

        private func audioSampleDescription(_ stsd: Box) throws {
            guard stsd.count >= 8 else { throw Failure.malformed }
            let h = try bytes(stsd.payload, 8)
            guard Self.u32(h) == 0, Self.u32(h, 4) == 1 else { throw unsupported("stsd.header", value: Self.u32(h)) }
            let entry = try box(stsd.payload + 8, limit: stsd.end)
            guard entry.type == "mp4a", entry.end == stsd.end, entry.count >= 28 else { throw unsupported("stsd.entry", box: entry.type) }
            let fields = try bytes(entry.payload, 28)
            guard fields[0..<6].allSatisfy({ $0 == 0 }), fields[6] == 0, fields[7] == 1 else {
                throw Failure.externalReference
            }
            guard fields[8] == 0, fields[9] == 0 else { throw unsupported("stsd.version", value: UInt32(fields[8]) * 256 + UInt32(fields[9])) }
            let extensions = try children(from: entry.payload + 28, to: entry.end)
            if let unexpected = extensions.first(where: { !["esds", "btrt", "chan", "free", "skip"].contains($0.type) }) {
                throw unsupported("stsd.extension", box: unexpected.type)
            }
            try checkESDS(unique(extensions, "esds"))
        }
        private func mappings(_ stsc: Box) throws -> [Mapping] {
            let count = try table(stsc, stride: 12, maximum: maximumChunks)
            var result: [Mapping] = []
            result.reserveCapacity(count)
            for i in 0..<count {
                let b = try bytes(stsc.payload + 8 + UInt64(i) * 12, 12)
                let first = Int(Self.u32(b)), samples = Int(Self.u32(b, 4))
                guard Self.u32(b, 8) == 1 else { throw Failure.externalReference }
                guard first > (result.last?.firstChunk ?? 0), samples > 0, samples <= maximumSamples else {
                    throw Failure.malformed
                }
                result.append(Mapping(firstChunk: first, samplesPerChunk: samples))
            }
            guard result.first?.firstChunk == 1 else { throw Failure.malformed }
            return result
        }
        private func sampleSizes(_ stsz: Box) throws -> (count: Int, fixed: UInt64) {
            guard stsz.count >= 12 else { throw Failure.malformed }
            let h = try bytes(stsz.payload, 12)
            guard Self.u32(h) == 0 else { throw unsupported("stsz.fullBox", value: Self.u32(h)) }
            let fixed = UInt64(Self.u32(h, 4)), count = Int(Self.u32(h, 8))
            guard count > 0 else { throw Failure.malformed }
            guard count <= maximumSamples else { throw Failure.limit }
            guard stsz.count - 12 == (fixed == 0 ? UInt64(count) * 4 : 0) else { throw Failure.malformed }
            return (count, fixed)
        }
        private func checkTiming(_ stts: Box, sampleCount: Int) throws {
            let count = try table(stts, stride: 8, maximum: maximumChunks)
            var handled = 0
            for i in 0..<count {
                let b = try bytes(stts.payload + 8 + UInt64(i) * 8, 8)
                let n = Int(Self.u32(b)), delta = Self.u32(b, 4)
                guard n > 0, delta > 0, n <= sampleCount - handled else { throw Failure.malformed }
                handled += n
            }
            guard handled == sampleCount else { throw Failure.malformed }
        }
        /// Stream stsz in 4 KiB pages; prove each chunk's full byte extent lies in local mdat.
        private func checkChunkExtents(stsz: Box, offsets: Box, mapping: [Mapping],
                                       media: [Box], sizes: (count: Int, fixed: UInt64)) throws -> (Int, UInt64) {
            let stride: UInt64 = offsets.type == "co64" ? 8 : 4
            let chunks = try table(offsets, stride: stride, maximum: maximumChunks)
            guard let lastMapping = mapping.last, lastMapping.firstChunk <= chunks else { throw Failure.malformed }
            var sample = 0, run = 0
            var page: [UInt8] = [], pageStart = -1
            var previousEnd: UInt64 = 0, total: UInt64 = 0

            func size(at index: Int) throws -> UInt64 {
                if sizes.fixed > 0 { return sizes.fixed }
                if index < pageStart || index >= pageStart + page.count / 4 {
                    pageStart = index
                    let n = min(maximumReadSize / 4, sizes.count - index)
                    page = try bytes(stsz.payload + 12 + UInt64(index) * 4, n * 4)
                }
                return UInt64(Self.u32(page, (index - pageStart) * 4))
            }
            for chunk in 1...chunks {
                if run + 1 < mapping.count, mapping[run + 1].firstChunk == chunk { run += 1 }
                let n = mapping[run].samplesPerChunk
                guard n <= sizes.count - sample else { throw Failure.malformed }
                var span: UInt64 = 0
                for _ in 0..<n {
                    let bytes = try size(at: sample)
                    guard bytes > 0, bytes <= length - span else { throw Failure.malformed }
                    span += bytes; sample += 1
                }
                let b = try bytes(offsets.payload + 8 + UInt64(chunk - 1) * stride, Int(stride))
                let start = stride == 8 ? Self.u64(b) : UInt64(Self.u32(b))
                guard start >= previousEnd, start <= length, span <= length - start,
                      media.contains(where: { start >= $0.payload && start + span <= $0.end }) else {
                    throw Failure.malformed
                }
                previousEnd = start + span
                guard span <= length - total else { throw Failure.malformed }
                total += span
            }
            guard sample == sizes.count else { throw Failure.malformed }
            return (chunks, total)
        }
        func run() throws -> Proof {
            let top = try children(from: 0, to: length, top: true)
            if let unexpected = top.first(where: { !["ftyp", "moov", "mdat", "free", "skip", "wide"].contains($0.type) }) {
                throw unsupported("top.child", box: unexpected.type)
            }
            let brand = try unique(top, "ftyp")
            guard brand.count >= 8, brand.count <= 256, brand.count % 4 == 0 else { throw unsupported("ftyp.size") }
            let brandData = try bytes(brand.payload, Int(brand.count))
            guard ["M4A ", "isom", "mp42", "mp41"].contains(Self.type(brandData)) else { throw unsupported("ftyp.brand", box: Self.type(brandData)) }
            let media = top.filter { $0.type == "mdat" && $0.count > 0 }
            guard !media.isEmpty, media.count <= 16 else { throw Failure.malformed }
            let movie = try children(unique(top, "moov"), allowed: ["mvhd", "trak", "udta", "meta", "free", "skip"])
            _ = try unique(movie, "mvhd")
            for type in ["udta", "meta"] { if let meta = try optionalUnique(movie, type) { try metadata(meta) } }
            let track = try children(unique(movie, "trak"), allowed: ["tkhd", "mdia", "edts", "free", "skip"])
            _ = try unique(track, "tkhd")
            if let edits = try optionalUnique(track, "edts") {
                _ = try unique(children(edits, allowed: ["elst", "free", "skip"]), "elst")
            }
            let mdia = try children(unique(track, "mdia"), allowed: ["mdhd", "hdlr", "minf", "free", "skip"])
            _ = try unique(mdia, "mdhd")
            let handler = try unique(mdia, "hdlr")
            guard handler.count >= 24 else { throw Failure.malformed }
            let h = try bytes(handler.payload, 12)
            guard Self.u32(h) == 0, Self.type(h, 8) == "soun" else { throw unsupported("hdlr.type", box: Self.type(h, 8), value: Self.u32(h)) }
            let minf = try children(unique(mdia, "minf"), allowed: ["smhd", "dinf", "stbl", "free", "skip"])
            _ = try unique(minf, "smhd")
            try reference(unique(minf, "dinf"))
            let stbl = try children(unique(minf, "stbl"), allowed: ["stsd", "stts", "stsc", "stsz", "stco", "co64",
                "stss", "ctts", "sbgp", "sgpd", "sdtp", "free", "skip"])
            try audioSampleDescription(unique(stbl, "stsd"))
            let mappings = try mappings(unique(stbl, "stsc"))
            let stsz = try unique(stbl, "stsz")
            let sizes = try sampleSizes(stsz)
            try checkTiming(unique(stbl, "stts"), sampleCount: sizes.count)
            let offsets = stbl.filter { $0.type == "stco" || $0.type == "co64" }
            guard offsets.count == 1 else { throw Failure.malformed }
            let (chunks, mediaBytes) = try checkChunkExtents(stsz: stsz, offsets: offsets[0],
                                                           mapping: mappings, media: media, sizes: sizes)
            return Proof(sampleCount: sizes.count, chunkCount: chunks, mediaBytes: mediaBytes, bytesInspected: bytesRead)
        }
    }
}

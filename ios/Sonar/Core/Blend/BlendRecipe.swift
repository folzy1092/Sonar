import CryptoKit
import Foundation

/// Местная привязка сохраняет только отпечатки и положения. В переносимой записи нет
/// постоянного идентификатора даже для одинаковых файлов. Формат совпадает с recipe.ts.
enum BlendRecipe {
    enum Failure: Error, Equatable { case format, missing, changed }
    static let maxLength = 256

    private struct Payload: Codable {
        let version: Int
        let kind: String
        let start, end, swap: Double
        let salt, pair: String
        var marks: BlendPreview.Marks { .init(start: start, end: end, swap: swap) }
    }

    static func hex(_ bytes: some Sequence<UInt8>) -> String {
        bytes.map { String(format: "%02x", $0) }.joined()
    }

    static func digest(_ data: Data) -> String { hex(SHA256.hash(data: data)) }

    /// Число JSON.stringify, включая малые поправки тона и отрицательный ноль.
    static func number(_ value: Double) -> String {
        if value == 0 { return "0" }
        let text = String(value)
        if text.hasSuffix(".0") { return String(text.dropLast(2)) }
        let parts = text.split(separator: "e")
        guard parts.count == 2, let exponent = Int(parts[1]) else { return text }
        guard (-6...20).contains(exponent) else {
            return String(parts[0]) + "e" + (exponent >= 0 ? "+" : "") + String(exponent)
        }
        let sign = value < 0 ? "-" : ""
        let digits = parts[0].filter(\.isNumber)
        if exponent < 0 { return sign + "0." + String(repeating: "0", count: -1 - exponent) + digits }
        if exponent + 1 >= digits.count {
            return sign + digits + String(repeating: "0", count: exponent + 1 - digits.count)
        }
        return sign + digits.prefix(exponent + 1) + "." + digits.dropFirst(exponent + 1)
    }

    static func edition(_ tool: BlendPreview, first: String, second: String) -> String {
        let p = tool.plan
        let fields = [
            "\"\(first)\"", "\"\(second)\"", number(tool.bpmA), number(tool.bpmB), "\"\(p.kind.rawValue)\"",
            number(p.outMs), number(p.endAMs), number(p.inMs), String(p.inAtBar), String(p.bars),
            number(p.tempoA), number(p.tempoB), String(p.sync), number(p.beatRatio), number(p.shift),
            number(p.gainDb), p.bassSwapBar.map(number) ?? "null"
        ] + (p.vocalPickup == true ? ["\"vocalPickup\""] : [])
        return digest(Data(("[" + fields.joined(separator: ",") + "]").utf8))
    }

    private static func code(_ tool: BlendPreview, _ d: BlendPreview.Marks, salt: String, pair: String) -> String {
        #"{"version":1,"kind":"\#(tool.plan.kind.rawValue)","start":\#(number(d.start)),"end":\#(number(d.end)),"swap":\#(number(d.swap)),"salt":"\#(salt)","pair":"\#(pair)"}"#
    }

    private static func pair(_ salt: String, _ edition: String) -> String {
        digest(Data(#"["sonar-blend-1","\#(salt)","\#(edition)"]"#.utf8))
    }

    static func export(_ tool: BlendPreview, marks: BlendPreview.Marks, edition: String) throws -> String {
        guard tool.clip(marks) != nil else { throw Failure.format }
        let salt = hex((0..<16).map { _ in UInt8.random(in: .min ... .max) })
        return code(tool, marks, salt: salt, pair: pair(salt, edition))
    }

    /// Проверяем структуру до открытия файлов, запрещаем лишние и повторяющиеся поля.
    struct Import {
        let marks: BlendPreview.Marks
        private let salt, fingerprint: String

        init(_ raw: String, tool: BlendPreview) throws {
            guard raw.utf16.count <= maxLength else { throw Failure.format }
            let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            func lowerHex(_ value: String, _ count: Int) -> Bool {
                value.utf8.count == count && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
            }
            guard let payload = try? JSONDecoder().decode(Payload.self, from: Data(text.utf8)),
                  payload.version == 1, payload.kind == tool.plan.kind.rawValue,
                  lowerHex(payload.salt, 32), lowerHex(payload.pair, 64),
                  code(tool, payload.marks, salt: payload.salt, pair: payload.pair) == text,
                  tool.clip(payload.marks) != nil else { throw Failure.format }
            marks = payload.marks
            salt = payload.salt
            fingerprint = payload.pair
        }

        func checked(edition: String) throws -> BlendPreview.Marks {
            guard pair(salt, edition) == fingerprint else { throw Failure.changed }
            return marks
        }
    }
}

struct BlendPreviewStore: Sendable {
    struct Slot: Encodable, Hashable, Sendable {
        let ref: String
        let index: Int
        let playlist, occurrence: String?
    }
    struct Address: Encodable, Hashable, Sendable {
        let owner, context: String
        let a, b: Slot
    }
    private struct Saved: Codable {
        let version: Int
        let edition: String
        let marks: BlendPreview.Marks
    }
    private let file: URL

    init(_ address: Address, directory: URL) throws {
        guard !address.owner.isEmpty, address.a.index >= 0, address.b.index >= 0,
              address.a.index != address.b.index, !address.a.ref.isEmpty, !address.b.ref.isEmpty else {
            throw BlendRecipe.Failure.changed
        }
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys
        let key = BlendRecipe.digest(try encoder.encode(address))
        file = directory.appendingPathComponent("blend-previews-v1").appendingPathComponent(key)
    }

    func snapshot() throws -> Data? {
        guard FileManager.default.fileExists(atPath: file.path) else { return nil }
        let size = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize
        guard let size, size <= 1024 else { throw BlendRecipe.Failure.format }
        return try Data(contentsOf: file)
    }

    func change(_ tool: BlendPreview, edition: String, expected: Data?, save: BlendPreview.Marks?) throws -> BlendPreview.Marks {
        guard try snapshot() == expected else { throw BlendRecipe.Failure.changed }
        if let save {
            guard tool.clip(save) != nil else { throw BlendRecipe.Failure.format }
            let bytes = try JSONEncoder().encode(Saved(version: 1, edition: edition, marks: save))
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try bytes.write(to: file, options: .atomic)
            return save
        }
        guard let expected, let value = try? JSONDecoder().decode(Saved.self, from: expected),
              value.version == 1, value.edition == edition, tool.clip(value.marks) != nil else {
            throw BlendRecipe.Failure.changed
        }
        return value.marks
    }
}

/// Проверяем не только видимую пару. После быстрого входа и выхода, смены очереди,
/// передачи на другое устройство или входа в комнату старый результат уже не действует.
struct BlendPreviewLease: Equatable, Sendable {
    let address: BlendPreviewStore.Address
    let session: String
    let position: Double
    let queue, selection, plan, handoff, room: Int
    let privacy, revision: UInt64
    let intent: Int
    let entryA, entryB: UUID?

    @MainActor
    func edition(_ tool: BlendPreview, current: () -> Self?, read: (Bool) async throws -> String) async throws -> String {
        func check() throws {
            try Task.checkCancellation()
            guard current() == self else { throw BlendRecipe.Failure.changed }
        }
        try check()
        let a = try await read(true)
        try check()
        let b = try await read(false)
        try check()
        return BlendRecipe.edition(tool, first: a, second: b)
    }
}

extension BlendRecipe {
    /// Вызывает только владелец локального снимка. Сеть и резолвер трека не участвуют.
    static func fileDigest(_ url: URL, bytes: Int64) async throws -> String {
        guard url.isFileURL, bytes > 0 else { throw Failure.missing }
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var hash = SHA256(), remaining = bytes
        while remaining > 0 {
            try Task.checkCancellation()
            guard let data = try handle.read(upToCount: Int(min(remaining, 256 * 1024))), !data.isEmpty else {
                throw Failure.changed
            }
            hash.update(data: data)
            remaining -= Int64(data.count)
        }
        guard try handle.read(upToCount: 1)?.isEmpty != false else { throw Failure.changed }
        return hex(hash.finalize())
    }
}

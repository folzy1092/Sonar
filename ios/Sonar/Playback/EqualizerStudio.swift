import CryptoKit
import Foundation
import Observation

/// Смешиваются только значения полос, включая нулевые. Промежуточная
/// кривая хранится в памяти, сохранение в активный слой — отдельное действие.
struct EqualizerBlend: Equatable {
    enum Side { case a, b }
    let original: [Double]
    private(set) var left: Equalizer.Preset
    private(set) var right: Equalizer.Preset
    private(set) var side = Side.b
    var balance = 0.0
    let revision: Int

    init(_ gains: [Double], name: String, revision: Int) {
        original = gains
        self.revision = revision
        left = .init(name: name, gains: gains)
        right = left
    }

    mutating func listen(_ next: Side) {
        side = next
        balance = next == .a ? 0 : 1
    }

    mutating func pick(_ preset: Equalizer.Preset) {
        guard EqualizerStudio.valid(preset.gains) else { return }
        if side == .a { left = preset } else { right = preset }
        listen(side)
    }

    var gains: [Double] {
        let part = balance.isFinite ? min(1, max(0, balance)) : 0
        if part == 0 { return left.gains }
        if part == 1 { return right.gains }
        return zip(left.gains, right.gains).map { Equalizer.clamp($0 + ($1 - $0) * part) }
    }
}

/// Профили этого устройства не попадают в SettingsStore, синхронизацию или файлы настроек.
/// Даже в локальном архиве хранится только отпечаток конкретного выхода, без его имени.
@Observable @MainActor final class EqualizerStudio {
    enum Device: String, Codable, CaseIterable {
        case phones, speaker, car

        var title: String {
            switch self {
            case .phones: "Наушники"
            case .speaker: "Колонка"
            case .car: "Машина"
            }
        }
    }

    enum Layer: Equatable { case track, session, device(Device), general }
    struct Output: Equatable, Sendable {
        fileprivate let key: String
        init?(type: String, uid: String) {
            guard !type.isEmpty, !uid.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
            key = SHA256.hash(data: Data((type + "\u{0}" + uid).utf8)).map { String(format: "%02x", $0) }.joined()
        }
    }

    private struct Archive: Codable {
        var curves: [String: [Double]] = [:]
        var links: [String: Device] = [:]
        var valid: Bool {
            curves.allSatisfy { Device(rawValue: $0.key) != nil && EqualizerStudio.valid($0.value) }
                && links.count <= 64 && links.allSatisfy { key, value in
                    key.utf8.count == 64 && key.allSatisfy { $0.isASCII && $0.isHexDigit } && curves[value.rawValue] != nil
                }
        }
    }

    private var file: URL?
    private var epoch: Int?
    private var archive = Archive()
    private var trackChoice: Bool?
    private(set) var output: Output?
    private(set) var active: Device?
    private(set) var session: [Double]?
    private(set) var revision = 0
    private(set) var ready = false
    var error = false
    var preview: [Double]?
    var audition: EqualizerAudition?

    var bound: Device? { output.flatMap { archive.links[$0.key] } }
    var linkCount: Int { archive.links.count }
    func has(_ device: Device) -> Bool { archive.curves[device.rawValue] != nil }

    nonisolated static func valid(_ curve: [Double]) -> Bool {
        curve.count == Equalizer.frequencies.count && curve.allSatisfy { $0.isFinite && abs($0) <= Equalizer.maxDb }
    }

    func layer(track: [Double]?, own: Bool) -> Layer {
        if own && (trackChoice ?? (track != nil || (session == nil && active == nil))) { return .track }
        if session != nil { return .session }
        if let active { return .device(active) }
        return .general
    }

    func effective(track: [Double]?, own: Bool, general: [Double]) -> [Double] {
        switch layer(track: track, own: own) {
        case .track: track ?? general
        case .session: session ?? general
        case let .device(device): archive.curves[device.rawValue] ?? general
        case .general: general
        }
    }

    func synchronize(owner: URL?, epoch: Int, output: Output?) {
        let destination = owner?.appendingPathComponent("equalizer-profiles-v1.json")
        let reset = self.epoch != epoch || file != destination
        guard reset || self.output != output else { return }
        if reset {
            self.epoch = epoch
            file = destination
            session = nil
            error = false
            trackChoice = nil
            archive = Archive()
            ready = destination != nil
            if let destination, FileManager.default.fileExists(atPath: destination.path) {
                if let data = try? Data(contentsOf: destination), data.count <= 16_384,
                   let saved = try? JSONDecoder().decode(Archive.self, from: data), saved.valid {
                    archive = saved
                } else { ready = false }
            }
        }
        self.output = output
        active = bound
        changed()
    }

    func trackChanged() {
        trackChoice = nil
        changed()
    }

    func resetPreview() {
        if preview != nil { preview = nil }
        if audition != nil { audition = nil }
    }

    private func changed() {
        resetPreview()
        revision &+= 1
    }

    func useTrack(_ on: Bool) {
        trackChoice = on
        changed()
    }

    func useSession(_ gains: [Double]?) {
        guard gains.map(Self.valid) != false else { return }
        session = gains
        changed()
    }

    func select(_ device: Device?) {
        guard device.map(has) != false else { return }
        active = device
        changed()
    }

    private func write(_ next: Archive) -> Bool {
        guard ready, let file, next.valid else { error = true; return false }
        do {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try JSONEncoder().encode(next).write(to: file, options: .atomic)
        } catch {
            self.error = true
            return false
        }
        error = false
        archive = next
        return true
    }

    @discardableResult func save(_ device: Device, gains: [Double]) -> Bool {
        var next = archive
        next.curves[device.rawValue] = gains
        guard write(next) else { return false }
        select(device)
        return true
    }

    @discardableResult func link(_ device: Device?, to expected: Output) -> Bool {
        guard expected == output, device.map(has) != false else { return false }
        var next = archive
        next.links[expected.key] = device
        return write(next)
    }

    func unlinkAll() {
        var next = archive
        next.links = [:]
        _ = write(next)
    }
}

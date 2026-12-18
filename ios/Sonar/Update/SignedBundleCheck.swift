import Foundation

/// Проверка сборки ПОСЛЕ подписи zsign и до упаковки и установки: у zsign нет API проверки, поэтому смотрим сами —
/// bundle id тот, что выбрали (`SigningPreflight.targetBundleId`), внутри тот же профиль, что выбран в «Обновлениях»,
/// и бинарник действительно подписан (`_CodeSignature/CodeResources` и `LC_CODE_SIGNATURE` в Mach-O).
/// Не сошлось — установка не начинается, ошибка понятная. То же для каждого расширения в `PlugIns`.
///
/// Изоляция: nonisolated enum без состояния, ошибки Sendable. Читает файлы — вызывать вне главного потока
/// (из `SelfUpdater.prepare`). Только Foundation — покрыт тестами на папке-заготовке.
enum SignedBundleCheck {
    enum Failure: LocalizedError, Equatable, Sendable, UpdateMessage {
        /// `CFBundleIdentifier` не тот (имя папки бандла).
        case bundleId(String)
        /// `embedded.mobileprovision` нет или он не тот, что выбран.
        case profile(String)
        /// Нет `_CodeSignature/CodeResources` или подписи в бинарнике.
        case unsigned(String)

        var messageKey: String {
            switch self {
            case .bundleId: "После подписи у {name} не тот bundle ID — сборка не установлена"
            case .profile: "После подписи в {name} не тот профиль — сборка не установлена"
            case .unsigned: "{name} не подписан — сборка не установлена"
            }
        }

        var messageParams: [String: String] {
            switch self {
            case let .bundleId(name), let .profile(name), let .unsigned(name): ["name": name]
            }
        }

        var errorDescription: String? { I18n.fill(messageKey, messageParams) }
    }

    /// `app` — подписанный `.app`; `profile` — байты выбранного `.mobileprovision`.
    nonisolated static func verify(app: URL, targetBundleId: String, profile: Data) throws {
        try verifyBundle(app, profile: profile) { $0 == targetBundleId }
        let plugIns = app.appendingPathComponent("PlugIns", isDirectory: true)
        let names = (try? FileManager.default.contentsOfDirectory(atPath: plugIns.path)) ?? []
        for name in names.sorted() where name.hasSuffix(".appex") {
            try verifyBundle(plugIns.appendingPathComponent(name, isDirectory: true), profile: profile) {
                $0.hasPrefix(targetBundleId + ".")
            }
        }
    }

    private static func verifyBundle(_ bundle: URL, profile: Data, idMatches: (String) -> Bool) throws {
        let name = bundle.lastPathComponent
        guard let infoData = try? Data(contentsOf: bundle.appendingPathComponent("Info.plist")),
              let info = (try? PropertyListSerialization.propertyList(from: infoData, format: nil)) as? [String: Any],
              let identifier = info["CFBundleIdentifier"] as? String, idMatches(identifier) else {
            throw Failure.bundleId(name)
        }
        guard let embedded = try? Data(contentsOf: bundle.appendingPathComponent("embedded.mobileprovision")),
              !profile.isEmpty, embedded == profile else {
            throw Failure.profile(name)
        }
        let resources = bundle.appendingPathComponent("_CodeSignature/CodeResources")
        guard FileManager.default.fileExists(atPath: resources.path),
              let executable = info["CFBundleExecutable"] as? String, !executable.isEmpty, !executable.contains("/"),
              MachOSignature.isSigned(at: bundle.appendingPathComponent(executable)) else {
            throw Failure.unsigned(name)
        }
    }
}

/// Есть ли в Mach-O (тонком или «толстом») команда `LC_CODE_SIGNATURE` с суперблобом подписи. Подпись не
/// проверяется криптографически (это делает iOS при установке) — только что zsign её записал в каждый срез.
enum MachOSignature {
    static let codeSignatureCommand: UInt32 = 0x1D
    static let superBlobMagic: UInt32 = 0xFADE0CC0

    nonisolated static func isSigned(at url: URL) -> Bool {
        guard let data = try? Data(contentsOf: url, options: .mappedIfSafe) else { return false }
        return isSigned(data)
    }

    nonisolated static func isSigned(_ data: Data) -> Bool {
        switch u32(data, 0, bigEndian: true) {
        case 0xCAFEBABE?, 0xCAFEBABF?:
            let is64 = u32(data, 0, bigEndian: true) == 0xCAFEBABF
            guard let count = u32(data, 4, bigEndian: true), (1 ... 16).contains(count) else { return false }
            for index in 0 ..< Int(count) {
                let entry = 8 + index * (is64 ? 32 : 20)
                let offset: UInt64?
                let size: UInt64?
                if is64 {
                    offset = u64(data, entry + 8)
                    size = u64(data, entry + 16)
                } else {
                    offset = u32(data, entry + 8, bigEndian: true).map(UInt64.init)
                    size = u32(data, entry + 12, bigEndian: true).map(UInt64.init)
                }
                guard let offset, let size, offset <= UInt64(data.count), size <= UInt64(data.count) - offset,
                      isSignedThin(data, base: Int(offset), size: Int(size)) else { return false }
            }
            return true
        default:
            return isSignedThin(data, base: 0, size: data.count)
        }
    }

    private static func isSignedThin(_ data: Data, base: Int, size: Int) -> Bool {
        let header: Int
        switch u32(data, base, bigEndian: false) {
        case 0xFEEDFACF?: header = 32
        case 0xFEEDFACE?: header = 28
        default: return false
        }
        guard let count = u32(data, base + 16, bigEndian: false), let commandsSize = u32(data, base + 20, bigEndian: false),
              header + Int(commandsSize) <= size else { return false }
        let end = base + header + Int(commandsSize)
        var position = base + header
        for _ in 0 ..< min(Int(count), 4096) {
            guard let command = u32(data, position, bigEndian: false),
                  let commandSize = u32(data, position + 4, bigEndian: false),
                  commandSize >= 8, position + Int(commandSize) <= end else { return false }
            if command == codeSignatureCommand {
                guard commandSize >= 16, let offset = u32(data, position + 8, bigEndian: false),
                      let length = u32(data, position + 12, bigEndian: false), length >= 12,
                      Int(offset) + Int(length) <= size else { return false }
                return u32(data, base + Int(offset), bigEndian: true) == superBlobMagic
            }
            position += Int(commandSize)
        }
        return false
    }

    private static func u32(_ data: Data, _ offset: Int, bigEndian: Bool) -> UInt32? {
        guard offset >= 0, offset + 4 <= data.count else { return nil }
        let start = data.startIndex + offset
        let value = UInt32(data[start]) | UInt32(data[start + 1]) << 8 | UInt32(data[start + 2]) << 16
            | UInt32(data[start + 3]) << 24
        return bigEndian ? value.byteSwapped : value
    }

    private static func u64(_ data: Data, _ offset: Int) -> UInt64? {
        guard let high = u32(data, offset, bigEndian: true), let low = u32(data, offset + 4, bigEndian: true) else { return nil }
        return UInt64(high) << 32 | UInt64(low)
    }
}

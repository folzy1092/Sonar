import XCTest
@testable import Sonar

/// Проверка сборки после подписи (`SignedBundleCheck`) на папке-заготовке и разбор подписи Mach-O (`MachOSignature`)
/// на синтетических бинарниках: настоящий подписанный бинарник в тестах не нужен.
final class SignedBundleCheckTests: XCTestCase {
    private static let target = "com.example.target"
    private var temp: URL!
    private var profile: Data!

    override func setUpWithError() throws {
        temp = FileManager.default.temporaryDirectory.appendingPathComponent("sonar-signed-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: temp, withIntermediateDirectories: true)
        profile = try SigningPreflightTests.profileData(appId: "\(SigningPreflightTests.team).*")
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: temp)
    }

    // MARK: - синтетический Mach-O

    private static func le32(_ value: UInt32) -> [UInt8] {
        [UInt8(value & 0xFF), UInt8(value >> 8 & 0xFF), UInt8(value >> 16 & 0xFF), UInt8(value >> 24 & 0xFF)]
    }

    private static func be32(_ value: UInt32) -> [UInt8] { Array(le32(value).reversed()) }

    /// Тонкий 64-битный Mach-O с одной командой: `LC_CODE_SIGNATURE` на суперблоб (или другая команда — без подписи).
    static func thinMachO(signed: Bool = true, blobMagic: UInt32 = MachOSignature.superBlobMagic) -> [UInt8] {
        var bytes = le32(0xFEEDFACF) + le32(0x0100000C) + le32(0) + le32(2) // magic, arm64, subtype, MH_EXECUTE
        bytes += le32(1) + le32(16) + le32(0) + le32(0) // ncmds, sizeofcmds, flags, reserved
        if signed {
            bytes += le32(MachOSignature.codeSignatureCommand) + le32(16) + le32(48) + le32(12)
        } else {
            bytes += le32(0x19) + le32(16) + le32(0) + le32(0) // LC_SEGMENT_64 (урезанная, для разбора хватит)
        }
        bytes += be32(blobMagic) + be32(12) + be32(0)
        return bytes
    }

    /// «Толстый» Mach-O из срезов (32-битная таблица, срезы с выравниванием 16).
    static func fatMachO(_ slices: [[UInt8]]) -> [UInt8] {
        var header = be32(0xCAFEBABE) + be32(UInt32(slices.count))
        var body: [UInt8] = []
        let start = 8 + slices.count * 20
        let base = (start + 15) / 16 * 16
        for slice in slices {
            header += be32(0x0100000C) + be32(0) + be32(UInt32(base + body.count)) + be32(UInt32(slice.count)) + be32(4)
            body += slice
            body += Array(repeating: 0, count: (16 - body.count % 16) % 16)
        }
        return header + Array(repeating: 0, count: base - header.count) + body
    }

    func testMachOSignatureDetection() {
        XCTAssertTrue(MachOSignature.isSigned(Data(Self.thinMachO())))
        XCTAssertFalse(MachOSignature.isSigned(Data(Self.thinMachO(signed: false))), "нет LC_CODE_SIGNATURE")
        XCTAssertFalse(MachOSignature.isSigned(Data(Self.thinMachO(blobMagic: 0xDEADBEEF))), "команда есть, суперблоба нет")
        XCTAssertFalse(MachOSignature.isSigned(Data(Self.thinMachO().prefix(50))), "подпись обрезана")
        XCTAssertFalse(MachOSignature.isSigned(Data()))
        XCTAssertFalse(MachOSignature.isSigned(Data("#!/bin/sh\necho hi\n".utf8)), "не Mach-O")

        XCTAssertTrue(MachOSignature.isSigned(Data(Self.fatMachO([Self.thinMachO(), Self.thinMachO()]))))
        XCTAssertFalse(MachOSignature.isSigned(Data(Self.fatMachO([Self.thinMachO(), Self.thinMachO(signed: false)]))),
                       "каждый срез должен быть подписан")
        var broken = Self.fatMachO([Self.thinMachO()])
        broken.replaceSubrange(16 ..< 20, with: Self.be32(UInt32.max)) // смещение среза за концом файла
        XCTAssertFalse(MachOSignature.isSigned(Data(broken)))
    }

    // MARK: - папка-заготовка подписанного .app

    @discardableResult
    private func makeBundle(_ bundle: URL, id: String, executable: String, signed: Bool = true,
                            embedded: Data? = nil, codeResources: Bool = true) throws -> URL {
        try FileManager.default.createDirectory(at: bundle, withIntermediateDirectories: true)
        let info: [String: Any] = ["CFBundleIdentifier": id, "CFBundleExecutable": executable]
        try PropertyListSerialization.data(fromPropertyList: info, format: .binary, options: 0)
            .write(to: bundle.appendingPathComponent("Info.plist"))
        try Data(Self.thinMachO(signed: signed)).write(to: bundle.appendingPathComponent(executable))
        let embeddedData: Data = embedded ?? profile
        try embeddedData.write(to: bundle.appendingPathComponent("embedded.mobileprovision"))
        if codeResources {
            let folder = bundle.appendingPathComponent("_CodeSignature", isDirectory: true)
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            try Data("<plist/>".utf8).write(to: folder.appendingPathComponent("CodeResources"))
        }
        return bundle
    }

    private func makeApp(plugIn: (id: String, signed: Bool)? = (SignedBundleCheckTests.target + ".Widgets", true)) throws -> URL {
        let app = try makeBundle(temp.appendingPathComponent("Payload/Sonar.app", isDirectory: true), id: Self.target, executable: "Sonar")
        if let plugIn {
            try makeBundle(app.appendingPathComponent("PlugIns/Widgets.appex", isDirectory: true), id: plugIn.id,
                           executable: "Widgets", signed: plugIn.signed)
        }
        return app
    }

    private func assertFailure(_ expected: SignedBundleCheck.Failure, app: URL, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertThrowsError(try SignedBundleCheck.verify(app: app, targetBundleId: Self.target, profile: profile),
                             file: file, line: line) { error in
            XCTAssertEqual(error as? SignedBundleCheck.Failure, expected, file: file, line: line)
        }
    }

    func testSignedBundlePasses() throws {
        XCTAssertNoThrow(try SignedBundleCheck.verify(app: try makeApp(), targetBundleId: Self.target, profile: profile))
    }

    func testAppWithoutPlugInsPasses() throws {
        XCTAssertNoThrow(try SignedBundleCheck.verify(app: try makeApp(plugIn: nil), targetBundleId: Self.target, profile: profile))
    }

    func testWrongBundleIdIsRefused() throws {
        let app = try makeApp()
        XCTAssertThrowsError(try SignedBundleCheck.verify(app: app, targetBundleId: "com.example.other", profile: profile)) {
            XCTAssertEqual($0 as? SignedBundleCheck.Failure, .bundleId("Sonar.app"))
        }
        // расширение не под целевым id (не перенесено при подготовке)
        try FileManager.default.removeItem(at: temp.appendingPathComponent("Payload"))
        assertFailure(.bundleId("Widgets.appex"), app: try makeApp(plugIn: ("com.example.build.Widgets", true)))
        try FileManager.default.removeItem(at: temp.appendingPathComponent("Payload"))
        assertFailure(.bundleId("Widgets.appex"), app: try makeApp(plugIn: (Self.target + "x.Widgets", true)))
    }

    func testOtherProfileInsideIsRefused() throws {
        let app = try makeApp()
        try Data("другой профиль".utf8).write(to: app.appendingPathComponent("embedded.mobileprovision"))
        assertFailure(.profile("Sonar.app"), app: app)

        try FileManager.default.removeItem(at: temp.appendingPathComponent("Payload"))
        let second = try makeApp()
        try FileManager.default.removeItem(at: second.appendingPathComponent("PlugIns/Widgets.appex/embedded.mobileprovision"))
        assertFailure(.profile("Widgets.appex"), app: second)

        XCTAssertThrowsError(try SignedBundleCheck.verify(app: try makeApp(), targetBundleId: Self.target, profile: Data())) {
            XCTAssertEqual($0 as? SignedBundleCheck.Failure, .profile("Sonar.app"), "пустой выбранный профиль ничего не подтверждает")
        }
    }

    func testUnsignedBundleIsRefused() throws {
        let app = try makeApp()
        try FileManager.default.removeItem(at: app.appendingPathComponent("_CodeSignature"))
        assertFailure(.unsigned("Sonar.app"), app: app)

        try FileManager.default.removeItem(at: temp.appendingPathComponent("Payload"))
        let unsignedBinary = try makeApp()
        try Data(Self.thinMachO(signed: false)).write(to: unsignedBinary.appendingPathComponent("Sonar"))
        assertFailure(.unsigned("Sonar.app"), app: unsignedBinary)

        try FileManager.default.removeItem(at: temp.appendingPathComponent("Payload"))
        assertFailure(.unsigned("Widgets.appex"), app: try makeApp(plugIn: (Self.target + ".Widgets", false)))
    }

    func testMessagesNameTheBundle() {
        let failure = SignedBundleCheck.Failure.unsigned("Widgets.appex")
        XCTAssertEqual(failure.errorDescription, "Widgets.appex не подписан — сборка не установлена")
        XCTAssertTrue(I18n.translate(failure.messageKey, lang: .en, params: failure.messageParams).contains("Widgets.appex"))
    }
}

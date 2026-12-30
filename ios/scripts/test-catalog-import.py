#!/usr/bin/env python3
"""Offline Swift 6 XCTest: catalogue transport, public URL gates and import matcher. No music or live accounts."""
from pathlib import Path
import importlib.util
import subprocess
import tempfile
import re

base = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('import_host', base / 'test-import-versions.py')
host = importlib.util.module_from_spec(spec)
spec.loader.exec_module(host)
with tempfile.TemporaryDirectory(prefix='sonar-catalog-') as name:
    root = Path(name)
    host.build(root)
    # CryptoKit is shipped with iOS/macOS, absent on Linux. For Linux host tests only,
    # use the OS sha256sum to check the real byte encoding against the same SHA-256.
    if subprocess.run(['swift', '-e', 'import CryptoKit'], capture_output=True).returncode:
        manifest = root / 'Package.swift'
        manifest.write_text(manifest.read_text().replace('.target(name: "Sonar")',
            '.target(name: "CryptoKit"), .target(name: "Sonar", dependencies: ["CryptoKit"])'))
        shim = root / 'Sources/CryptoKit'
        shim.mkdir()
        (shim / 'SHA.swift').write_text("""
import Foundation
public enum SHA256 {
    public static func hash(data: Data) -> [UInt8] {
        let process = Process(), input = Pipe(), output = Pipe()
        process.executableURL = URL(fileURLWithPath: "/usr/bin/sha256sum")
        process.standardInput = input
        process.standardOutput = output
        try! process.run()
        input.fileHandleForWriting.write(data)
        try! input.fileHandleForWriting.close()
        let raw = output.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()
        precondition(process.terminationStatus == 0)
        let hex = Array(String(decoding: raw, as: UTF8.self).prefix(64))
        return stride(from: 0, to: 64, by: 2).map { UInt8(String(hex[$0...$0+1]), radix: 16)! }
    }
}
""")
    src, tests = root / 'Sources/Sonar', root / 'Tests/SonarTests'
    keep = {'APIClient', 'AppleCatalogImport', 'ApplePlaylistFile', 'Provider', 'Track', 'ServiceRegistry', 'Pattern', 'TrackText',
            'TitleSplit', 'Links', 'Matching', 'PlaylistImport', 'PlaylistImportMatcher', 'JSONValue'}
    for item in src.glob('*.swift'):
        if item.stem not in keep:
            item.unlink()
    for item in tests.glob('*.swift'):
        if item.stem not in ('PlaylistImportTests', 'CoreTextTests', 'ApplePlaylistFileTests', 'FakeAPI', 'TestSupport'):
            item.unlink()
    suite = tests / 'PlaylistImportTests.swift'
    suite.write_text(re.sub(r'(func test\w+\(\)) \{', r'\1 async {', suite.read_text().split('    // MARK: - Итог')[0]) + '}\n')
    (src / 'Platform.swift').write_text("""
import Foundation
enum OfflineFlag { static let isOn = false }
enum IconName { case soundcloud, yandexMusic, youtubeMusic }
""")
    # Compile the real iPhone backend as well. Platform state is simulated, HTTP stays injected.
    (src / 'PlaylistImport.swift').write_text((host.core / 'Import/PlaylistImport.swift').read_text())
    with (src / 'Platform.swift').open('a') as f:
        f.write("""
@MainActor enum RemoteLibraryScope { static var ownerKey = "fixture" }
@MainActor final class AccountStore {
    static let shared = AccountStore()
    var signedIn = false
    var apiBaseURL: URL? = nil
    var sessionToken: String? = nil
}
actor MusicCore {
    static let shared = MusicCore()
    struct Fallback { let order: [ServiceID] = [] }
    let fallback = Fallback()
    func canSearch(_ id: ServiceID) -> Bool { false }
    func resolveLink(_ raw: String) async throws -> LinkItem { throw CancellationError() }
    func album(_ ref: String) async throws -> (album: Album, tracks: [Track]) { throw CancellationError() }
    func playlist(_ ref: String) async throws -> (head: ServicePlaylist, tracks: [Track]) { throw CancellationError() }
    func search(_ query: String, in service: Service, limit: Int) async throws -> [Track] { [] }
}
""")
    (tests / 'CatalogScopeTests.swift').write_text("""
import XCTest
@testable import Sonar
final class CatalogScopeTests: XCTestCase {
    @MainActor func testSwitchBeforeTransportCancelsWithoutRequest() async throws {
        let link = try XCTUnwrap(ExternalCatalogLink.parse("https://music.apple.com/us/album/demo/42"))
        let backend = CoreImportBackend().scoped(to: RemoteLibraryScope.ownerKey)
        RemoteLibraryScope.ownerKey = "another-fixture-user"
        do { _ = try await backend.catalog(link); XCTFail("Wrong owner") }
        catch is CancellationError {} // default test transport traps if called
    }
}
""")
    subprocess.run(['swift', 'test', '--package-path', name, '--jobs', '2'], check=True, timeout=180)

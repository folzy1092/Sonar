"""R08. Проверка обмена через APIClient.Fetch без сети и без данных реального пользователя."""
from pathlib import Path
import shutil
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
core = ios / 'Sonar/Core'
with tempfile.TemporaryDirectory(prefix='sonar-share-') as temp:
    root = Path(temp)
    files = root / 'Sources/Sonar'
    tests = root / 'Tests/SonarTests'
    files.mkdir(parents=True)
    tests.mkdir(parents=True)
    (root / 'Package.swift').write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "SonarPublicPlaylist", platforms: [.macOS(.v15)],
    targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
""")
    for file in ('Share/ShareLinkClient.swift', 'Share/ShareLinkCodec.swift', 'Share/ListShare.swift',
                 'Share/ListShareLive.swift', 'Models/JSONValue.swift', 'Account/APIClient.swift'):
        shutil.copy(core / file, files)
    track = (core / 'Models/Track.swift').read_text().split('struct Album:')[0]
    (files / 'Track.swift').write_text(track.replace('var service: Service? { Service(ref: ref) }', ''))
    (files / 'Host.swift').write_text("""import Foundation
enum Net {
    static func configuration(_ config: URLSessionConfiguration) -> URLSessionConfiguration { fatalError("Unexpected network") }
}
enum OfflineFlag { static let isOn = false }
enum CrashLog {
    static func note(_ text: String) {}
    static func warn(_ text: String) {}
}
enum FriendsCore {
    static func validNick(_ text: String) -> Bool { false }
    static func pathNick(_ text: String) -> String { text }
}
@MainActor final class AccountStore {
    static let shared = AccountStore()
    struct User { let id: String }
    let user: User? = nil
    let signedIn = false
    let apiBaseURL: URL? = nil
    let sessionToken: String? = nil
    let sessionStamp = 0
}
@MainActor final class PlaylistStore {
    static let shared = PlaylistStore()
    func playlist(_ id: String) -> (name: String, tracks: [Track])? { nil }
}
""")
    shutil.copy(ios / 'SonarTests/PublicPlaylistTests.swift', tests)
    old = (ios / 'SonarTests/ListShareTests.swift').read_text()
    (tests / 'ListShareFlowTests.swift').write_text(
        'import XCTest\n@testable import Sonar\n' + old[old.index('@MainActor\nfinal class ListShareFlowTests'):])
    subprocess.run(['swift', 'test', '--disable-automatic-resolution', '--jobs', '2'], cwd=root, check=True)

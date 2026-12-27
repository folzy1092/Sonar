#!/usr/bin/env python3
"""U05. Системная доставка в отдельный SwiftUI-стенд без доступа к аккаунту, каталогу и звуку."""
from pathlib import Path
import argparse
import json
import runpy
import subprocess
import tempfile
import uuid

here = Path(__file__).resolve().parent
host = runpy.run_path(str(here / "test-deep-link-intent.py"))
block = host["block"]
app = (here.parent / "Sonar/App/SonarApp.swift").read_text()
routes = [
    ("track/ym%3A7", "track ym:7"),
    ("album/ymalb%3A8", "album ymalb:8"),
    ("user/@Alice", "user alice"),
    ("playlist/Ab3Cd45", "playlist Ab3Cd45"),
    ("track/sc%3A42?at=62500&duration=180000", "moment sc:42 62.5"),
]
# Специальные команды переключают только состояние тестового аккаунта в памяти стенда.
waiting = [
    ("probe-guest", "idle"),
    ("track/ym%3A7", "waiting"),
    ("playlist/Ab3Cd45", "waiting"),
    ("probe-login", "confirmation"),
    ("probe-switch", "idle"),
    ("probe-guest", "idle"),
    ("user/@Alice", "waiting"),
    ("track/sc%3A42?at=62500&duration=180000", "waiting"),
    ("probe-login", "confirmation"),
    ("probe-confirm", "moment sc:42 62.5"),
    ("probe-guest", "idle"),
    ("playlist/Zzz777A", "waiting"),
    ("probe-login", "confirmation"),
    ("probe-confirm", "playlist Zzz777A"),
]
probe = r'''
import SwiftUI

extension AccountStore {
    var signedIn: Bool { user != nil }
    var needsGate: Bool { !signedIn }
}
extension InstalledBuildAccess {
    var checking: Bool { false }
    var session: Int { 1 }
    func awaitInitialAuthorization(in: Int) async -> Bool { true }
}
enum BundlePreparer {
    static func personalLaunchURL(bundleID: String) -> URL? { nil }
}
@MainActor struct SettingsProfileInbox {
    static let shared = Self()
    func handle(_ url: URL, router: Router) -> Bool { false }
}

@main struct Probe: App {
    @State private var pendingLink: PendingDeepLink?
    @State private var confirmation: PendingDeepLink?
    @State private var waitingForBuildAccess: Task<Void, Never>?
    @State private var receipt = "U05"
    @State private var sequence = 0
    private let router = Router()
    private let chrome = ChromeState()
    private let engine = PlaybackEngine.shared
    private let offline = OfflineMode.shared
    private let checkedServer = true
''' + "".join(block(app, name) for name in [
    "private var linkState:", "private func resolveLink(", "private func receive(", "private func openAuthorized("
]) + r'''
    var body: some Scene {
        WindowGroup {
            Text(receipt).onOpenURL { delivered in
                // Приложения с обычной схемой sonar: на симуляторе не затрагиваются.
                var components = URLComponents(url: delivered, resolvingAgainstBaseURL: false)!
                components.scheme = "sonar"
                router.route = nil
                router.playerOpen = false
                sequence += 1
                let number = sequence
                let account = AccountStore.shared
                switch components.host {
                case "probe-guest", "probe-login", "probe-switch":
                    account.sessionStamp = .init(epoch: account.sessionStamp.epoch + 1,
                                                 serverRevision: 1, base: nil, enabled: true)
                    if components.host == "probe-guest" { account.user = nil; engine.started = [] }
                    else { account.user = .init(id: components.host == "probe-switch" ? "B" : "A") }
                    resolveLink(confirming: components.host == "probe-switch" ? confirmation?.id : nil)
                case "probe-confirm": resolveLink(confirming: confirmation?.id)
                default: receive(components.url!)
                }
                Task { @MainActor in
                    await DeepLink.waitForOpening()
                    let result: String
                    if case let .album(ref, _) = router.route { result = "album " + ref }
                    else if case let .sharedList(code) = router.route { result = "playlist " + code }
                    else if case let .user(name) = router.route { result = "user " + name }
                    else if router.playerOpen, let ref = engine.current?.ref {
                        if let pos = engine.position { result = "moment \(ref) \(pos)" }
                        else { result = "track " + ref }
                    } else if confirmation != nil { result = "confirmation" }
                    else if pendingLink != nil { result = "waiting" }
                    else if engine.started.isEmpty { result = "idle" }
                    else { result = "failed" }
                    receipt = "\(number) \(result)"
                }
            }
        }
    }
}
'''

uitest = r'''
import XCTest

final class Delivery: XCTestCase {
    @MainActor func testRoutes() throws {
        continueAfterFailure = false
        let app = XCUIApplication()
        let cases: [[(String, String)]] = [
            GROUPS
        ]
        for group in cases {
            if app.state != .notRunning { app.terminate() }
            for (index, pair) in group.enumerated() {
                let url = try XCTUnwrap(URL(string: "SCHEME://" + pair.0))
                if index == 0 { app.open(url) }
                else { XCUIDevice.shared.system.open(url) }
                let expected = "\(index + 1) " + pair.1
                XCTAssertTrue(app.staticTexts[expected].waitForExistence(timeout: 20), expected)
                print("U05", index == 0 ? "cold" : "warm", expected)
            }
        }
    }
}
'''

project = """
name: U05
options:
  deploymentTarget:
    iOS: "18.0"
settings:
  base:
    SWIFT_VERSION: "6.0"
    CODE_SIGNING_ALLOWED: NO
targets:
  U05:
    type: application
    platform: iOS
    sources: [Sources/Sonar]
    info:
      path: Info.plist
      properties:
        UILaunchScreen: {}
        UIApplicationSceneManifest:
          UIApplicationSupportsMultipleScenes: false
        CFBundleURLTypes:
          - CFBundleURLName: BUNDLE
            CFBundleURLSchemes: [SCHEME]
    settings:
      base:
        PRODUCT_BUNDLE_IDENTIFIER: BUNDLE
  Driver:
    type: bundle.ui-testing
    platform: iOS
    sources: [Driver]
    settings:
      base:
        PRODUCT_BUNDLE_IDENTIFIER: BUNDLE.Driver
        GENERATE_INFOPLIST_FILE: YES
        TEST_TARGET_NAME: U05
    dependencies:
      - target: U05
schemes:
  U05:
    build:
      targets:
        U05: all
        Driver: [test]
    test:
      targets: [Driver]
"""


def build(root, bundle, scheme, scenarios=None):
    host["build"](root)
    (root / "Sources/Sonar/Probe.swift").write_text(probe)
    (root / "Driver").mkdir()
    cases = [[cold, routes[(index + 1) % len(routes)]] for index, cold in enumerate(routes)]
    groups = ",\n".join("[" + ", ".join(f'("{path}", "{value}")' for path, value in group) + "]"
                         for group in (cases + [waiting] if scenarios is None else scenarios))
    (root / "Driver/Delivery.swift").write_text(uitest.replace("SCHEME", scheme).replace("GROUPS", groups))
    (root / "project.yml").write_text(project.replace(": BUNDLE", ": " + bundle).replace("SCHEME", scheme))
    subprocess.run(["xcodegen", "generate"], cwd=root, check=True, timeout=60)


def run(root, device, bundle):
    devices = json.loads(subprocess.check_output(["xcrun", "simctl", "list", "devices", "booted", "-j"]))
    if not any(d["udid"] == device for group in devices["devices"].values() for d in group):
        raise RuntimeError("Укажи UDID уже запущенного симулятора")
    try:
        subprocess.run(["xcodebuild", "test", "-project", "U05.xcodeproj", "-scheme", "U05",
                        "-destination", "id=" + device, "-derivedDataPath", "DD", "-jobs", "1",
                        "-parallel-testing-enabled", "NO", "CODE_SIGNING_ALLOWED=NO"],
                       cwd=root, check=True, timeout=600)
    finally:
        for own in (bundle, bundle + ".Driver.xctrunner"):
            subprocess.run(["xcrun", "simctl", "uninstall", device, own], timeout=120, check=False)


if __name__ == "__main__":
    args = argparse.ArgumentParser()
    args.add_argument("--device", help="UDID уже запущенного симулятора. Без параметра только генерация проекта.")
    device = args.parse_args().device
    with tempfile.TemporaryDirectory(prefix="sonar-u05-") as temp:
        scheme = "u05-" + uuid.uuid4().hex
        bundle = "local.sonar." + scheme
        build(Path(temp), bundle, scheme)
        if device:
            run(Path(temp), device, bundle)

#!/usr/bin/env python3
"""R07. Swift 6 на Mac. Настоящие правила ответа и XCTest, без сети и аккаунта."""
from pathlib import Path
import shutil
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]
core = root / 'Sonar/Core'
with tempfile.TemporaryDirectory(prefix='sonar-inbox-') as path:
    folder = Path(path)
    files = folder / 'Sources/Sonar'
    tests = folder / 'Tests/SonarTests'
    files.mkdir(parents=True)
    tests.mkdir(parents=True)
    (folder / 'Package.swift').write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "InboxHost", platforms: [.macOS(.v15)],
    targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
""")
    (files / 'Inbox.swift').write_text((core / 'Account/Inbox.swift').read_text().split('@MainActor')[0])
    shutil.copyfile(core / 'Account/InboxDelivery.swift', files / 'InboxDelivery.swift')
    track = (core / 'Models/Track.swift').read_text().split('struct Album:')[0]
    (files / 'Track.swift').write_text(track.replace('    var service: Service? { Service(ref: ref) }', ''))
    source = (core / 'Library/DuoMix.swift').read_text()
    start = source.index('    static func jsLess(')
    end = source.index('    }', start) + 5
    (files / 'Order.swift').write_text('enum DuoMix {\n' + source[start:end] + '\n}\n')
    shutil.copyfile(root / 'SonarTests/InboxCoreTests.swift', tests / 'InboxCoreTests.swift')
    subprocess.run(['swift', 'test', '--package-path', path, '--jobs', '1'], check=True, timeout=240)

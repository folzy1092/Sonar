"""U07 / macOS. Загрузчик iOS, ImageIO и NSCache с настоящими JPEG. Обёртка UIImage заменена держателем CGImage."""
from pathlib import Path
import shutil
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
src = ios / 'Sonar'
images = src / 'Core/Images'

with tempfile.TemporaryDirectory(prefix='sonar-cover-memory-') as temp:
    root = Path(temp)
    files = root / 'Sources/Sonar'
    tests = root / 'Tests/SonarTests'
    files.mkdir(parents=True)
    tests.mkdir(parents=True)
    (root / 'Package.swift').write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "SonarCoverMemoryHost", platforms: [.macOS(.v15)],
    targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
""")
    shutil.copy(images / 'CoverSize.swift', files)
    for name in ('CoverDecoder.swift', 'ImageLoader.swift'):
        text = (images / name).read_text().replace('import UIKit', 'import Foundation\nimport CoreGraphics')
        (files / name).write_text(text)
    (files / 'Host.swift').write_text("""import Foundation
import CoreGraphics
final class UIImage: @unchecked Sendable {
    let cgImage: CGImage?
    init(cgImage: CGImage) { self.cgImage = cgImage }
}
enum UIApplication {
    static let didReceiveMemoryWarningNotification = Notification.Name("memoryWarning")
}
enum Net {
    static func configuration(_ config: URLSessionConfiguration) -> URLSessionConfiguration { .ephemeral }
}
enum OfflineFlag { static let isOn = true }
""")
    shutil.copy(ios / 'SonarTests/CoverMemoryTests.swift', tests)
    subprocess.run(['swift', 'test', '--disable-automatic-resolution', '--jobs', '2'], cwd=root, check=True)

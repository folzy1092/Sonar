import CoreGraphics
import ImageIO
import XCTest
#if canImport(UIKit)
import UIKit
#endif
@testable import Sonar

@MainActor
final class CoverMemoryTests: XCTestCase {
    private final class WeakImage {
        weak var image: UIImage?
        init(_ image: UIImage) { self.image = image }
    }

    private func sample(width: Int = 1280, height: Int = 1280, orientation: Int = 1) throws -> Data {
        let context = try XCTUnwrap(CGContext(data: nil, width: width, height: height, bitsPerComponent: 8,
                                              bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(),
                                              bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue))
        context.setFillColor(red: 0.15, green: 0.35, blue: 0.85, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        let data = NSMutableData()
        let dest = try XCTUnwrap(CGImageDestinationCreateWithData(data, "public.jpeg" as CFString, 1, nil))
        let image = try XCTUnwrap(context.makeImage())
        CGImageDestinationAddImage(dest, image, [kCGImagePropertyOrientation: orientation] as CFDictionary)
        XCTAssertTrue(CGImageDestinationFinalize(dest))
        return data as Data
    }

    func testHundredTransitionsAndMemoryWarning() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let bytes = try sample()
        let loader = ImageLoader()
        var all = [URL]()
        var weakRefs = [WeakImage]()
        var peak = 0
        var current: UIImage?
        for index in 0..<100 {
            let url = folder.appendingPathComponent("cover-\(index).jpg")
            try bytes.write(to: url)
            all.append(url)
            for px in [640, CoverDecoder.backdropPixels] {
                let loaded = await loader.image(url, px: px)
                let image = try XCTUnwrap(loaded)
                let bitmap = try XCTUnwrap(image.cgImage)
                XCTAssertEqual(bitmap.width, px)
                XCTAssertEqual(bitmap.height, px)
                weakRefs.append(WeakImage(image))
                if px == 640 { current = image }
            }
            let cost = weakRefs.reduce(0) { total, item in
                guard let bitmap = item.image?.cgImage else { return total }
                return total + bitmap.bytesPerRow * bitmap.height
            }
            peak = max(peak, cost)
        }
        let url = try XCTUnwrap(all.last)
        let previous = try XCTUnwrap(current)
        let before = weakRefs.filter { $0.image != nil }.count
        NotificationCenter.default.post(name: UIApplication.didReceiveMemoryWarningNotification, object: nil)
        for _ in 0..<20 { await Task.yield() }
        XCTAssertTrue(all.allSatisfy { loader.cached($0, px: 640) == nil && loader.cached($0, px: CoverDecoder.backdropPixels) == nil })
        let after = weakRefs.filter { $0.image != nil }.count
        print("U07 100 transitions, 200 decodes, peak decoded bytes \(peak), retained \(before) -> \(after)")
        XCTAssertEqual(after, 1)
        XCTAssertEqual(previous.cgImage?.width, 640)
        XCTAssertTrue(FileManager.default.fileExists(atPath: url.path))
        let again = await loader.image(url, px: 640)
        XCTAssertNotNil(again)
        XCTAssertFalse(previous === again)
    }

    func testRotatedSourceVeryWideImageAndArtBounds() async throws {
        let rotated = await CoverDecoder.shared.image(try sample(width: 1000, height: 500, orientation: 6), px: 100)
        XCTAssertEqual(rotated?.cgImage?.width, 100)
        XCTAssertEqual(rotated?.cgImage?.height, 200)
        let wide = await CoverDecoder.shared.image(try sample(width: 4200, height: 100), px: 900)
        XCTAssertEqual(wide?.cgImage?.width, 2048)
        let art = await CoverDecoder.shared.image(try sample(), px: 1024, maximum: 1024)
        XCTAssertEqual(art?.cgImage?.width, 1024)
        let small = await CoverDecoder.shared.image(try sample(width: 8, height: 8), px: 80)
        XCTAssertEqual(small?.cgImage?.width, 8)
        let invalid = await CoverDecoder.shared.image(Data([0, 0, 0]), px: 30)
        XCTAssertNil(invalid)
    }
}

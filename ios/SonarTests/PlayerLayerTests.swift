import SwiftUI
import XCTest
@testable import Sonar

/// Проверяем картинку той же композиции, что у RootView. Цвет «страницы» меняем:
/// тест не пройдёт, если вместо композиции с исходной страницей оставить сплошную подложку.
final class PlayerLayerTests: XCTestCase {
    @MainActor
    func testPlayerRevealsActualPreviousScreenOnlyDuringPull() throws {
        for page in [Color.green, Color.blue] {
            func render(open: Bool, offset: CGFloat) throws -> CGImage {
                let view = page.playerLayer(isPresented: open, animations: false) {
                    Color.red.offset(y: offset)
                }
                .frame(width: 80, height: 100)
                .clipped()
                let renderer = ImageRenderer(content: view)
                renderer.scale = 1
                return try XCTUnwrap(renderer.cgImage)
            }
            let closed = try render(open: false, offset: 0)
            let idle = try render(open: true, offset: 0)
            let pulled = try render(open: true, offset: 60)
            let under = try pixel(closed, y: 25), panel = try pixel(idle, y: 25)
            XCTAssertNotEqual(under, panel)
            XCTAssertEqual(try pixel(pulled, y: 25), under)
            XCTAssertEqual(try pixel(pulled, y: 75), panel)
            XCTAssertEqual(try pixel(idle, y: 75), panel)
        }
    }

    @MainActor
    func testTrackSheetShortContentFillsBottomButRevealsTopDuringPull() throws {
        for page in [Color.green, Color.blue] {
            func render(offset: CGFloat, showSheet: Bool = true) throws -> CGImage {
                let viewportHeight: CGFloat = 100
                // ImageRenderer не отрисовывает содержимое системного ScrollView в этом тесте.
                // Сдвигаем тот же backing в чистой композиции SwiftUI.
                let view = page.overlay(alignment: .top) {
                    if showSheet {
                        Color.clear.frame(height: 20)
                            .trackSheetContentBacking(.red, viewportHeight: viewportHeight)
                            .offset(y: offset)
                    }
                }
                .frame(width: 80, height: viewportHeight)
                .clipped()
                let renderer = ImageRenderer(content: view)
                renderer.scale = 1
                return try XCTUnwrap(renderer.cgImage)
            }
            let under = try render(offset: 0, showSheet: false)
            let idle = try render(offset: 0)
            let pulled = try render(offset: 30)
            let backing = try pixel(idle, y: 10)
            XCTAssertNotEqual(backing, try pixel(under, y: 10))
            XCTAssertEqual(try pixel(idle, y: 90), backing, "Короткий лист залит до низа")
            XCTAssertEqual(try pixel(pulled, y: 10), try pixel(under, y: 10), "Сверху виден экран под листом")
            XCTAssertEqual(try pixel(pulled, y: 90), backing, "Снизу просвета нет")
        }
    }

    @MainActor
    func testTypePreviewUsesLocalDefaultsAndKeepsWideTargets() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let optIn = AppStorage(wrappedValue: false, LookKey.largeTypePreview, store: defaults)
        XCTAssertFalse(optIn.wrappedValue)
        optIn.wrappedValue = true
        XCTAssertTrue(defaults.bool(forKey: LookKey.largeTypePreview))
        let tiles = HomeTiles(largeType: true)
        XCTAssertLessThan(tiles.side + tiles.gap, HomeTiles().side + HomeTiles().gap)
        XCTAssertGreaterThan(HomeTiles(largeType: true, textSize: .accessibility3).side, tiles.side)
        let track = makeTrack("sc:301", "Северный берег", title: "Длинное название вечернего рейса")
        for width: CGFloat in [280, 350, 390] {
            for withCover in [false, true] {
                let row = QueueTrackRow(track: track, extended: withCover, current: false, running: false, largeType: true)
                let ordinary = UIHostingController(rootView: row.dynamicTypeSize(.large))
                let enlarged = UIHostingController(rootView: row.dynamicTypeSize(.accessibility3))
                let proposal = CGSize(width: width, height: 500)
                let regular = ordinary.sizeThatFits(in: proposal)
                let accessible = enlarged.sizeThatFits(in: proposal)
                XCTAssertGreaterThanOrEqual(regular.height, Ctl.l)
                XCTAssertGreaterThan(accessible.height, regular.height)
                XCTAssertLessThanOrEqual(regular.width, width + 1)
                XCTAssertLessThanOrEqual(accessible.width, width + 1)
            }
        }
    }

    @MainActor
    func testTrackLineSupportsLongNamesAndAlignedTimesOnSmallDisplays() {
        let track = makeTrack("sc:304", "Северный берег и оркестр вечернего побережья",
                              title: "Donaudampfschifffahrtsgesellschaftskapitän im Abendlicht (Konzertaufnahme)")
        XCTAssertEqual(TrackRow.time(7_425_000), "123:45")
        XCTAssertGreaterThanOrEqual(TrackLine.touch, 44)
        XCTAssertNil(TrackLine.lines(for: .accessibility3))
        for size in [DynamicTypeSize.large, .accessibility3, .accessibility4] {
            func measure(_ time: String) -> CGSize {
                let text = Text(time).font(TrackLine.time).fixedSize().dynamicTypeSize(size)
                return UIHostingController(rootView: text).sizeThatFits(in: CGSize(width: 320, height: 320))
            }
            XCTAssertEqual(measure("111:11").width, measure("888:88").width, accuracy: 0.5)
            for width: CGFloat in [240, 280, 350] {
                for largeType in [false, true] {
                    let row = QueueTrackRow(track: track, extended: true, current: false, running: false, largeType: largeType)
                    let host = UIHostingController(rootView: row.dynamicTypeSize(size))
                    let measured = host.sizeThatFits(in: CGSize(width: width, height: 3000))
                    XCTAssertLessThanOrEqual(measured.width, width + 1)
                    XCTAssertGreaterThanOrEqual(measured.height, TrackLine.touch)
                    if size.isAccessibilitySize { XCTAssertGreaterThan(measured.height, 3 * TrackLine.touch) }
                }
            }
        }
    }

    @MainActor
    func testTypePreviewRendersNativeHomePlayerAndQueue() throws {
        let song = makeTrack("sc:302", "Северный берег", title: "Вечерний рейс")
        let next = makeTrack("sc:303", "Полдень", title: "Цвет холодного неба")
        for largeType in [false, true] {
            let tiles = HomeTiles(largeType: largeType)
            let stack = VStack(alignment: .leading, spacing: Sp.s5) {
                HStack(alignment: .top, spacing: tiles.gap) {
                    MosaicCard(title: "Для вас", subtitle: song.artist, tracks: [], tiles: tiles) {}
                    MosaicCard(title: "Капсула дня", subtitle: next.artist, tracks: [], tiles: tiles) {}
                }
                PlayerTrackTitle(title: song.title, align: .leading, color: Theme.text, largeType: largeType, compact: false)
                VStack(spacing: 0) {
                    QueueTrackRow(track: song, extended: true, current: true, running: false, largeType: largeType)
                    QueueTrackRow(track: next, extended: true, current: false, running: false, largeType: largeType)
                }
                LookCard {
                    LookToggle(title: t("Крупный шрифт и плотная сетка"),
                               value: t("Предпросмотр на Главной, в плеере и очереди"), isOn: .constant(largeType))
                        .padding(.vertical, Sp.s2)
                }
            }
            .padding(Sp.gutter)
            .frame(width: 393, alignment: .leading)
            .background(Theme.background)
            .dynamicTypeSize(.large)
            let host = UIHostingController(rootView: stack)
            let size = host.sizeThatFits(in: CGSize(width: 393, height: 900))
            XCTAssertEqual(size.width, 393, accuracy: 1)
            XCTAssertLessThan(size.height, 850)
            let window = UIWindow(frame: CGRect(origin: .zero, size: size))
            window.rootViewController = host
            window.isHidden = false
            defer { window.isHidden = true }
            window.layoutIfNeeded()
            host.view.layoutIfNeeded()
            let bitmap = UIGraphicsImageRenderer(size: size).image { _ in
                host.view.drawHierarchy(in: host.view.bounds, afterScreenUpdates: true)
            }
            let attachment = XCTAttachment(image: bitmap)
            attachment.name = largeType ? "H02-type" : "H02-classic"
            attachment.lifetime = .keepAlways
            add(attachment)
        }
    }

    private func pixel(_ image: CGImage, y: Int) throws -> [UInt8] {
        let crop = try XCTUnwrap(image.cropping(to: CGRect(x: 40, y: CGFloat(y), width: 1, height: 1)))
        let context = try XCTUnwrap(CGContext(data: nil, width: 1, height: 1, bitsPerComponent: 8,
                                              bytesPerRow: 4, space: CGColorSpaceCreateDeviceRGB(),
                                              bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
        context.draw(crop, in: CGRect(x: 0, y: 0, width: 1, height: 1))
        let bytes = try XCTUnwrap(context.data).assumingMemoryBound(to: UInt8.self)
        return Array(UnsafeBufferPointer(start: bytes, count: 4))
    }
}

private struct Spot: Hashable {
    let index: Int
    var ref: Int { index % 7 }
}

@MainActor private final class Observations {
    var scroll: ScrollViewProxy?
    var rows: [Spot: CGRect] = [:]
    var first: Spot? {
        rows.filter { $0.value.maxY > 1 && $0.value.minY < 320 }.keys.min { $0.index < $1.index }
    }
}

private struct Tracks: View {
    let log: Observations
    @Environment(\.libraryDensity) var density
    var body: some View {
        VStack(spacing: 0) {
            Color.blue.frame(height: 180)
            LazyVStack(spacing: Sp.s1) {
                ForEach((0..<300).map(Spot.init), id: \.self) { spot in
                    Text("Трек \(spot.ref)")
                        .frame(maxWidth: .infinity, minHeight: density.minHeight)
                        .onGeometryChange(for: CGRect.self) { $0.frame(in: .scrollView) } action: { log.rows[spot] = $0 }
                        .onDisappear { log.rows.removeValue(forKey: spot) }
                        .modifier(LibraryRowAnchor(id: spot))
                }
            }
            .scrollTargetLayout()
        }
    }
}

private struct Screen: View {
    let log: Observations
    let toolbar: Bool
    var body: some View {
        ScrollViewReader { proxy in
            let list = ScrollView { Tracks(log: log) }
                .modifier(LibraryList<Spot>())
                .onAppear { log.scroll = proxy }
            if toolbar {
                list.playlistToolbar { Color.clear.frame(height: 48) }
            } else {
                list
            }
        }
    }
}

extension PlayerLayerTests {
    @MainActor
    func testLibraryDensityPreservesScrolledOccurrence() async throws {
        try await checkScrolledOccurrence(toolbar: false)
    }

    @MainActor
    func testLibraryDensityBelowPlaylistToolbar() async throws {
        // Панель высотой 48 и штатные поля 8 + 4.
        try await checkScrolledOccurrence(toolbar: true)
    }

    @MainActor
    private func checkScrolledOccurrence(toolbar: Bool) async throws {
        let log = Observations()
        let name = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let host = UIHostingController(rootView: Screen(log: log, toolbar: toolbar).defaultAppStorage(defaults))
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 320, height: 320)
        window.rootViewController = host
        window.isHidden = false
        defer { window.isHidden = true }
        window.layoutIfNeeded()
        func check(_ index: Int, _ density: LibraryDensity, top: CGFloat = 0) async throws {
            let spot = Spot(index: index)
            for _ in 0..<100 {
                try await Task.sleep(for: .milliseconds(20))
                if log.first == spot, let row = log.rows[spot],
                   abs(row.height - density.minHeight) < 1, abs(row.minY - top) < 1 { return }
            }
            XCTFail("Строка \(index), \(density). Получено \(String(describing: log.first)), \(String(describing: log.rows[spot]))")
            return
        }
        try await check(0, .regular, top: 180)
        try await Task.sleep(for: .milliseconds(250))
        let proxy = try XCTUnwrap(log.scroll)
        // После 102 перемещаемся на соседнюю строку, пока 102 ещё в кадре.
        for index in [102, 101, 11, 262] {
            proxy.scrollTo(Spot(index: index), anchor: .top)
            try await check(index, .regular)
            for density in [LibraryDensity.compact, .spacious, .regular] {
                XCTAssertGreaterThanOrEqual(density.minHeight, 44)
                defaults.set(density.rawValue, forKey: LookKey.libraryDensity)
                try await check(index, density)
            }
        }
        // Программная прокрутка может опередить последнее уведомление о видимости.
        defaults.set(LibraryDensity.compact.rawValue, forKey: LookKey.libraryDensity)
        try await check(262, .compact)
        defaults.set(LibraryDensity.spacious.rawValue, forKey: LookKey.libraryDensity)
        try await check(262, .spacious)
        proxy.scrollTo(Spot(index: 261), anchor: .top)
        try await check(261, .spacious)
        defaults.set(LibraryDensity.regular.rawValue, forKey: LookKey.libraryDensity)
        try await check(261, .regular)
    }
}

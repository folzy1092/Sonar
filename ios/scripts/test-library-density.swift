// H06. macOS, без симулятора. В каталоге ios выполнить
// swiftc -swift-version 6 Sonar/DesignSystem/{Tokens,Components/LibraryDensity}.swift scripts/test-library-density.swift -o /tmp/test-library-density && /tmp/test-library-density
import SwiftUI

// Остальное приложение для прокрутки не нужно.
enum LookKey { static let libraryDensity = "test.libraryDensity" }
enum IconName { case listCollapse, listCheck, listExpand }
@MainActor func t(_ text: String) -> String { text }
enum Theme { static let text = Color.primary, textSecondary = Color.secondary }
struct PressableStyle: ButtonStyle {
    let scale: CGFloat
    let haptic: Bool
    func makeBody(configuration: Configuration) -> some View { configuration.label }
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
                }
            }
            .scrollTargetLayout()
        }
    }
}

private struct Screen: View {
    let log: Observations
    var body: some View {
        ScrollViewReader { proxy in
            ScrollView { Tracks(log: log) }
                .modifier(LibraryList<Spot>())
                .onAppear { log.scroll = proxy }
        }
    }
}

@main struct CheckDensity {
    @MainActor static func main() {
        _ = NSApplication.shared
        let log = Observations()
        let name = UUID().uuidString
        let defaults = UserDefaults(suiteName: name)!
        defer { defaults.removePersistentDomain(forName: name) }
        let host = NSHostingView(rootView: Screen(log: log).defaultAppStorage(defaults))
        host.frame = CGRect(x: 0, y: 0, width: 320, height: 320)
        let window = NSWindow(contentRect: host.frame, styleMask: [.borderless], backing: .buffered, defer: false)
        window.contentView = host
        func check(_ spot: Spot, height: CGFloat, top: CGFloat = 0) {
            let deadline = Date().addingTimeInterval(2)
            repeat {
                host.layoutSubtreeIfNeeded()
                RunLoop.main.run(until: Date().addingTimeInterval(0.02))
                if log.first == spot, let row = log.rows[spot], row.height == height, abs(row.minY - top) < 1 {
                    return
                }
            } while Date() < deadline
            fatalError("Ждали строку \(spot.index) высотой \(height), получили \(String(describing: log.first))")
        }
        check(Spot(index: 0), height: 56, top: 180)
        for anchor in [Spot(index: 102), Spot(index: 11), Spot(index: 262)] {
            log.scroll?.scrollTo(anchor, anchor: .top)
            check(anchor, height: 56)
            for item in [LibraryDensity.compact, .spacious, .regular] {
                precondition(item.minHeight >= 44)
                defaults.set(item.rawValue, forKey: LookKey.libraryDensity)
                check(anchor, height: item.minHeight)
            }
        }
        withExtendedLifetime(window) {}
        print("H06: SwiftUI на macOS, 300 строк с повторами, девять смен плотности без потери якоря")
    }
}

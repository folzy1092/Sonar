import SwiftUI
import XCTest
@testable import Sonar

@MainActor
final class SocialScreenTests: XCTestCase {
    private let base = URL(string: "https://example.invalid/api")!

    @MainActor @Observable final class Navigation {
        var path: [Int] = []
        var visits = 0
        var departures = 0
        var destinations = 0
    }

    private struct Route<Screen: View>: View {
        @Bindable var navigation: Navigation
        var screen: Screen

        var body: some View {
            NavigationStack(path: $navigation.path) {
                screen
                    .toolbar(.hidden, for: .navigationBar)
                    .onAppear { navigation.visits += 1 }
                    .onDisappear { navigation.departures += 1 }
                    .navigationDestination(for: Int.self) { _ in
                        Color.black
                            .toolbar(.hidden, for: .navigationBar)
                            .onAppear { navigation.destinations += 1 }
                    }
            }.transaction { $0.disablesAnimations = true }
        }
    }

    private func move(_ navigation: Navigation, away: Bool) async throws {
        navigation.path = away ? [1] : []
        for _ in 0..<200 {
            if away ? (navigation.destinations >= 1 && navigation.departures >= 1) : navigation.visits >= 2 { return }
            try await Task.sleep(for: .milliseconds(10))
        }
        XCTFail("Не подтверждён переход через NavigationStack: \(away), \(navigation.visits), \(navigation.destinations), \(navigation.path)")
    }

    private func page<Screen: View>(_ screen: Screen) -> UIViewController {
        let view = screen
            .environment(ChromeState())
            .environment(Router())
            .environment(PlaylistMenuPresenter())
            .environment(SettingsStore.shared)
            .environment(PlaybackEngine.shared)
            .environment(LibraryStore.shared)
            .environment(OfflineMode.shared)
            .environment(\.scenePhase, .active)
            .environment(\.colorScheme, .dark)
        let host = UIHostingController(rootView: view)
        host.safeAreaRegions = []
        return host
    }

    private func show(_ host: UIViewController) throws -> UIWindow {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        window.rootViewController = host
        window.makeKeyAndVisible()
        window.layoutIfNeeded()
        return window
    }

    private func capture(_ host: UIViewController, _ label: String) async throws {
        try await Task.sleep(for: .milliseconds(180))
        host.view.layoutIfNeeded()
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let image = UIGraphicsImageRenderer(bounds: host.view.bounds, format: format).image { _ in
            host.view.drawHierarchy(in: host.view.bounds, afterScreenUpdates: true)
        }
        XCTAssertEqual(image.size.width, 390, accuracy: 1)
        let sample = XCTAttachment(image: image)
        sample.name = label
        sample.lifetime = .keepAlways
        add(sample)
    }

    func testGuestPreviewUsesProjectionWithoutOwnerProfile() async throws {
        let api = FakeAPI()
        api.on("GET /friends/preview/guest", 200,
               #"{"username":"alice","display_name":"Алиса","last_played":{"track":{"title":"Причал","artist":"Море"},"at":2},"likes":{"tracks":[{"ref":"ym:10","title":"Сад","artist":"Окна"}],"count":1}}"#)
        let store = FriendsStore(client: APIClient(base: base, token: "fixture", fetch: api.fetch))
        let host = page(ProfilePreviewView(store: store))
        let window = try show(host)
        defer { window.isHidden = true }
        try await capture(host, "R01-guest")
        XCTAssertEqual(api.count("GET /friends/preview/guest"), 1)
        XCTAssertEqual(api.requests.count, 1)
    }

    func testNotificationReadThenRemovedObjectOnReturn() async throws {
        let api = FakeAPI()
        api.on("GET /friends", 200, #"{"friends":[]}"#)
        api.on("GET /friends/requests", 200, #"{"incoming":[],"outgoing":[]}"#)
        let client = APIClient(base: base, token: "fixture", fetch: api.fetch)
        let social = FriendsStore(client: client), inbox = InboxStore(client: client)
        let now = InboxStore.nowMs()
        let from = InboxItem.From(username: "bob", displayName: "Борис")
        let card = InboxCard(makeTrack("sc:1", "Море", title: "Окна"))
        let item = InboxItem(id: "s1", kind: "suggestion", from: from, track: card, createdAt: now, updatedAt: now)
        var read = item
        read.readAt = now + 1
        read.updatedAt = now + 1
        api.on("POST /inbox/s1/read", 200, String(decoding: try JSONEncoder().encode(read), as: UTF8.self))
        inbox.receive(item)
        inbox.receive(.init(id: "r1", kind: "reaction", from: from, track: card, emoji: "+1", createdAt: now, updatedAt: now))
        let navigation = Navigation()
        let host = page(Route(navigation: navigation, screen: FriendsScreen(store: social, inbox: inbox)))
        let window = try show(host)
        defer { window.isHidden = true }
        try await capture(host, "R07-groups")
        try await inbox.markRead(item)
        XCTAssertEqual(inbox.waiting.first?.readAt, read.readAt)
        XCTAssertNil(inbox.waiting.first?.answer)
        try await move(navigation, away: true)
        read.track = nil
        read.updatedAt = now + 2
        inbox.receive(read)
        try await move(navigation, away: false)
        try await capture(host, "R07-return")
        XCTAssertTrue(inbox.waiting.isEmpty)
        XCTAssertEqual(inbox.suggested.count, 1)
        XCTAssertEqual(inbox.reactions.count, 1)
        XCTAssertNil(inbox.suggested.first?.track)
        XCTAssertEqual(api.count("POST /inbox/s1/read"), 1)
        XCTAssertEqual(api.count("POST /suggestions/s1/answer"), 0)
    }

    func testPublicCardAndRevocationWhenReturningToOpenPage() async throws {
        let api = FakeAPI()
        let source = #"{"kind":"playlist","name":"Ночной маршрут","by":"alice","tracks":[{"ref":"sc:123","title":"Стекло","artist":"Море"}]}"#
        let snapshot = try XCTUnwrap(ListShare.snapshot(try JSONValue(data: Data(source.utf8))))
        let preview = page(VStack(alignment: .leading, spacing: 12) {
            Text(t("Публичная карточка")).sonarFont(.h2)
            PlaylistCardContents(snap: snapshot, author: "alice", live: true)
        }.foregroundStyle(Theme.text).padding(20).frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            .background(Theme.background))
        let previewWindow = try show(preview)
        try await capture(preview, "R08-preview")
        previewWindow.isHidden = true
        XCTAssertTrue(api.requests.isEmpty)
        let route = "GET /share/p/Abc1234"
        api.on(route, 200, source)
        api.on(route, 410, source)
        let navigation = Navigation()
        let host = page(Route(navigation: navigation, screen: SharedListScreen(code: "Abc1234", client: APIClient(base: base, fetch: api.fetch))))
        let window = try show(host)
        defer { window.isHidden = true }
        try await capture(host, "R08-opened")
        XCTAssertEqual(api.count(route), 1)
        try await move(navigation, away: true)
        try await move(navigation, away: false)
        try await capture(host, "R08-revoked-return")
        XCTAssertEqual(api.count(route), 2)
    }
}

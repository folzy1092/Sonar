import SwiftUI

/// URL hints are never a source of identity. No cross-profile name lookup or raw data persistence.
@MainActor private final class FriendPortraitHeaders {
    static let shared = FriendPortraitHeaders()
    private struct Key: Hashable { let scope, ref: String }
    private struct Entry { let url: URL?; let expires: Double }
    private var cache: [Key: Entry] = [:]
    private var active: [Key: Task<URL?, Never>] = [:]

    static func https(_ raw: String?) -> URL? {
        guard let raw, raw.utf8.count <= 2048, let u = URL(string: raw), u.scheme == "https",
              u.host?.isEmpty == false, u.user == nil, u.password == nil else { return nil }
        return u
    }

    func lookup(_ ref: String, owner: String) async -> URL? {
        let key = Key(scope: owner, ref: ref)
        while !Task.isCancelled, owner == RemoteLibraryScope.ownerKey {
            let now = ProcessInfo.processInfo.systemUptime
            if let hit = cache[key], hit.expires > now { return hit.url }
            guard !OfflineFlag.isOn else { return nil }
            if let pending = active[key] { return await pending.value }
            if active.count >= 2, let pending = active.values.first {
                _ = await pending.value
                // The creating task owns retirement; let it run before competing again.
                await Task.yield()
                continue
            }
            let pending = Task { @MainActor in
                guard !OfflineFlag.isOn, owner == RemoteLibraryScope.ownerKey else { return nil as URL? }
                let raw = try? await MusicCore.shared.profileArtistHeader(ref)
                return Self.https(raw)
            }
            active[key] = pending
            let url = await pending.value
            active.removeValue(forKey: key)
            guard !OfflineFlag.isOn, owner == RemoteLibraryScope.ownerKey else { return nil }
            if cache.count >= 64, let first = cache.min(by: { $0.value.expires < $1.value.expires })?.key { cache.removeValue(forKey: first) }
            cache[key] = Entry(url: url, expires: ProcessInfo.processInfo.systemUptime + (url == nil ? 60 : 3600))
            return url
        }
        return nil
    }
}

/// Labels follow a successful image decode, not mere presence of a URL in the response.
@MainActor enum FriendPortraitResolution {
    enum Source { case portrait, cover }
    static func resolve(_ artist: FriendProfile.TopArtist,
                        current: @MainActor () -> Bool, header: @MainActor (String) async -> URL?,
                        retry: @MainActor (URL) async -> UIImage? = { _ in nil },
                        decode: @MainActor (URL) async -> UIImage?) async -> (UIImage, Source)? {
        var tried = Set<URL>()
        @MainActor func attempt(_ url: URL?, as source: Source) async -> (UIImage, Source)? {
            guard current(), let url, tried.insert(url).inserted, let image = await decode(url),
                  current() else { return nil }
            return (image, source)
        }
        if let ref = artist.verifiedRef {
            let direct = FriendPortraitHeaders.https(artist.avatarURL)
            if let photo = await attempt(direct, as: .portrait) { return photo }
            if current() {
                let fresh = await header(ref)
                if let photo = await attempt(fresh, as: .portrait) { return photo }
                if current(), let url = fresh ?? direct, let image = await retry(url), current() {
                    return (image, .portrait)
                }
            }
        }
        return await attempt(FriendPortraitHeaders.https(artist.coverURL), as: .cover)
    }
}

struct FriendArtistPortrait: View {
    let artist: FriendProfile.TopArtist
    let owner: String?
    let offline: Bool
    @Environment(\.displayScale) private var scale
    @State private var image: UIImage?

    var body: some View {
        ZStack {
            Theme.raised
            if let image { Image(uiImage: image).resizable().scaledToFill() }
            else { SonarIcon(.music, size: 20).foregroundStyle(Theme.textTertiary) }
        }
        .clipShape(Circle())
        .accessibilityHidden(true)
        .task(id: [owner ?? "", String(offline)]) {
            image = nil
            guard let owner, owner == RemoteLibraryScope.ownerKey else { return }
            let px = max(1, Int((72 * scale).rounded(.up)))
            let result = await FriendPortraitResolution.resolve(artist, current: {
                !Task.isCancelled && owner == RemoteLibraryScope.ownerKey
            }, header: { ref in
                await FriendPortraitHeaders.shared.lookup(ref, owner: owner)
            }, retry: { url in
                await ImageLoader.shared.retryFriendPortrait(url, px: px)
            }, decode: { url in
                await ImageLoader.shared.image(url, px: px)
            })
            if !Task.isCancelled, owner == RemoteLibraryScope.ownerKey { image = result?.0 }
        }
    }
}

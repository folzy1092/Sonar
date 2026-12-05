import SwiftUI

/// Альбом из доступного без сети (`OfflineGroups`, как ПК: локальный список треков, без страницы в сети).
@MainActor
struct OfflineGroupSheet: View {
    let group: OfflineGroup
    @Environment(PlaybackEngine.self) private var engine
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack(spacing: 14) {
                    CoverImage(url: group.cover, cornerRadius: 12)
                        .frame(width: 84, height: 84)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(group.title)
                            .sonarFont(.sub)
                            .foregroundStyle(Theme.text)
                            .lineLimit(2)
                        Text("\(group.subtitle) · \(tracksCount(group.tracks.count))")
                            .sonarFont(.small)
                            .foregroundStyle(Theme.textSecondary)
                            .lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }
                VStack(spacing: 4) {
                    ForEach(Array(group.tracks.enumerated()), id: \.element.ref) { index, track in
                        TrackRow(track: track, playing: engine.current?.ref == track.ref) {
                            engine.play(group.tracks, at: index, context: group.title, tapped: true)
                        }
                    }
                }
            }
            .padding(.horizontal, 20)
            .padding(.vertical, 24)
        }
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
        .presentationBackground(Theme.background)
    }
}

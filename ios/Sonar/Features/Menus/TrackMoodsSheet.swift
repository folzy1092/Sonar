import SwiftUI

/// «Настроение трека»: свои теги («Бег», «Ночь»…) капсулами, несколько сразу. Нажатие ставит или снимает тег
/// (`TrackMoods.toggle` → `LibraryStore.rememberMoods`, уходит синком). Sonar Mix и умные плейлисты верят
/// тегу сильнее жанра.
struct TrackMoodsSheet: View {
    let track: Track
    @Environment(LibraryStore.self) private var library

    private var picked: [String] { library.moods(for: track.ref) }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(t("Настроение трека"))
                .font(.system(size: 20, weight: .bold))
                .foregroundStyle(Theme.text)
            Text(t("Sonar Mix и умные плейлисты верят тегу сильнее жанра"))
                .font(.system(size: 14))
                .foregroundStyle(Theme.textSecondary)
                .padding(.top, 4)
            MoodFlow(spacing: 8) {
                ForEach(TrackMoods.keys, id: \.self) { key in
                    chip(key)
                }
            }
            .padding(.top, 18)
        }
        .padding(.horizontal, 6)
    }

    private func chip(_ key: String) -> some View {
        let on = picked.contains(key)
        return Button {
            withAnimation(Motion.spring) { library.rememberMoods(TrackMoods.toggle(picked, key), for: track.ref) }
        } label: {
            HStack(spacing: 6) {
                if on {
                    SonarIcon(.check, size: 14)
                        .transition(.scale.combined(with: .opacity))
                }
                Text(TrackMoods.label(key))
                    .font(.system(size: 15, weight: .semibold))
            }
            .foregroundStyle(on ? Theme.background : Theme.text)
            .padding(.horizontal, 16)
            .frame(height: 38)
            .background(on ? Theme.accent : Theme.raised.opacity(0.92), in: Capsule())
            .contentShape(Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.94))
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

/// Перенос капсул по строкам: сколько влезло в ширину — дальше новая строка.
private struct MoodFlow: Layout {
    var spacing: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? .infinity
        let rows = arrange(subviews, width: width)
        let height = rows.last.map { $0.y + $0.height } ?? 0
        let used = rows.map(\.right).max() ?? 0
        return CGSize(width: proposal.width ?? used, height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        for row in arrange(subviews, width: bounds.width) {
            for (index, x) in row.items {
                subviews[index].place(at: CGPoint(x: bounds.minX + x, y: bounds.minY + row.y), proposal: .unspecified)
            }
        }
    }

    private struct Row {
        var y: CGFloat
        var height: CGFloat = 0
        var right: CGFloat = 0
        var items: [(Int, CGFloat)] = []
    }

    private func arrange(_ subviews: Subviews, width: CGFloat) -> [Row] {
        var rows: [Row] = []
        var row = Row(y: 0)
        for (index, view) in subviews.enumerated() {
            let size = view.sizeThatFits(.unspecified)
            let x = row.items.isEmpty ? 0 : row.right + spacing
            if !row.items.isEmpty, x + size.width > width {
                rows.append(row)
                row = Row(y: row.y + row.height + spacing)
                row.items.append((index, 0))
                row.right = size.width
                row.height = size.height
                continue
            }
            row.items.append((index, x))
            row.right = x + size.width
            row.height = max(row.height, size.height)
        }
        if !row.items.isEmpty { rows.append(row) }
        return rows
    }
}

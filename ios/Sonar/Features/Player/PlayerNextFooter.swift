import SwiftUI

enum PlayerMatteFill {
    static let context = Color(red: 0.29, green: 0.29, blue: 0.30).opacity(0.94)
    static let controls = Color(red: 0.16, green: 0.17, blue: 0.17).opacity(0.96)
    static let next = Color(red: 0.26, green: 0.26, blue: 0.27).opacity(0.94)
}

/// Оформление кнопки не зависит от текущей позиции плеера: меняется только
/// отсчет, а не строка, которую двигает MarqueeText.
struct PlayerNextFooter: View {
    let title: String
    let artist: String
    let coverURL: String?
    let countdown: Int?
    let openQueue: @MainActor () -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var line: String { "\(t("Далее")): \(title)" }
    private var accessLabel: String { artist.isEmpty ? line : "\(line), \(artist)" }

    var body: some View {
        Button(action: openQueue) {
            HStack(spacing: 7) {
                CoverImage(url: coverURL, cornerRadius: 5)
                    .frame(width: 23, height: 23)
                    .accessibilityHidden(true)
                if reduceMotion {
                    Text(verbatim: line)
                        .font(.caption.weight(.semibold))
                        .lineLimit(1)
                        .truncationMode(.tail)
                        .frame(maxWidth: .infinity, alignment: .leading)
                } else {
                    MarqueeText(text: line, font: .caption.weight(.semibold), color: Color(PlayerMetrics.text),
                                speed: 24, gap: 24, initialPause: 1.2)
                        .layoutPriority(1)
                }
                if let countdown {
                    Text(verbatim: FullPlayerView.time(Double(countdown)))
                        .font(.caption2.monospacedDigit())
                        .foregroundStyle(Color(PlayerMetrics.inactive))
                        .fixedSize(horizontal: true, vertical: false)
                }
            }
            // Обложка физически слева при любом языке интерфейса; строка
            // сохраняет обычное обработанное системой направление своих слов.
            .environment(\.layoutDirection, .leftToRight)
            .foregroundStyle(Color(PlayerMetrics.text))
            .padding(.horizontal, 9)
            .padding(.vertical, 4)
            .frame(minHeight: 32)
            .background(PlayerMatteFill.next, in: Capsule())
            .frame(minHeight: 44)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle())
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: accessLabel))
        .accessibilityHint(t("Очередь"))
        .accessibilityIdentifier("player.next-in-queue")
    }
}

/// Порядок подвидов: прошедшее время, полное время, кнопка очереди (если есть).
struct PlayerTimeRowLayout: Layout {
    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard subviews.count >= 2 else { return .zero }
        let timing = timings(in: subviews)
        let hasNext = subviews.count == 3
        let ideal = hasNext
            ? PlayerFooterGeometry.idealWidth(leading: timing.leading.width, trailing: timing.trailing.width)
            : timing.leading.width + timing.trailing.width + PlayerFooterGeometry.columnGap
        let width = proposal.width.map { $0.isFinite ? max(0, $0) : ideal } ?? ideal
        let geometry = nextGeometry(in: subviews, width: width, timing: timing)
        return CGSize(width: width, height: geometry.height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard subviews.count >= 2 else { return }
        let timing = timings(in: subviews)
        let geometry = nextGeometry(in: subviews, width: bounds.width, timing: timing)
        let inline = geometry.arrangement?.inline == true
        let timeY = bounds.minY + (inline ? geometry.height : timing.height) / 2
        subviews[0].place(at: CGPoint(x: bounds.minX, y: timeY), anchor: .leading, proposal: .unspecified)
        subviews[1].place(at: CGPoint(x: bounds.maxX, y: timeY), anchor: .trailing, proposal: .unspecified)
        if let arrangement = geometry.arrangement {
            let top = bounds.minY + (inline
                ? (geometry.height - geometry.queueHeight) / 2 : timing.height + PlayerFooterGeometry.rowGap)
            subviews[2].place(at: CGPoint(x: bounds.midX, y: top), anchor: .top,
                              proposal: ProposedViewSize(width: arrangement.queueWidth, height: nil))
        }
    }

    private typealias Times = (leading: CGSize, trailing: CGSize, height: CGFloat)

    private func timings(in subviews: Subviews) -> Times {
        let left = subviews[0].sizeThatFits(.unspecified)
        let right = subviews[1].sizeThatFits(.unspecified)
        return (left, right, max(PlayerMetrics.Bottom.timeRowHeight, left.height, right.height))
    }

    private func nextGeometry(in subviews: Subviews, width: CGFloat, timing: Times)
        -> (arrangement: PlayerFooterGeometry.Arrangement?, queueHeight: CGFloat, height: CGFloat) {
        guard subviews.count == 3 else { return (nil, 0, timing.height) }
        let arrangement = PlayerFooterGeometry.arrange(width: width, leading: timing.leading.width, trailing: timing.trailing.width)
        let queueHeight = subviews[2].sizeThatFits(ProposedViewSize(width: arrangement.queueWidth, height: nil)).height
        let height = arrangement.inline ? max(queueHeight, timing.height) : timing.height + PlayerFooterGeometry.rowGap + queueHeight
        return (arrangement, queueHeight, height)
    }
}

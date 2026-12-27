import SwiftUI

/// Капсула следующего трека: постоянная строка без обратного отсчета.
/// Текущее и полное время остаются снаружи, доступное место занимают название и исполнитель.
enum PlayerBlendCue {
    static func time(phase: BlendPhase, current: String?, next: String, from: String, to: String,
                     cueMs: Double, position: Double, duration: Double) -> Double? {
        guard phase == .planned || phase == .prerolling, current == from, next == to,
              cueMs.isFinite, cueMs > position * 1000, cueMs < duration * 1000 else { return nil }
        return cueMs / 1000
    }
}

struct PlayerNextFooter: View {
    let title: String
    let artist: String
    let coverURL: String?
    var cue: String? = nil
    let openQueue: @MainActor () -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var nextTitle: String {
        if let cue { return t("Blend в {time}", ["time": cue]) + " · " + title }
        return t("Далее") + " · " + title
    }
    private var line: String { artist.isEmpty ? nextTitle : "\(nextTitle) · \(artist)" }
    private var accessLabel: String { artist.isEmpty ? nextTitle : "\(nextTitle), \(artist)" }

    var body: some View {
        Button(action: openQueue) {
            HStack(spacing: 7) {
                CoverImage(url: coverURL, cornerRadius: 5)
                    .frame(width: 23, height: 23)
                    .accessibilityHidden(true)
                ViewThatFits(in: .horizontal) {
                    Text(verbatim: line)
                        .font(.caption.weight(.semibold))
                        .lineLimit(1)
                        .fixedSize(horizontal: true, vertical: false)
                    if reduceMotion {
                        Text(verbatim: line)
                            .font(.caption.weight(.semibold))
                            .lineLimit(1)
                            .truncationMode(.tail)
                    } else {
                        MarqueeText(text: line, font: .caption.weight(.semibold), color: Color(PlayerMetrics.text),
                                    speed: 24, gap: 24, initialPause: 1.2)
                    }
                }
            }
            // Обложка физически слева при любом языке интерфейса; строка
            // сохраняет обычное обработанное системой направление своих слов.
            .environment(\.layoutDirection, .leftToRight)
            .foregroundStyle(Color(PlayerMetrics.text))
            .padding(.horizontal, 9)
            .padding(.vertical, 4)
            .frame(minHeight: 32)
            .background { PlayerSurfaceFill(shape: Capsule(), role: .next) }
            .frame(minHeight: 44)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle())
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

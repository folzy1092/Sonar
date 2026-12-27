import SwiftUI

/// «Предложить в очередь» (PACK_2 §13): карточка над нижней панелью, по одной, старые первыми — как ПК
/// `app/InboxCard.svelte`. Ответ уходит на сервер (карточка гаснет на всех моих устройствах), потом трек — в очередь.
struct SuggestionCard: View {
    let item: InboxItem
    let more: Int
    @Environment(Router.self) private var router
    @State private var busy = false
    @State private var missing: String?

    var body: some View {
        VStack(alignment: .leading, spacing: Sp.s3) {
            HStack(spacing: Sp.s3) {
                CoverImage(url: item.track?.coverURL, cornerRadius: 8).frame(width: 44, height: 44)
                VStack(alignment: .leading, spacing: 1) {
                    Text(t("{name} предлагает", ["name": item.name])).sonarFont(.meta).foregroundStyle(Theme.accent).lineLimit(1)
                    Text(item.track?.title ?? "").sonarFont(.small, weight: .medium).lineLimit(1)
                    Text(item.track?.artist ?? "").sonarFont(.meta).foregroundStyle(Theme.textSecondary).lineLimit(1)
                }
                Spacer(minLength: 0)
                if more > 0 {
                    Text("+\(more)").sonarFont(.meta, weight: .semibold).monospacedDigit()
                        .padding(.horizontal, Sp.s2).frame(height: 22)
                        .background(Theme.raised, in: Capsule())
                        .accessibilityLabel(t("Ещё предложения") + " \(more)")
                }
            }
            if missing == item.id {
                Text(t("Объект больше недоступен")).sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary).fixedSize(horizontal: false, vertical: true)
            }
            HStack(spacing: Sp.s2) {
                answerButton(t("Играть следом"), .next, primary: true)
                answerButton(t("В очередь"), .queue, primary: false)
                answerButton(t("Не надо"), .no, primary: false)
            }
        }
        .padding(Sp.s3)
        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .accessibilityElement(children: .contain)
        .accessibilityLabel(t("Предложение от друга"))
    }

    private func answerButton(_ title: String, _ action: InboxAnswer, primary: Bool) -> some View {
        Button { Task { await answer(action) } } label: {
            Text(title).sonarFont(.small, weight: .semibold).lineLimit(1).minimumScaleFactor(0.85)
                .frame(maxWidth: .infinity).frame(height: Ctl.s)
                .foregroundStyle(primary ? Theme.accentInk : Theme.text)
                .background(primary ? Theme.accent : Theme.raised, in: Capsule())
        }
        .buttonStyle(PressableStyle(scale: 0.96))
        .disabled(busy)
    }

    private func answer(_ action: InboxAnswer) async {
        guard !busy else { return }
        busy = true
        missing = nil
        defer { busy = false }
        do {
            try await InboxStore.shared.answer(item, action)
        } catch let error as APIError where error.code == "missing_track" {
            missing = item.id
        } catch {
            router.say(error.localizedDescription)
        }
    }
}

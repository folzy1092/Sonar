import SwiftUI

/// «Где играть» → «Скачанное с ПК»: забрать по Wi‑Fi то, что скачано на привязанном пультом ПК
/// (`PCFileTransfer`). Видна, пока телефон привязан к ПК, — синк при этом может идти и через сервер.
struct PCFilesCard: View {
    let pc: RemoteSyncPC
    private var transfer: PCFileTransfer { PCFileTransfer.shared }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(t("Скачанное с {name}", ["name": pc.name]))
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(Theme.textSecondary)
            HStack(spacing: 12) {
                Text(status)
                    .font(.system(size: 14, weight: transfer.lastError == nil ? .regular : .medium))
                    .foregroundStyle(transfer.lastError == nil ? Theme.text : Theme.danger)
                    .fixedSize(horizontal: false, vertical: true)
                    .contentTransition(.numericText())
                Spacer(minLength: 0)
                Button {
                    Task { await transfer.run(pc: pc) }
                } label: {
                    ZStack {
                        Text(t("Забрать")).opacity(transfer.running ? 0 : 1)
                        if transfer.running { ProgressView().tint(Theme.accentInk) }
                    }
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(Theme.accentInk)
                    .padding(.horizontal, 14)
                    .frame(height: 38)
                    .background(Theme.accent, in: Capsule())
                }
                .buttonStyle(PressableStyle())
                .disabled(transfer.running)
            }
            if transfer.running, transfer.total > 0 {
                ProgressView(value: progress)
                    .tint(Theme.accent)
                    .transition(.opacity)
            }
            Text(t("Треки, скачанные на ПК, лягут в «Скачанное» и будут играть без сети. Если оборвётся, продолжим с того же места."))
                .font(.system(size: 12))
                .foregroundStyle(Theme.textTertiary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(16)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous))
        .animation(Motion.spring, value: transfer.running)
        .animation(Motion.spring, value: transfer.lastError)
    }

    /// Весь заход: готовые файлы плюс доля текущего.
    private var progress: Double {
        guard transfer.total > 0 else { return 0 }
        return min(1, (Double(transfer.done) + transfer.fileProgress) / Double(transfer.total))
    }

    private var status: String {
        if transfer.running {
            guard transfer.total > 0 else { return t("Смотрю, что скачано на ПК…") }
            return t("Забираю {done} из {total}…", ["done": "\(min(transfer.done + 1, transfer.total))", "total": "\(transfer.total)"])
        }
        if let error = transfer.lastError { return error }
        guard let count = transfer.lastCount else { return "" }
        return count == 0 ? t("Всё скачанное с ПК уже здесь") : t("Забрано треков: {count}", ["count": "\(count)"])
    }
}

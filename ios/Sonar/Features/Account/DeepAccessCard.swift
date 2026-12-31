import SwiftUI

/// Экран «Подписка»: основание доступа к функциям, оплата, платежи на сервере и у Dev — «Тестировать как
/// бесплатный пользователь» (как ПК `pages/settings/AccessCard.svelte`). Режим — `DeepAccess`, только в памяти.
struct DeepAccessCard: View {
    @State private var account = AccountStore.shared

    private var signedIn: Bool { account.user != nil }

    var body: some View {
        // читает `DeepAccess` и `AccountStore` (@Observable) — карточка перерисуется при включении и выходе
        let testing = SonarDeep.testFreeOn
        VStack(alignment: .leading, spacing: 12) {
            SystemSection {
                SystemRow(title: t("Доступ к функциям"), subtitle: t(SonarDeep.basisText(SonarDeep.myAccessBasis)))
                RowDivider()
                SystemRow(title: t("Оплата"), subtitle: paidText)
                if signedIn {
                    RowDivider()
                    SystemRow(title: t("Платежи на сервере"), value: SonarDeep.myPaymentsOpen ? t("Включены") : t("Выключены"))
                }
                if SonarDeep.testFreeAvailable {
                    RowDivider()
                    SystemToggle(title: t("Тестировать как бесплатный пользователь"),
                                 subtitle: t("Только на этом устройстве и до перезапуска. Данные и настройки звука не меняются"),
                                 isOn: Binding(get: { testing }, set: { SonarDeep.setTestFree($0) }))
                }
            }
            if testing {
                Text(t("Сейчас действуют пределы бесплатного: до {playlists} своих плейлистов, перенос до {tracks} треков; сведение, реверб и пространство 3D+ не звучат.",
                       ["playlists": String(SonarDeep.freePlaylists), "tracks": String(SonarDeep.freeImportTracks)]))
                    .sonarFont(.meta)
                    .foregroundStyle(Theme.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 4)
                Text(t("Сервер проверяет свои права сам: сборки, чаты, комнаты и админка остаются как у Dev."))
                    .sonarFont(.meta)
                    .foregroundStyle(Theme.textTertiary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 4)
                SecondaryButton(title: t("Выйти из режима тестирования")) { SonarDeep.setTestFree(false) }
            }
        }
        .animation(Motion.spring, value: testing)
    }

    /// Оплаченная подписка (или место в чужой) — без статуса Dev и без режима тестирования.
    private var paidText: String {
        let paid = SonarDeep.minePaid()
        guard paid.tier == .deep else { return t("Нет оплаченной подписки") }
        let plan = SonarDeep.plans.first { $0.id == paid.plan }?.name ?? paid.plan ?? ""
        if paid.seat { return t("Место в подписке {plan}", ["plan": plan]) }
        guard let until = paid.until else { return t("Sonar Deep {plan}", ["plan": plan]) }
        return t("Sonar Deep {plan}", ["plan": plan]) + " · " +
            t("Общий срок подписки до {date}", ["date": until.formatted(date: .long, time: .omitted)])
    }
}

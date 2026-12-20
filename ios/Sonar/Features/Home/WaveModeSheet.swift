import SwiftUI
import UIKit

/// Настроения Sonar Mix — долгое нажатие на поле точек (вид — `IMG` 09:51 владельца). Режимы те же,
/// что в ПК-клиенте (`wave.rs` MODES): Обычное, Весёлое, Спокойное, Грустное, Жёсткое, Ночное, Сон,
/// Популярное, Концентрация. Плитки в две колонки, пока самое длинное название влезает в одну строку (иначе —
/// в одну колонку, название переносится по словам: крупный шрифт, длинные переводы, маленький экран); у каждой
/// свой значок. Выбор показан контуром, как и в подборе, языке и жанре ниже.
/// Выбор применяется при закрытии шторки — и по «Готово», и смахиванием вниз; если волна играет, она
/// перезапускается в новом настроении. Подбор, язык и жанр (`WaveOptionsRows`) пишутся в настройки сразу.
struct WaveModeSheet: View {
    @Environment(PlaybackEngine.self) private var engine
    @Environment(\.dismiss) private var dismiss
    /// Что выбрал пользователь, пока шторка открыта; nil — ничего не трогал, показывается текущее настроение волны.
    @State private var touched: WaveMode?
    @State private var contentWidth: CGFloat = 0
    /// Кегль названия и минимальная высота плитки растут вместе с Dynamic Type.
    @ScaledMetric(relativeTo: .body) private var titleSize: CGFloat = TypeScale.body.size
    @ScaledMetric(relativeTo: .body) private var tileMin: CGFloat = 58

    private var choice: WaveMode { touched ?? engine.waveMode }

    private var columns: Int {
        let widest = WaveMode.allCases.map { WaveModeLayout.titleWidth(t($0.title), size: titleSize) }.max() ?? 0
        return WaveModeLayout.columns(available: contentWidth, widestTitle: widest)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    Text(t("Настроения"))
                        .sonarFont(.body, weight: .medium)
                        .foregroundStyle(Theme.textSecondary)
                        .padding(.leading, Sp.s1)
                    grid
                        .padding(.top, 14)
                    Text(t(choice.subtitle))
                        .sonarFont(.small)
                        .foregroundStyle(Theme.textSecondary)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(maxWidth: .infinity)
                        .padding(.top, 18)
                        .id(choice)
                        .transition(.opacity)
                    WaveOptionsRows()
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                // последний пункт не прижат к кнопке «Готово»
                .padding(.bottom, Sp.s5)
                .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { contentWidth = $0 }
            }
            .defaultScrollAnchor(.top)
            .scrollBounceBehavior(.basedOnSize)
            Button {
                commit()
                dismiss()
            } label: {
                Text(t("Готово"))
                    .sonarFont(.sub)
                    .foregroundStyle(Theme.background)
                    .multilineTextAlignment(.center)
                    .padding(.vertical, Sp.s3)
                    .frame(maxWidth: .infinity, minHeight: 56)
                    .background(Theme.text, in: Capsule())
            }
            .buttonStyle(PressableStyle(scale: 0.97))
        }
        .padding(.horizontal, Theme.gutter)
        .padding(.top, 30)
        .padding(.bottom, 12)
        .animation(Motion.spring, value: choice)
        // смахнули шторку вниз, не нажав «Готово», — выбор всё равно применяется и запоминается
        .onDisappear { commit() }
    }

    private func commit() {
        if let mode = WaveModeLayout.modeToApply(picked: touched, current: engine.waveMode) { engine.setWaveMode(mode) }
    }

    private var grid: some View {
        let cols = columns
        let rows = WaveModeLayout.rows(WaveMode.allCases, columns: cols)
        return VStack(spacing: WaveModeLayout.spacing) {
            ForEach(rows.indices, id: \.self) { r in
                HStack(spacing: WaveModeLayout.spacing) {
                    ForEach(Array(rows[r].enumerated()), id: \.element) { c, mode in
                        tile(mode, columns: cols)
                            .cascade(r * cols + c)
                    }
                    // неполный ряд: пустая половина, чтобы плитки не растягивались на всю ширину
                    if rows[r].count < cols {
                        Color.clear.frame(maxWidth: .infinity, maxHeight: 0)
                    }
                }
            }
        }
    }

    private func tile(_ mode: WaveMode, columns: Int) -> some View {
        let selected = choice == mode
        let single = columns == 1
        return Button {
            touched = mode
            Haptics.select()
        } label: {
            HStack(spacing: WaveModeLayout.iconGap) {
                SonarIcon(Self.icon(mode), size: WaveModeLayout.iconSize)
                    .foregroundStyle(Theme.textSecondary)
                    .accessibilityHidden(true)
                Text(t(mode.title))
                    .sonarFont(.body, weight: .medium)
                    .foregroundStyle(Theme.text)
                    .multilineTextAlignment(.leading)
                    // две колонки — название всегда одной строкой (раскладка выбрана по его ширине); одна — переносится
                    .lineLimit(single ? nil : 1)
                    .minimumScaleFactor(single ? 1 : 0.8)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, WaveModeLayout.tilePadding)
            .padding(.vertical, Sp.s3)
            .frame(maxWidth: .infinity, minHeight: tileMin, maxHeight: .infinity, alignment: .leading)
            .modifier(MixChoiceSurface(shape: RoundedRectangle(cornerRadius: 20, style: .continuous), selected: selected))
        }
        .buttonStyle(PressableStyle(scale: 0.96))
        .accessibilityAddTraits(selected ? .isSelected : [])
    }

    static func icon(_ mode: WaveMode) -> IconName {
        switch mode {
        case .own: .heart
        case .fun: .sun
        case .calm: .headphone
        case .sad: .rain
        case .hard: .bolt
        case .night: .moon
        case .sleep: .eyeClosed
        case .popular: .fire
        case .focus: .headphone
        case .fresh: .leaf
        }
    }
}

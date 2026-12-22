import CoreGraphics
import SwiftUI

/// Все числа вида «Д4» полного плеера (`docs/PLAYER_D4.md`), сверены с макетом `docs/player-d4/mock/*.html`
/// (390 × 844, нижняя безопасная зона 34). Раскладка берёт размеры только отсюда. Чистые значения, без состояния и UI.
enum PlayerMetrics {
    /// Цвет числами: `r`, `g`, `b` — 0…255 (как в CSS макета), `a` — 0…1. Без SwiftUI, чтобы тест собирался без UI.
    struct RGBA: Equatable, Sendable {
        let r: Double
        let g: Double
        let b: Double
        let a: Double
        init(_ r: Double, _ g: Double, _ b: Double, _ a: Double = 1) {
            self.r = r; self.g = g; self.b = b; self.a = a
        }
    }

    /// Текст и значки в макете — не чистый белый, а #f5f5f5 (`color:#f5f5f5`).
    static let text = RGBA(245, 245, 245) // PLAYER_D4 §2.1 (макет)
    /// Неактивные значки, время, исполнитель в шапке текста: #f5f5f5 на 66 %.
    static let inactive = RGBA(245, 245, 245, 0.66) // PLAYER_D4 §2.1
    /// Чистый #fff в макете: заполнение и фон полосы, круг «играть», круг перемешивания, круг активной Т.
    static let pureWhite = RGBA(255, 255, 255) // PLAYER_D4 §2.1 (макет)

    /// Низ экрана, общий для обложки и текста (PLAYER_D4 §2.1), снизу вверх.
    enum Bottom {
        /// Поля капсулы значков от краёв экрана.
        static let capsuleSideInset: CGFloat = 12 // PLAYER_D4 §2.1
        /// Высота капсулы значков.
        static let capsuleHeight: CGFloat = 48 // PLAYER_D4 §2.1
        /// Зазор капсула ↔ транспорт.
        static let capsuleToTransport: CGFloat = 16 // PLAYER_D4 §2.1
        /// Высота ряда транспорта.
        static let transportHeight: CGFloat = 64 // PLAYER_D4 §2.1
        /// Левый и правый край транспорта, времени и полосы.
        static let edgeInset: CGFloat = 24 // PLAYER_D4 §2.1
        /// Зазор транспорт ↔ время.
        static let transportToTime: CGFloat = 4 // PLAYER_D4 §2.1
        /// Высота строки времени.
        static let timeRowHeight: CGFloat = 16 // PLAYER_D4 §2.1
        /// Шрифт времени.
        static let timeFont: CGFloat = 12 // PLAYER_D4 §2.1
        /// Зазор время ↔ полоса.
        static let timeToBar: CGFloat = 7 // PLAYER_D4 §2.1
        /// Высота полосы прогресса.
        static let barHeight: CGFloat = 4 // PLAYER_D4 §2.1
        static let coverBarExtra: CGFloat = 2
        static let coverTransportExtra: CGFloat = 4
        /// Нижний край капсулы значков ниже нижней безопасной зоны (в макете 812 при зоне 810).
        static let capsuleBelowSafeArea: CGFloat = 2 // PLAYER_D4 §2.1
        /// Нижний край капсулы значков ниже безопасной зоны: не больше самой зоны (на экране без неё, iPhone SE, — 0).
        static func capsuleOverlap(safeBottom: CGFloat) -> CGFloat { // PLAYER_D4 §2.1
            min(capsuleBelowSafeArea, max(0, safeBottom))
        }
        /// Закругление полосы. Не в разметке: ползунок `PlayerSlider` не меняем (§6), он рисует свою полосу (HANDOFF, отклонения).
        static let barRadius: CGFloat = 2 // PLAYER_D4 §2.1
        /// Заполнение полосы: чистый белый. Не в разметке: ползунок не меняем (§6) (HANDOFF, отклонения).
        static let barFill = PlayerMetrics.pureWhite // PLAYER_D4 §2.1
        /// Фон полосы: белый 28 %. Не в разметке: ползунок не меняем (§6) (HANDOFF, отклонения).
        static let barTrack = RGBA(255, 255, 255, 0.28) // PLAYER_D4 §2.1
        /// Время и значки транспорта: цвет значков и подписей — `PlayerMetrics.text`, неактивные — `PlayerMetrics.inactive`.
        static let timeColor = PlayerMetrics.inactive // PLAYER_D4 §2.1 (макет)

        /// Сумма от верха полосы до низа капсулы: 159.
        static var stackHeight: CGFloat { // PLAYER_D4 §2.1
            barHeight + timeToBar + timeRowHeight + transportToTime + transportHeight + capsuleToTransport + capsuleHeight
        }

        /// Кнопки транспорта.
        enum Transport {
            /// Повтор и перемешивание: значок.
            static let toggleIcon: CGFloat = 24 // PLAYER_D4 §2.1
            /// Повтор и перемешивание: рамка касания.
            static let toggleFrame: CGFloat = 44 // PLAYER_D4 §2.1
            /// Назад и вперёд: значок.
            static let skipIcon: CGFloat = 30 // PLAYER_D4 §2.1
            /// Назад и вперёд: рамка касания.
            static let skipFrame: CGFloat = 52 // PLAYER_D4 §2.1
            /// «Играть»: белый круг.
            static let playCircle: CGFloat = 64 // PLAYER_D4 §2.1
            /// «Играть»: значок.
            static let playIcon: CGFloat = 30 // PLAYER_D4 §2.1
            /// «Играть»: цвет круга.
            static let playCircleFill = PlayerMetrics.pureWhite // PLAYER_D4 §2.1
            /// «Играть»: цвет значка #0a0a0a.
            static let playIconColor = RGBA(10, 10, 10) // PLAYER_D4 §2.1
            /// Назад, вперёд: #f5f5f5; повтор и перемешивание — `inactive`.
            static let skipColor = PlayerMetrics.text // PLAYER_D4 §2.1
        }

        /// Капсула значков.
        enum IconCapsule {
            /// Число колонок.
            static let columns = 5 // PLAYER_D4 §2.1
            /// Внутренние поля слева и справа.
            static let innerPadding: CGFloat = 10 // PLAYER_D4 §2.1
            /// Высота кнопки (колонка нажимается вся).
            static let button: CGFloat = 44 // PLAYER_D4 §2.1
            /// Закругление капсулы (макет: 24).
            static let radius: CGFloat = 24 // PLAYER_D4 §2.1 (макет)
            static let heartIcon: CGFloat = 24 // PLAYER_D4 §2.1
            static let addIcon: CGFloat = 26 // PLAYER_D4 §2.1
            static let lyricsIcon: CGFloat = 24 // PLAYER_D4 §2.1
            static let equalizerIcon: CGFloat = 24 // PLAYER_D4 §2.1
            /// Т при открытом тексте: белый круг.
            static let lyricsActiveCircle: CGFloat = 40 // PLAYER_D4 §2.1
            static let lyricsActiveIcon: CGFloat = 22 // PLAYER_D4 §2.1
            static let lyricsActiveCircleFill = PlayerMetrics.pureWhite // PLAYER_D4 §2.1 (макет)
            static let lyricsActiveIconColor = RGBA(10, 10, 10) // PLAYER_D4 §2.1
            /// «1×»: шрифт, строка, межбуквенный.
            static let speedFont: CGFloat = 17 // PLAYER_D4 §2.1
            static let speedLine: CGFloat = 24 // PLAYER_D4 §2.1
            static let speedTracking: CGFloat = -0.3 // PLAYER_D4 §2.1
            /// Тёмное стекло: rgba(14,18,26,.5).
            static let glassFill = RGBA(14, 18, 26, 0.5) // PLAYER_D4 §2.1
            /// Не в разметке: радиус и насыщенность материала SwiftUI не настраиваются, берём `.ultraThinMaterial`
            /// (HANDOFF, отклонения).
            static let blurRadius: CGFloat = 24 // PLAYER_D4 §2.1
            /// Не в разметке: см. `blurRadius` (HANDOFF, отклонения).
            static let blurSaturation: Double = 1.5 // PLAYER_D4 §2.1
            /// Рамка 1 pt rgba(255,255,255,.12).
            static let borderWidth: CGFloat = 1 // PLAYER_D4 §2.1
            static let borderColor = RGBA(255, 255, 255, 0.12) // PLAYER_D4 §2.1
            /// Тень 0 14 40 rgba(0,0,0,.32).
            static let shadowY: CGFloat = 14 // PLAYER_D4 §2.1
            static let shadowBlur: CGFloat = 40 // PLAYER_D4 §2.1
            /// `radius` тени SwiftUI из CSS-размытия макета: радиус — половина размытия.
            static var shadowRadius: CGFloat { shadowBlur / 2 } // PLAYER_D4 §2.1
            static let shadowColor = RGBA(0, 0, 0, 0.32) // PLAYER_D4 §2.1
        }
    }

    /// Шапка обложки (PLAYER_D4 §2.2).
    enum CoverHeader {
        /// ⌄: рамка, левый край, значок.
        static let backFrame: CGFloat = 44 // PLAYER_D4 §2.2
        static let backEdge: CGFloat = 12 // PLAYER_D4 §2.2
        static let backIcon: CGFloat = 28 // PLAYER_D4 §2.2
        /// Цвет ⌄, ⋮, названия контекста: #f5f5f5.
        static let foreground = PlayerMetrics.text // PLAYER_D4 §2.2 (макет)
        /// Капсула контекста.
        static let contextHeight: CGFloat = 44 // PLAYER_D4 §2.2
        static let contextLeading: CGFloat = 14 // PLAYER_D4 §2.2
        static let contextTrailing: CGFloat = 8 // PLAYER_D4 §2.2
        static let contextGap: CGFloat = 10 // PLAYER_D4 §2.2
        static let contextFill = RGBA(40, 40, 40, 0.5) // PLAYER_D4 §2.2
        static let contextIcon: CGFloat = 20 // PLAYER_D4 §2.2
        static let contextFont: CGFloat = 15 // PLAYER_D4 §2.2
        /// Белый круг перемешивания.
        static let shuffleCircle: CGFloat = 30 // PLAYER_D4 §2.2
        static let shuffleIcon: CGFloat = 17 // PLAYER_D4 §2.2
        static let shuffleCircleFill = PlayerMetrics.pureWhite // PLAYER_D4 §2.2 (макет)
        static let shuffleIconColor = RGBA(17, 17, 17) // PLAYER_D4 §2.2
        /// ⋮: рамка, правый край, значок.
        static let moreFrame: CGFloat = 44 // PLAYER_D4 §2.2
        static let moreEdge: CGFloat = 12 // PLAYER_D4 §2.2
        static let moreIcon: CGFloat = 26 // PLAYER_D4 §2.2
        /// Верх шапки ниже верхней безопасной зоны.
        static let topOffset: CGFloat = 11 // PLAYER_D4 §2.2
        /// Капсула контекста не ближе к краю экрана, чем ⌄ / ⋮ (край 12 + рамка 44 = 56): кнопки не задеваются.
        /// Совпадает с `headerCapsuleSideInset`, тест это проверяет.
        static var contextSideInset: CGFloat { backEdge + backFrame } // PLAYER_D4 §3.1 (решение для §2.2)
        /// Верхнее затемнение «Большого» под шапкой: от самого верха экрана `rgba(6,14,24,.7)` → прозрачный.
        static let topScrimColor = RGBA(6, 14, 24, 0.7) // PLAYER_D4 §2.4 (макет)
        static let topScrimHeight: CGFloat = 170 // PLAYER_D4 §2.4 (макет)
    }

    /// Блок «Далее» + название + исполнитель (PLAYER_D4 §2.3).
    enum Title {
        /// Чип «Далее».
        static let chipHeight: CGFloat = 40 // PLAYER_D4 §2.3
        static let chipLeading: CGFloat = 7 // PLAYER_D4 §2.3
        static let chipTrailing: CGFloat = 16 // PLAYER_D4 §2.3
        static let chipGap: CGFloat = 10 // PLAYER_D4 §2.3
        static let chipFill = RGBA(56, 56, 56, 0.5) // PLAYER_D4 §2.3
        /// Не в разметке: радиус и насыщенность материала SwiftUI не настраиваются, берём `.ultraThinMaterial`
        /// (HANDOFF, отклонения).
        static let chipBlur: CGFloat = 24 // PLAYER_D4 §2.3
        /// Не в разметке: см. `chipBlur` (HANDOFF, отклонения).
        static let chipSaturation: Double = 1.5 // PLAYER_D4 §2.3
        /// Последние секунды трека, когда чип показывает «через N с» (`queue.preview`).
        static let previewSeconds: Double = 10 // PLAYER_D4 §2.3
        static let chipFont: CGFloat = 14 // PLAYER_D4 §2.3
        static let chipCover: CGFloat = 26 // PLAYER_D4 §2.3
        static let chipCoverRadius: CGFloat = 7 // PLAYER_D4 §2.3
        /// Зазор чип ↔ название.
        static let chipToTitle: CGFloat = 12 // PLAYER_D4 §2.3
        /// `CappedWidth`: ширина чипа не больше экрана минус это с обеих сторон суммарно.
        static let chipWidthInset: CGFloat = 48 // PLAYER_D4 §2.3
        /// Название: поля, шрифт, строка, число строк.
        static let sideInset: CGFloat = 24 // PLAYER_D4 §2.3
        static let titleFont: CGFloat = 26 // PLAYER_D4 §2.3
        static let titleLine: CGFloat = 30 // PLAYER_D4 §2.3
        static let titleMaxLines = 2 // PLAYER_D4 §2.3
        /// Исполнитель: шрифт, строка, прозрачность белого 82 %, отступ от названия.
        static let artistFont: CGFloat = 16 // PLAYER_D4 §2.3
        static let artistLine: CGFloat = 22 // PLAYER_D4 §2.3
        static let artistColor = RGBA(245, 245, 245, 0.82) // PLAYER_D4 §2.3
        /// Название, текст чипа: #f5f5f5.
        static let titleColor = PlayerMetrics.text // PLAYER_D4 §2.3 (макет)
        static let titleToArtist: CGFloat = 2 // PLAYER_D4 §2.3
        /// Тени текста: 0 1 3 .4 и 0 1 16 .5.
        static let shadow1Y: CGFloat = 1 // PLAYER_D4 §2.3
        static let shadow1Blur: CGFloat = 3 // PLAYER_D4 §2.3
        static let shadow1Alpha: Double = 0.4 // PLAYER_D4 §2.3
        static let shadow2Y: CGFloat = 1 // PLAYER_D4 §2.3
        static let shadow2Blur: CGFloat = 16 // PLAYER_D4 §2.3
        static let shadow2Alpha: Double = 0.5 // PLAYER_D4 §2.3
        /// `radius` теней SwiftUI из CSS-размытия макета: радиус — половина размытия.
        static var shadow1Radius: CGFloat { shadow1Blur / 2 } // PLAYER_D4 §2.3
        static var shadow2Radius: CGFloat { shadow2Blur / 2 } // PLAYER_D4 §2.3
        /// Зазор до полосы прогресса.
        static let toBar: CGFloat = 27 // PLAYER_D4 §2.3
    }

    /// Шапка текста (PLAYER_D4 §3.1).
    enum LyricsHeader {
        static let height: CGFloat = 52 // PLAYER_D4 §3.1
        static let leading: CGFloat = 6 // PLAYER_D4 §3.1
        static let trailing: CGFloat = 16 // PLAYER_D4 §3.1
        static let gap: CGFloat = 10 // PLAYER_D4 §3.1
        static let cover: CGFloat = 40 // PLAYER_D4 §3.1
        static let titleFont: CGFloat = 16 // PLAYER_D4 §3.1
        static let titleLine: CGFloat = 20 // PLAYER_D4 §3.1
        static let artistFont: CGFloat = 13 // PLAYER_D4 §3.1
        static let artistLine: CGFloat = 16 // PLAYER_D4 §3.1
        static let artistColor = PlayerMetrics.inactive // PLAYER_D4 §3.1
        /// Название в шапке текста: #f5f5f5.
        static let titleColor = PlayerMetrics.text // PLAYER_D4 §3.1 (макет)
        /// Капсула не ближе к краю экрана, чем это (кнопка ⋮ не задевается): одна константа на обе шапки.
        static var sideInset: CGFloat { PlayerMetrics.headerCapsuleSideInset } // PLAYER_D4 §3.1
        /// Верх капсулы ниже верхней безопасной зоны.
        static let topOffset: CGFloat = 9 // PLAYER_D4 §3.1
        /// Заливка капсулы: rgba(40,40,40,.5) поверх размытия.
        static let fill = RGBA(40, 40, 40, 0.5) // PLAYER_D4 §3.1
    }

    /// Поле с текстом (PLAYER_D4 §3.2).
    enum LyricsField {
        static let sideInset: CGFloat = 14 // PLAYER_D4 §3.2
        /// Первая строка ниже капсулы шапки.
        static let belowHeader: CGFloat = 16 // PLAYER_D4 §3.2
        /// Нижний край поля выше полосы прогресса.
        static let aboveBar: CGFloat = 29 // PLAYER_D4 §3.2
        /// Размер L: шрифт и строка, жирный, межстрочие. Шрифт берёт `LyricsSize.l` (32), тест сверяет; высота строки 38 —
        /// естественная у шрифта 32 bold, в разметке не задана (HANDOFF, отклонения).
        static let font: CGFloat = 32 // PLAYER_D4 §3.2
        /// Не в разметке: высота строки естественная у шрифта (HANDOFF, отклонения).
        static let line: CGFloat = 38 // PLAYER_D4 §3.2
        static let lineSpacing: CGFloat = 18 // PLAYER_D4 §3.2
        /// Затухание текста у нижнего края поля, когда кнопки видны: `linear-gradient(#000 calc(100% - 56px), transparent)`.
        static let bottomFade: CGFloat = 56 // PLAYER_D4 §3.2 (макет)
        /// Нижний отступ от нижней безопасной зоны при видимых кнопках. Капсула на 2 pt ниже безопасной зоны (§2.1),
        /// поэтому 29 + 159 − 2: 844 − 624 − 34 = 186.
        static var bottomInset: CGFloat { aboveBar + Bottom.stackHeight - Bottom.capsuleBelowSafeArea } // PLAYER_D4 §3.2
        /// Верхний отступ первой строки от верхней безопасной зоны (слой текста начинается у неё): 9 + 52 + 16 = 77;
        /// в макете 47 + 77 = 124.
        static var topInset: CGFloat { LyricsHeader.topOffset + LyricsHeader.height + belowHeader } // PLAYER_D4 §3.2
        /// Нижний отступ, когда кнопки спрятаны: как было до Д4 (в спеке «как сейчас»).
        static let bottomInsetChromeHidden: CGFloat = 120 // PLAYER_D4 §3.2
        /// Высота «Волнового» ползунка (`PlayerSlider`): у остальных стилей полоса 4 (`Bottom.barHeight`).
        static let waveSliderHeight: CGFloat = 34 // PLAYER_D4 §2.1 (ползунок не из спеки)
        /// Нижний отступ слоя текста от его нижнего края (у нижней безопасной зоны). Кнопки видны — блок 2.1 выше на
        /// высоту «Волнового» ползунка минус полоса 4; спрятаны — `bottomInsetChromeHidden`.
        static func layerBottomInset(chromeHidden: Bool, waveSlider: Bool, safeBottom: CGFloat) -> CGFloat { // PLAYER_D4 §3.2
            if chromeHidden { return bottomInsetChromeHidden }
            let stack = aboveBar + Bottom.stackHeight - Bottom.capsuleOverlap(safeBottom: safeBottom)
            return stack + (waveSlider ? waveSliderHeight - Bottom.barHeight : 0)
        }
    }

    /// Листы (PLAYER_D4 §4).
    enum Sheets {
        /// Радиус скругления листа эквалайзера.
        static let equalizerCornerRadius: CGFloat = 30 // PLAYER_D4 §4
        /// Высота листа «Скорость и тональность», всегда.
        static let speedHeight: CGFloat = 600 // PLAYER_D4 §4
    }

    /// Капсулы шапок (контекст на обложке, трек в тексте) не ближе к краю экрана, чем ⋮ / ⌄ (край 12 + рамка 44).
    static let headerCapsuleSideInset: CGFloat = 56 // PLAYER_D4 §3.1

    /// Предел ширины для `CappedWidth`: экран минус `inset`. Пока размер плеера не измерен (0), предела нет.
    static func widthLimit(screenWidth: CGFloat, inset: CGFloat) -> CGFloat { // PLAYER_D4 §2.3
        screenWidth > 0 ? max(0, screenWidth - inset) : .infinity
    }

    /// Наибольшая ширина капсулы шапки: экран минус 56 с каждой стороны.
    static func headerCapsuleMaxWidth(screenWidth: CGFloat) -> CGFloat { // PLAYER_D4 §3.1
        widthLimit(screenWidth: screenWidth, inset: 2 * headerCapsuleSideInset)
    }

    /// Запас под исполнителем: строка качества (4 + 20), «почему этот трек» и прочие строки сверху не считаются.
    static let belowArtistReserve: CGFloat = 24 // PLAYER_D4 §2.3

    /// Высота блока названия при двух строках: название 2 × 30 + 2 + исполнитель 22 + чип 40 + 12.
    static var titleBlockHeight: CGFloat { // PLAYER_D4 §2.3
        CGFloat(Title.titleMaxLines) * Title.titleLine + Title.titleToArtist + Title.artistLine
            + Title.chipHeight + Title.chipToTitle
    }

    /// При двух строках названия на SE первым сокращается воздух вокруг квадрата, не зона кнопок.
    static let minimumCoverSide: CGFloat = 220
    static let coverVerticalMargin: CGFloat = 18

    /// Место для обложки вида «Обычный»: между низом шапки (верх +11, высота 44) и верхом блока названия.
    /// Блок растёт вверх от полосы: низ капсулы значков стоит на нижней безопасной зоне.
    static func coverRoom(screenHeight: CGFloat, safeTop: CGFloat, safeBottom: CGFloat) -> CGFloat { // PLAYER_D4 §2
        let headerBottom = safeTop + CoverHeader.topOffset + CoverHeader.contextHeight
        let controls = Bottom.stackHeight + Bottom.coverBarExtra + Bottom.coverTransportExtra
        let bottomBlockTop = screenHeight - safeBottom - controls - Title.toBar - titleBlockHeight - belowArtistReserve
        return bottomBlockTop - headerBottom
    }
}

extension Color {
    init(_ rgba: PlayerMetrics.RGBA) {
        self.init(.sRGB, red: rgba.r / 255, green: rgba.g / 255, blue: rgba.b / 255, opacity: rgba.a)
    }
}

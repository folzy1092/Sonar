import SwiftUI

/// Журнал остаётся локальным. Переключение зоны меняет границы дней, а не даты в хранилище.
struct ListeningCalendarSheet: View {
    let log: PlayLog
    private struct Request: Equatable {
        let read: PlayLog.Read
        let selected: Date
        let days: Int
        let zone: TimeZone
    }
    @State private var selection = Date()
    @State private var days = 7
    @State private var zone: TimeZone?
    @State private var selectingZone = false
    @State private var result: (Request, ListeningCalendar.Report, ListeningDetails)?
    @State private var destination: ListeningDestination?
    @State private var saved: Request?
    @State private var error: String?
    @Environment(\.locale) private var locale
    @Environment(\.timeZone) private var deviceZone

    private var calendar: Calendar {
        var c = Calendar(identifier: .gregorian)
        c.locale = locale
        c.timeZone = zone ?? deviceZone
        return c
    }

    var body: some View {
        let cal = calendar
        let request = Request(read: log.read, selected: cal.startOfDay(for: selection), days: days, zone: cal.timeZone)
        SystemScreen(title: t("История прослушиваний"), wrapTitle: true) {
            SystemSection {
                SystemButtonRow(icon: .clock, title: t("Часовой пояс"),
                                subtitle: zone?.identifier ?? t("Время устройства") + " · " + deviceZone.identifier,
                                chevron: true) { selectingZone = true }
                RowDivider()
                SystemButtonRow(icon: .refresh, title: t("Сбросить фильтры")) {
                    selection = Date()
                    zone = nil
                    days = 7
                }
            }
            if let (original, data, period) = result, original == request {
                grid(data.month, day: request.selected, calendar: cal)
                timeline(data, day: request.selected)
                comparison(data.samples, period: period)
                if !data.returns.isEmpty { rediscoveries(data.returns, request: request) }
            } else {
                ProgressView().frame(maxWidth: .infinity, minHeight: 200)
            }
        }
        .task(id: request) {
            error = nil
            let now = Date()
            let value = await request.read.compute(from: log, priority: .userInitiated) { rows, tracks in
                let report = ListeningCalendar.report(rows, selected: request.selected, days: request.days, calendar: cal, now: now)
                return (report, ListeningDetails(report: report, rows: rows, tracks: tracks, calendar: cal, now: now))
            }
            if let (report, details) = value, let period = details, !Task.isCancelled { result = (request, report, period) }
        }
        .onChange(of: request) { destination = nil }
        .sheet(item: $destination) { target in
            if let (original, _, period) = result, original == request, log.read == request.read {
                ListeningDetailsSheet(target: target, log: log, read: request.read, period: period)
            }
        }
        .sheet(isPresented: $selectingZone) { CalendarZoneSheet(zone: $zone) }
    }

    private func label(_ date: Date, time: Bool = false, month: Bool = false) -> String {
        let style: Date.FormatStyle = time ? .dateTime.hour().minute().second()
            : month ? .dateTime.month(.wide).year() : .dateTime.day().month(.abbreviated).year()
        var local = style.locale(locale)
        local.timeZone = calendar.timeZone
        return date.formatted(local)
    }

    private func grid(_ month: [Date: Int], day: Date, calendar: Calendar) -> some View {
        let dates = month.keys.sorted()
        let first = calendar.firstWeekday
        let padding = (calendar.component(.weekday, from: dates.first ?? day) - first + 7) % 7
        let today = calendar.startOfDay(for: Date())
        let next = calendar.date(byAdding: .month, value: 1, to: dates.first ?? day) ?? day
        let high = max(month.values.max() ?? 0, 1)
        return VStack(spacing: 8) {
            HStack {
                CircleButton(icon: .chevronRight, size: 44, iconSize: 18, label: t("Предыдущий месяц")) {
                    selection = calendar.date(byAdding: .month, value: -1, to: day) ?? day
                }.rotationEffect(.degrees(180))
                Text(label(day, month: true)).sonarFont(.sub, weight: .semibold).frame(maxWidth: .infinity)
                CircleButton(icon: .chevronRight, size: 44, iconSize: 18, label: t("Следующий месяц")) {
                    selection = min(today, calendar.date(byAdding: .month, value: 1, to: day) ?? today)
                }.disabled(next > today)
            }
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 2), count: 7), spacing: 3) {
                ForEach(0..<7, id: \.self) { i in
                    Text(calendar.shortStandaloneWeekdaySymbols[(first - 1 + i) % 7])
                        .sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                }
                ForEach(0..<padding, id: \.self) { _ in Color.clear.frame(height: 1) }
                ForEach(dates, id: \.self) { date in
                    let value = month[date] ?? 0
                    Button {
                        selection = date
                    } label: {
                        VStack(spacing: 4) {
                            Text(String(calendar.component(.day, from: date))).sonarFont(.small, weight: .medium)
                            Capsule().frame(width: 5 + 20 * CGFloat(value) / CGFloat(high), height: 3)
                                .opacity(value > 0 ? 1 : 0)
                        }
                        .foregroundStyle(date == day ? Theme.background : Theme.text)
                        .frame(maxWidth: .infinity, minHeight: 44)
                        .background(date == day ? Theme.text : Theme.raised, in: RoundedRectangle(cornerRadius: 12))
                    }
                    .buttonStyle(PressableStyle()).disabled(date > today)
                    .opacity(date > today ? 0.4 : 1)
                    .accessibilityLabel(label(date))
                    .accessibilityValue(value > 0 ? TrackRow.time(value) : t("За этот день нет прослушиваний"))
                    .accessibilityAddTraits(date == day ? .isSelected : [])
                }
            }
        }
        .foregroundStyle(Theme.text)
    }

    @ViewBuilder private func timeline(_ report: ListeningCalendar.Report, day: Date) -> some View {
        let total = report.month[day] ?? 0
        VStack(alignment: .leading, spacing: 8) {
            Text(label(day) + " · " + TrackRow.time(total)).sonarFont(.h2).foregroundStyle(Theme.text)
            Text(t(report.sessions.isEmpty ? "За этот день нет прослушиваний" : "Новая сессия начинается после паузы от 30 минут."))
                .sonarFont(.small).foregroundStyle(Theme.textSecondary)
        }
        LazyVStack(alignment: .leading, spacing: 14) {
            ForEach(report.sessions.indices, id: \.self) { index in
                let session = report.sessions[index]
                Text(t("Сессия") + " \(index + 1) · " + TrackRow.time(session.ms))
                    .sonarFont(.sub, weight: .semibold).foregroundStyle(Theme.text)
                ForEach(session.events.indices, id: \.self) { j in
                    let event = session.events[j]
                    let track = log.tracks[event.ref]
                    Button { destination = .edit(event.index) } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(label(event.start, time: true) + " – " + label(event.end, time: true))
                                    .sonarFont(.meta, mono: true).foregroundStyle(Theme.textSecondary)
                                Text(verbatim: [track?.title ?? t("Трек не найден"), track?.artist].compactMap { $0 }.joined(separator: " · "))
                                    .sonarFont(.body, weight: .medium).foregroundStyle(Theme.text)
                                if event.estimated {
                                    Text(t("Время указано примерно")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                                } else if event.overlap > 0 {
                                    Text(t("Треки звучали одновременно") + " · " + TrackRow.time(event.overlap))
                                        .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                                }
                                if event.excluded {
                                    Text(t("Исключено из рекомендаций")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                                }
                                if event.corrected {
                                    Text(t("Исправлено на этом устройстве")).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                                }
                            }
                            Spacer(minLength: 8)
                            SonarIcon(.edit, size: 18).foregroundStyle(Theme.textSecondary)
                                .accessibilityLabel(t("Изменить прослушивание"))
                        }.frame(minHeight: 44).contentShape(Rectangle())
                    }.buttonStyle(PressableStyle()).accessibilityElement(children: .combine)
                    .accessibilityHint(t("Изменить прослушивание"))
                }
            }
        }
    }

    @ViewBuilder private func comparison(_ samples: [ListeningCalendar.Sample], period: ListeningDetails) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(t("Сравнение периодов")).sonarFont(.h2).foregroundStyle(Theme.text)
            SystemSegments(options: [SystemSegments<Int>.Option(id: 7, title: t("7 дней")),
                                     .init(id: 30, title: t("30 дней")), .init(id: 90, title: t("90 дней"))], selection: $days)
            Text(t("Первое прослушивание определено по истории на этом устройстве."))
                .sonarFont(.small).foregroundStyle(Theme.textSecondary)
        }
        if !period.entries.isEmpty {
            SystemSection(title: label(period.first) + " – " + label(period.last)) {
                SystemButtonRow(title: t("Ретроспектива"),
                                subtitle: period.top.map { t("Чаще всего звучал") + " · " + $0.entry.title },
                                chevron: true) { destination = .recap }
                RowDivider()
                let artistNames = period.artists.prefix(2).map(\.name).joined(separator: " · ")
                let rest = period.artists.count > 2 ? " · +\(period.artists.count - 2)" : ""
                SystemButtonRow(title: t("Музыкальные связи"),
                                subtitle: artistNames.isEmpty ? t("Нет данных о совместных треках") : artistNames + rest,
                                enabled: !artistNames.isEmpty, chevron: !artistNames.isEmpty) { destination = .artists }
                RowDivider()
                SystemButtonRow(title: t("Экспорт истории"), chevron: true) { destination = .export }
            }
        }
        ForEach(samples, id: \.first) { sample in
            SystemSection(title: label(sample.first) + " – " + label(sample.last)) {
                if let percent = sample.diversity {
                    SystemRow(title: t("Прослушивания"), value: String(sample.plays))
                    SystemRow(title: t("Новые артисты"), value: String(sample.newArtists))
                    SystemRow(title: t("Повторы"), value: String(sample.repeats))
                    SystemRow(title: t("Доля уникальных треков"), value: "\(percent)%")
                } else {
                    SystemRow(title: t("За этот период нет прослушиваний"))
                }
            }
        }
    }

    private func rediscoveries(_ rows: [ListeningCalendar.Return], request: Request) -> some View {
        let songs = rows.compactMap { log.tracks[$0.ref] }
        let store = PlaylistStore.shared
        let reason: String? = {
            if saved == request { return t("Личный плейлист создан") }
            if songs.count != rows.count { return t("Трек не найден") }
            if !SonarDeep.canCreatePlaylist(count: store.playlists.count, SonarDeep.mine(), quotas: SonarDeep.myQuotasOn) {
                return t("Без Sonar Deep до {n} своих плейлистов", ["n": String(SonarDeep.freePlaylists)])
            }
            if SonarDeep.myQuotasOn && songs.count > PlaylistCompare.freeRows {
                return t("В новый плейлист помещается до {n} треков", ["n": String(PlaylistCompare.freeRows)])
            }
            return nil
        }()
        return VStack(alignment: .leading, spacing: 12) {
            Text(t("Возвращения")).sonarFont(.h2).foregroundStyle(Theme.text)
            Text(t("Треки, которые ты снова слушаешь после перерыва от 30 дней."))
                .sonarFont(.small).foregroundStyle(Theme.textSecondary)
            SystemSection(footer: reason ?? error) {
                SystemButtonRow(icon: .plus, title: t("Создать личный плейлист"), enabled: reason == nil) {
                    guard saved != request, log.read == request.read, reason == nil else { return }
                    let title = PlaylistCopy.freeName(t("Возвращения"), taken: store.playlists.map(\.name))
                    if store.createPrivate(name: title, tracks: songs, canCommit: { log.read == request.read }) != nil {
                        saved = request
                        error = nil
                    } else { error = t("Не удалось сохранить плейлист") }
                }
            }
            LazyVStack(alignment: .leading, spacing: 12) {
                ForEach(rows, id: \.ref) { item in
                    let song = log.tracks[item.ref]
                    VStack(alignment: .leading, spacing: 4) {
                        Text(verbatim: [song?.title ?? t("Трек не найден"), song?.artist].compactMap { $0 }.joined(separator: " · "))
                            .sonarFont(.body, weight: .medium).foregroundStyle(Theme.text)
                        Text(label(item.previous) + " → " + label(item.day)).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                    }
                }
            }
        }
    }
}

private struct CalendarZoneSheet: View {
    @Binding var zone: TimeZone?
    @State private var query = ""
    @Environment(\.dismiss) private var dismiss
    var body: some View {
        let matches = TimeZone.knownTimeZoneIdentifiers.filter { query.isEmpty || $0.localizedCaseInsensitiveContains(query) }
        SystemScreen(title: t("Часовой пояс"), wrapTitle: true) {
            HStack {
                SonarIcon(.search, size: 20)
                TextField(t("Часовой пояс"), text: $query)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
            }
            .padding(14).foregroundStyle(Theme.text).background(Theme.raised, in: Capsule())
            SystemSection {
                SystemButtonRow(icon: .clock, title: t("Время устройства")) { zone = nil; dismiss() }
            }
            LazyVStack {
                if matches.isEmpty { Text(t("Ничего не нашлось")).foregroundStyle(Theme.textSecondary) }
                ForEach(matches, id: \.self) { id in
                    SystemButtonRow(icon: zone?.identifier == id ? .check : nil, title: id) {
                        zone = TimeZone(identifier: id)
                        dismiss()
                    }
                }
            }
        }
    }
}

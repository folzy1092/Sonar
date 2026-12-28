import { describe, expect, it } from 'vitest'
import fixture from './update-changes.fixture.json'
import history from './update-history.fixture.json'
import {
  agoText,
  cleanChange,
  displayGroups,
  entryGroups,
  compareVersions,
  humanUpdateError,
  needsNewDecision,
  updateErrorCode,
  isBeta,
  isMandatory,
  stripBuild,
  mergeChanges,
  mergeReleases,
  noteLines,
  parseChangelog,
  parseServerHistory,
  pendingEntries,
  releaseChanges,
  releaseNotes,
  sectionKind,
  sizeText,
  whatsNew,
} from './update-core'

describe('compareVersions', () => {
  it('сравнивает Г.О.Ф по частям', () => {
    expect(compareVersions('0.1.0', '0.1.0')).toBe(0)
    expect(compareVersions('0.1.1', '0.1.0')).toBeGreaterThan(0)
    expect(compareVersions('0.2.0', '0.10.0')).toBeLessThan(0)
    expect(compareVersions('v1.0', '0.9.9')).toBeGreaterThan(0)
    expect(compareVersions('1.0', '1.0.0')).toBe(0)
  })
  it('номер сборки после «+» не мешает: 0.5.0+12 — это 0.5.0', () => {
    expect(compareVersions('0.5.0+12', '0.5.0')).toBe(0)
    expect(compareVersions('0.5.0+12', '0.5.0+9')).toBe(0)
    expect(compareVersions('0.5.1+1', '0.5.0+99')).toBeGreaterThan(0)
    expect(compareVersions('0.5.0+99', '0.5.1')).toBeLessThan(0)
    expect(stripBuild('0.5.0+12')).toBe('0.5.0')
    expect(stripBuild('0.5.0')).toBe('0.5.0')
  })
  it('«+N» — не бета, а «-beta+N» — бета', () => {
    expect(isBeta('0.5.0+12')).toBe(false)
    expect(isBeta('0.5.0-beta.1+12')).toBe(true)
  })
  it('обязательное обновление и заметки находят версию с «+N» по X.Y.Z', () => {
    expect(isMandatory('0.5.0', { minimum_version: '0.5.1' })).toBe(true)
    expect(isMandatory('0.5.1', { minimum_version: '0.5.1' })).toBe(false)
    const log = parseChangelog([{ version: '0.5.0', changes: ['Из changelog'] }])
    expect(whatsNew(log, '0.4.0', '0.5.0+12', ['Из сборки']).flatMap((g) => g.items)).toEqual(['Из changelog'])
  })
})

describe('обновление той же версии с другой сборкой', () => {
  const log = parseChangelog([{ version: '0.5.0', changes: ['Из changelog'] }])
  const items = (current: string, notes?: string[]) => whatsNew(log, current, '0.5.0+15', notes).flatMap((g) => g.items)
  it('«0.5.0» → «0.5.0+15»: заметки сервера, а не пусто', () => {
    expect(items('0.5.0', ['Из сборки'])).toEqual(['Из сборки'])
  })
  it('без заметок сервера — пусто', () => {
    expect(items('0.5.0')).toEqual([])
    expect(items('0.5.0', [])).toEqual([])
  })
  it('«0.5.0+12» → «0.5.0+15»: то же', () => {
    expect(items('0.5.0+12', ['Из сборки'])).toEqual(['Из сборки'])
    expect(items('0.5.0+12')).toEqual([])
  })
  it('старый случай «0.4.0» → «0.5.0+12» не сломан', () => {
    expect(whatsNew(log, '0.4.0', '0.5.0+12', ['Из сборки']).flatMap((g) => g.items)).toEqual(['Из changelog'])
  })
})

describe('parseChangelog', () => {
  it('берёт Windows и общие записи, новые сверху', () => {
    const list = parseChangelog([
      { version: '0.1.0', date: '2026-11-15', changes: ['Первая версия'] },
      { version: '0.2.0', date: '2026-12-01', platform: 'ios', changes: ['iOS'] },
      { version: '0.1.1', date: '2026-11-20', platform: 'windows', changes: ['Фикс', ''] },
      { nope: true },
      null,
    ])
    expect(list.map((e) => e.version)).toEqual(['0.1.1', '0.1.0'])
    expect(list[0].changes).toEqual(['Фикс'])
  })
  it('возвращает выпуски, в которых есть только раздел «Удалено»', () => {
    const [entry] = parseChangelog([
      { version: '1.2.0', platform: 'windows', removed: ['Старая кнопка', null, ''] },
    ])
    expect(entry.changes).toEqual(['Старая кнопка'])
    expect(whatsNew([entry], '1.1.1', '1.2.0')).toEqual([{ kind: 'removed', items: ['Старая кнопка'] }])
  })
  it('не массив — пусто', () => {
    expect(parseChangelog({})).toEqual([])
  })
})

describe('noteLines', () => {
  it('режет маркеры списка и пустые строки', () => {
    expect(noteLines('- Раз\n\n• Два\r\n3) Три\nЧетыре')).toEqual(['Раз', 'Два', 'Три'])
    expect(noteLines('Раз\nСтавится через ESign\nДва')).toEqual(['Раз', 'Два'])
    expect(noteLines(undefined)).toEqual([])
  })
})

describe('agoText и sizeText', () => {
  it('пишет по-человечески', () => {
    const now = 10 * 86_400_000
    expect(agoText(now - 10_000, now)).toBe('только что')
    expect(agoText(now - 5 * 60_000, now)).toBe('5 мин назад')
    expect(agoText(now - 3 * 3_600_000, now)).toBe('3 ч назад')
    expect(agoText(now - 2 * 86_400_000, now)).toBe('2 дн назад')
    expect(sizeText(1_048_576 * 1.5, 1_048_576 * 18)).toBe('1.5 из 18.0 МБ')
    expect(sizeText(0, null)).toBe('0.0 МБ')
  })
})

describe('бета и ожидающие записи', () => {
  it('узнаёт бета-сборки', () => {
    expect(isBeta('0.2.0-beta.1')).toBe(true)
    expect(isBeta('0.2.0-rc1')).toBe(true)
    expect(isBeta('0.1.25')).toBe(false)
  })
  it('берёт записи между установленной и найденной версией', () => {
    const log = parseChangelog([
      { version: '0.3.0', changes: ['c'] },
      { version: '0.2.0', changes: ['b'] },
      { version: '0.1.1', changes: ['a'] },
    ])
    expect(pendingEntries(log, '0.1.1', '0.2.5').map((e) => e.version)).toEqual(['0.2.0'])
    expect(pendingEntries(log, '0.1.0', '0.3.0').map((e) => e.version)).toEqual(['0.3.0', '0.2.0', '0.1.1'])
  })
})

describe('история версий из релизов', () => {
  it('на Mac показывает общие записи и macos, не подмешивает сборки Windows', () => {
    const log = parseChangelog([
      { version: '1.2.1', platform: 'windows', changes: ['Windows'] },
      { version: '1.2.0', platform: 'macos', changes: ['Mac'] },
      { version: '1.1.1', changes: ['Оба клиента'] },
    ], 'macos')
    const merged = mergeReleases(log, [
      { tag_name: 'windows-v1.2.3+7', body: '- Задачи Windows' },
      { tag_name: 'macos-v1.2.2+4', body: '- Меню в Dock' },
    ], 'macos')
    expect(merged.map((entry) => entry.version)).toEqual(['1.2.2', '1.2.0', '1.1.1'])
    expect(parseServerHistory({ items: [{ version: '1.2.2+4', notes: '- Меню в Dock' }] }, 'macos')?.[0].platform).toBe('macos')
  })

  it('добавляет авто-патчи, changelog главнее, служебный релиз мимо', () => {
    const log = parseChangelog([{ version: '0.1.1', title: 'Плавнее', changes: ['a'] }])
    const all = mergeReleases(log, [
      { tag_name: 'windows-v0.1.55', published_at: '2026-11-16T20:00:00Z', body: '- windows: эквалайзер\n- вкладки' },
      { tag_name: 'windows-v0.1.1', body: '- дубль' },
      { tag_name: 'windows-latest', body: 'служебный' },
      { tag_name: 'windows-v0.1.42', published_at: '2026-11-16T10:00:00Z', body: '' },
    ])
    expect(all.map((e) => e.version)).toEqual(['0.1.55', '0.1.42', '0.1.1'])
    expect(all[0].changes).toEqual(['windows: эквалайзер', 'вкладки'])
    expect(all[0].date).toBe('2026-11-16')
    expect(all[2].title).toBe('Плавнее')
  })

  it('теги CI с номером сборки: версия без «+N», сборки одной версии — одна запись, changelog главнее', () => {
    const log = parseChangelog([{ version: '0.5.0', title: 'Каналы', changes: ['a'] }])
    const all = mergeReleases(log, [
      { tag_name: 'windows-v0.5.1+14', body: '- fix: вторая' },
      { tag_name: 'windows-v0.5.1+13', body: '- fix: первая' },
      { tag_name: 'windows-v0.5.0+12', body: '- дубль' },
    ])
    expect(all.map((e) => e.version)).toEqual(['0.5.1', '0.5.0'])
    expect(all[0].changes).toEqual(['Вторая'])
    expect(all[1].title).toBe('Каналы')
  })
})

describe('пункты для людей', () => {
  it('служебные коммиты мимо, тип коммита снят, первая буква заглавная', () => {
    expect(cleanChange('updates: iOS — объявлена сборка 0.1.0 (655) [skip ci]')).toBeNull()
    expect(cleanChange('docs: сведение отмечено [skip ci]')).toBeNull()
    expect(cleanChange('Merge remote-tracking branch origin/main')).toBeNull()
    expect(cleanChange('chore(deps): обновить зависимости')).toBeNull()
    expect(cleanChange('feat: «Сведение» в составе Sonar Deep — ПК, iPhone, сайт')).toBe('«Сведение» в составе Sonar Deep — ПК, iPhone, сайт')
    expect(cleanChange('fix(ios): сведение анализирует HLS')).toBe('Сведение анализирует HLS')
    expect(cleanChange('feat!: новый плеер')).toBe('Новый плеер')
    expect(cleanChange('feat: ')).toBeNull()
    expect(cleanChange('Плавнее переходы')).toBe('Плавнее переходы')
  })

  it('заметки релиза как на скрине владельца', () => {
    const body = '- feat: «Сведение» в составе Sonar Deep — ПК, iPhone, сайт\n- updates: iOS — объявлена сборка 0.1.0 (655) [skip ci]'
    expect(releaseNotes(body)).toEqual(['«Сведение» в составе Sonar Deep — ПК, iPhone, сайт'])
  })
})

describe('обязательное обновление', () => {
  it('ниже minimum_version — обязательно; нет поля или мусор — нет', () => {
    expect(isMandatory('0.2.9', { minimum_version: '0.3.0' })).toBe(true)
    expect(isMandatory('0.3.0', { minimum_version: '0.3.0' })).toBe(false)
    expect(isMandatory('0.3.12', { minimum_version: '0.3.2' })).toBe(false)
    expect(isMandatory('0.1.0', {})).toBe(false)
    expect(isMandatory('0.1.0', { minimum_version: 'abc' })).toBe(false)
    expect(isMandatory('0.1.0', null)).toBe(false)
  })
})

describe('«Что нового» накопительно (общий пример с iPhone — update-changes.fixture.json)', () => {
  for (const c of fixture.cases) {
    it(c.name, () => {
      expect(mergeChanges(fixture.entries, c.installed, c.target)).toEqual(c.expect)
    })
  }

  it('названия разделов сводятся к четырём, незнакомое — «Изменено»', () => {
    for (const [kind, names] of Object.entries(fixture.sectionNames)) {
      for (const n of names) expect(sectionKind(n), n).toBe(kind)
    }
  })

  it('тип коммита задаёт раздел авто-патча', () => {
    const body = ['- feat: эквалайзер', '- fix(ios): сведение', '- perf: быстрее', '- docs: служебное [skip ci]', '- вкладки'].join('\n')
    expect(releaseChanges(body)).toEqual([
      { kind: 'added', text: 'Эквалайзер' },
      { kind: 'fixed', text: 'Сведение' },
      { kind: 'changed', text: 'Быстрее' },
      { kind: 'changed', text: 'вкладки' },
    ])
    const all = mergeReleases([], [{ tag_name: 'windows-v0.1.9', body }])
    expect(mergeChanges([{ version: '0.1.9', sections: all[0].sections ?? [] }], '0.1.0', '0.1.9')).toEqual([
      { kind: 'added', items: ['Эквалайзер'] },
      { kind: 'changed', items: ['Быстрее', 'вкладки'] },
      { kind: 'fixed', items: ['Сведение'] },
    ])
  })

  it('refactor, tests, style — служебные; «iPhone …» не превращается в «IPhone …»', () => {
    expect(cleanChange('refactor(pc): чистка')).toBeNull()
    expect(cleanChange('tests: тест')).toBeNull()
    expect(cleanChange('style: пробелы')).toBeNull()
    expect(cleanChange('feat: iPhone — новый экран')).toBe('iPhone — новый экран')
  })

  it('changelog.json: `new` и `fixed` идут в свои разделы, плоский `changes` — в «Изменено»', () => {
    const log = parseChangelog([
      { version: '0.5.0', new: ['Раз'], changes: ['Два'], fixed: ['Три'] },
      { version: '0.4.0', changes: ['Четыре'] },
    ])
    expect(log[0].changes).toEqual(['Раз', 'Два', 'Три'])
    expect(whatsNew(log, '0.3.0', '0.5.0')).toEqual([
      { kind: 'added', items: ['Раз'] },
      { kind: 'changed', items: ['Два', 'Четыре'] },
      { kind: 'fixed', items: ['Три'] },
    ])
  })

  it('у найденной версии нет записи в истории — берутся её заметки; записей нет совсем — пусто', () => {
    const log = parseChangelog([{ version: '0.4.0', changes: ['Старое'] }])
    expect(whatsNew(log, '0.3.0', '0.4.2', ['Новая правка'])).toEqual([{ kind: 'changed', items: ['Новая правка', 'Старое'] }])
    expect(whatsNew(log, '0.4.0', '0.4.2')).toEqual([])
    expect(whatsNew([], '0.4.0', '0.4.2')).toEqual([])
  })
})

describe('история с сервера (общий пример с iPhone — update-history.fixture.json)', () => {
  it('технические идентификаторы сборок защищены от форматирования в истории', () => {
    const notes = { sections: { fixed: ['Исправлено'] } }
    const log = parseServerHistory({ items: [
      { version: '1.1.0+423', build: 423, published_at: 300, ...notes },
      { version: '1.1.0+422', published_at: 200, ...notes },
      { version: '1.0.418', published_at: 100, ...notes },
    ] }) ?? []
    expect(log.map((e) => e.version)).toEqual(['1.1.0+423', '1.1.0+422', '1.0.418'])
    expect(log.map((e) => stripBuild(e.version))).toEqual(['1.1.0', '1.1.0', '1.0.418'])
  })

  it('ответ сервера → записи, новые сверху, разделы сервера идут как есть', () => {
    const log = parseServerHistory(history.response) ?? []
    const sectionItems = (e: (typeof log)[number], name: string) => e.sections?.find((s) => s.name === name)?.items ?? []
    expect(
      log.map((e) => ({
        version: e.version,
        date: e.date,
        added: sectionItems(e, 'added'),
        changed: sectionItems(e, 'changed'),
        fixed: sectionItems(e, 'fixed'),
      })),
    ).toEqual(history.expect.map(({ build: _build, ...rest }) => rest))
  })

  it('«Что нового» из ответа сервера: три раздела, повторы убраны', () => {
    const log = parseServerHistory(history.response) ?? []
    expect(whatsNew(log, '0.3.0', '0.4.2')).toEqual([
      { kind: 'added', items: ['Друзья', 'Чарты'] },
      { kind: 'changed', items: ['Вкладки', 'Плеер'] },
      { kind: 'fixed', items: ['Крэш'] },
    ])
    expect(whatsNew(log, '0.4.1', '0.4.2')).toEqual([
      { kind: 'added', items: ['Друзья'] },
      { kind: 'fixed', items: ['Крэш'] },
    ])
  })

  it('нет разделов — раздел по типу коммита из заметок, как у релиза GitHub', () => {
    const log = parseServerHistory({ items: [{ version: '0.5.0', published_at: 0, notes: ['- feat: эквалайзер', '- fix: сведение', '- вкладки'].join('\n') }] }) ?? []
    expect(whatsNew(log, '0.4.0', '0.5.0')).toEqual([
      { kind: 'added', items: ['Эквалайзер'] },
      { kind: 'changed', items: ['вкладки'] },
      { kind: 'fixed', items: ['Сведение'] },
    ])
  })

  it('«Удалено»: sections.removed читается, названия раздела узнаются, на экране порядок Добавлено, Исправлено, Изменено, Удалено', () => {
    for (const n of ['Удалено', 'Удалены', 'Убрано', 'Убраны', 'Removed', 'Remove', 'Removals', 'Deleted']) expect(sectionKind(n), n).toBe('removed')
    const log =
      parseServerHistory({
        items: [{ version: '0.5.0', published_at: 0, sections: { added: ['Раз'], changed: ['Два'], fixed: ['Три'], removed: ['Четыре'] } }],
      }) ?? []
    expect(log[0].sections?.find((s) => s.name === 'removed')?.items).toEqual(['Четыре'])
    const merged = whatsNew(log, '0.4.0', '0.5.0')
    expect(merged.map((g) => g.kind)).toEqual(['added', 'changed', 'fixed', 'removed'])
    expect(displayGroups(merged).map((g) => g.kind)).toEqual(['added', 'fixed', 'changed', 'removed'])
    expect(entryGroups(log[0]).map((g) => g.kind)).toEqual(['added', 'fixed', 'changed', 'removed'])
    expect(displayGroups([{ kind: 'removed', items: ['x'] }])).toEqual([{ kind: 'removed', items: ['x'] }])
  })

  it('notes с заголовками разделов от сервера: пункты идут в свой раздел, «Удалено:» и «Убраны:» — removed', () => {
    const notes = 'Добавлено:\n- Эквалайзер\n- feat: Вкладки\n\nИсправлено:\n- Сведение\n\nУдалено:\n- Старый экран\n\nУбраны\n- Заглушка'
    expect(noteLines(notes)).toEqual(['Эквалайзер', 'feat: Вкладки', 'Сведение', 'Старый экран', 'Заглушка'])
    expect(releaseChanges(notes)).toEqual([
      { kind: 'added', text: 'Эквалайзер' },
      { kind: 'added', text: 'Вкладки' },
      { kind: 'fixed', text: 'Сведение' },
      { kind: 'removed', text: 'Старый экран' },
      { kind: 'removed', text: 'Заглушка' },
    ])
    const log = parseServerHistory({ items: [{ version: '0.5.0', published_at: 0, notes }] }) ?? []
    expect(whatsNew(log, '0.4.0', '0.5.0')).toEqual([
      { kind: 'added', items: ['Эквалайзер', 'Вкладки'] },
      { kind: 'fixed', items: ['Сведение'] },
      { kind: 'removed', items: ['Старый экран', 'Заглушка'] },
    ])
  })

  it('заголовок раздела без списка и без двоеточия; без заголовков — по типу коммита, как раньше', () => {
    expect(releaseChanges('Removed\nСтарый экран')).toEqual([{ kind: 'removed', text: 'Старый экран' }])
    expect(releaseChanges('Sonar 0.4.0 для Windows.\n\n- fix: a\n- б')).toEqual([
      { kind: 'fixed', text: 'A' },
      { kind: 'changed', text: 'б' },
    ])
  })

  it('notes без разделов: вступление и инструкция выкинуты, берутся только пункты списка', () => {
    const notes = 'Sonar 0.4.0 (1197) для Windows. Ставится через установщик.\n\n- fix(pc): a\n- feat: b\n- docs: c'
    const log = parseServerHistory({ items: [{ version: '0.4.0', published_at: 0, notes }] }) ?? []
    const items = (name: string) => log[0].sections?.find((s) => s.name === name)?.items
    expect(items('fixed')).toEqual(['A'])
    expect(items('added')).toEqual(['B'])
    expect(items('changed')).toEqual([])
    expect(log[0].changes.length).toBe(2)
  })

  it('мусор и пустой ответ — null: дальше идёт запасной путь через GitHub', () => {
    for (const bad of history.unusable) expect(parseServerHistory(bad), JSON.stringify(bad)).toBeNull()
  })
})

describe('ошибки обновления по кодам из Rust', () => {
  const MISMATCH = 'update:mismatch: Update signature verification failed'
  const EXPIRED = 'update:expired: Update signature has expired'
  const REPLACED = 'update:replaced: Update decision was cancelled or replaced'
  const NETWORK = 'update:network: Update network request failed'

  it('код читается только из начала текста', () => {
    expect(updateErrorCode(MISMATCH)).toBe('mismatch')
    expect(updateErrorCode(new Error(EXPIRED))).toBe('expired')
    expect(updateErrorCode('update:unknown: x')).toBeNull()
    expect(updateErrorCode('Update signature verification failed')).toBeNull()
    expect(updateErrorCode(`что-то ${MISMATCH}`)).toBeNull()
  })

  it('«подпись не сошлась» — только при коде mismatch', () => {
    expect(humanUpdateError(MISMATCH)).toBe('Подпись обновления не сошлась — файл не установлен')
    expect(humanUpdateError(EXPIRED)).not.toContain('Подпись')
    expect(humanUpdateError(REPLACED)).toBe('Обновление отменено или заменено — проверь ещё раз')
    expect(humanUpdateError('update:scope: Update scope changed; check again')).toBe('Обновление отменено или заменено — проверь ещё раз')
    expect(humanUpdateError(NETWORK)).toBe('Нет связи с сервером обновлений')
    // слово «signature» без кода больше не означает ошибку подписи
    expect(humanUpdateError('Update signature has expired')).not.toContain('Подпись')
  })

  it('прежние тексты без кода понимаются как раньше', () => {
    expect(humanUpdateError('operation timed out')).toBe('Сервер обновлений не ответил')
    expect(humanUpdateError('error sending request')).toBe('Нет связи с сервером обновлений')
    expect(humanUpdateError('Update feed not found')).toBe('Релиз ещё не опубликован')
    expect(humanUpdateError('')).toBe('Не удалось проверить обновления')
  })

  it('новая проверка нужна при просрочке и замене, не при подписи и сети', () => {
    expect(needsNewDecision(EXPIRED)).toBe(true)
    expect(needsNewDecision(REPLACED)).toBe(true)
    expect(needsNewDecision('update:not_ready: Update is no longer ready; check again')).toBe(true)
    expect(needsNewDecision(MISMATCH)).toBe(false)
    expect(needsNewDecision(NETWORK)).toBe(false)
    expect(needsNewDecision('Update revision is stale')).toBe(true)
  })
})

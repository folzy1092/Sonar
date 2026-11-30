// Роутер 404: `/@username` → публичный профиль с сервера, остальное — обычная 404.
import { API_URL } from '../config'
import { href, splitLang, LANGS, type Lang } from '../i18n'
import { liveKey, readProfile, type ProfileResult } from '../lib/profile'
import { parseMissingRoute, restorePath } from '../lib/route'
import { renderProfile, updateLive } from './profile-view'

interface Strings {
  readonly profileTitle: string
  readonly loading: string
  readonly errorTitle: string
  readonly errorLead: string
  readonly noUserTitle: string
  readonly noUserLead: string
}

const TIMEOUT_MS = 8_000
/** Как часто тихо спрашивать, что играет (сервер кэширует профиль на минуту — чаще незачем). */
const REFRESH_MS = 60_000

export function initNotFound(root: HTMLElement): void {
  const lang = document.documentElement.lang as Lang
  const back = restorePath(new URLSearchParams(location.search).get('from'), lang)
  if (back) history.replaceState(null, '', back)

  const route = parseMissingRoute(splitLang(location.pathname).rest)
  if (route.kind !== 'profile') return

  const strings = JSON.parse(root.querySelector('[data-nf-strings]')?.textContent ?? '{}') as Strings
  show(root, 'wait')
  setText(root, '[data-nf-handle]', `@${route.username}`)
  if (strings.profileTitle) document.title = `${strings.profileTitle.replace('{name}', route.username)} — Sonar`

  // флаг языка ведёт на этот же профиль на другом языке
  for (const l of LANGS) {
    document.querySelectorAll<HTMLAnchorElement>(`[data-lang-link="${l}"]`).forEach((a) => {
      a.href = href(l, `/@${route.username}`)
    })
  }

  // без сервера остаётся заглушка из разметки
  if (!API_URL) return
  setText(root, '[data-nf-name]', strings.loading)
  setText(root, '[data-nf-lead]', '')
  const api = API_URL
  void loadProfile(api, route.username).then((result) => {
    const shown = render(root, strings, lang, result, route.username)
    if (shown !== null) keepLive(root, lang, api, route.username, shown)
  })
}

/** Страница открыта — «Сейчас слушает» идёт за плеером: раз в минуту (только на видимой вкладке) спрашиваем профиль
 *  и меняем карточку трека и фон шапки, если трек сменился (остальная страница не трогается — без мигания). Сбой — молча ждём следующего раза. */
function keepLive(root: HTMLElement, lang: Lang, api: string, username: string, first: string): void {
  let key = first
  setInterval(() => {
    if (document.visibilityState !== 'visible') return
    void loadProfile(api, username).then((result) => {
      const host = root.querySelector<HTMLElement>('[data-pf]')
      if (result.kind !== 'found' || !host || liveKey(result.profile) === key) return
      key = liveKey(result.profile)
      updateLive(host, lang, result.profile)
    })
  }, REFRESH_MS)
}

async function loadProfile(api: string, username: string): Promise<ProfileResult> {
  try {
    const res = await fetch(`${api}/public/users/${encodeURIComponent(username)}`, {
      signal: AbortSignal.timeout(TIMEOUT_MS),
      // позиция трека считается от часов сервера в ответе: ответ из кэша браузера дал бы отставшую полоску
      cache: 'no-store',
      headers: { Accept: 'application/json' },
    })
    const body: unknown = res.status === 200 ? await res.json() : null
    return readProfile(res.status, body, username)
  } catch {
    return { kind: 'error' }
  }
}

/** Показать ответ сервера; профиль нарисован — ключ того, что играет (`liveKey`), иначе null. */
function render(root: HTMLElement, strings: Strings, lang: Lang, result: ProfileResult, username: string): string | null {
  if (result.kind === 'missing') {
    // адрес похож на профиль, а слушателя нет — говорим именно это, а не «тут тишина»
    show(root, 'missing')
    setText(root, '[data-nf-title]', strings.noUserTitle)
    setText(root, '[data-nf-why]', strings.noUserLead.replace('{name}', username))
    document.title = `${strings.noUserTitle} — Sonar`
    return null
  }
  if (result.kind === 'error') {
    setText(root, '[data-nf-name]', strings.errorTitle)
    setText(root, '[data-nf-lead]', strings.errorLead)
    return null
  }
  const p = result.profile
  document.title = `${p.displayName} (@${p.username}) — Sonar`
  const host = root.querySelector<HTMLElement>('[data-pf]')
  if (!host) return null
  renderProfile(host, lang, p)
  show(root, 'profile')
  return liveKey(p)
}

type View = 'missing' | 'wait' | 'profile'

function show(root: HTMLElement, view: View): void {
  root.dataset.state = view
  root.querySelectorAll<HTMLElement>('[data-nf-missing]').forEach((el) => (el.hidden = view !== 'missing'))
  root.querySelectorAll<HTMLElement>('[data-nf-wait]').forEach((el) => (el.hidden = view !== 'wait'))
  root.querySelectorAll<HTMLElement>('[data-pf]').forEach((el) => (el.hidden = view !== 'profile'))
}

function setText(root: HTMLElement, selector: string, text: string): void {
  root.querySelectorAll(selector).forEach((el) => (el.textContent = text))
}

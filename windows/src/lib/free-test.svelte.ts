// Режим «Тестировать как бесплатный пользователь» (docs/SONAR_PARALLEL_PLAYER_MIX_DEEP.md «G»): только в памяти этого
// окна — не localStorage, не настройки, не синк. По умолчанию выключен; перезапуск, выход, смена аккаунта и потеря
// Dev его сбрасывают (`sync` зовёт `account.svelte.ts` на каждой смене `user`). Права считает `lib/access.ts`.
import { subscriptionOf, type ServerSubscription } from './subscription'

interface Owner {
  id: string
  subscription?: ServerSubscription | null
}

/** Аккаунт — подтверждённый сервером Dev: подпись блока сошлась и в нём `dev`. */
const isVerifiedDev = (user: Owner | null | undefined): boolean =>
  !!user && subscriptionOf({ id: user.id, subscription: user.subscription ?? null }).tier === 'dev'

class FreeTest {
  /** Аккаунт, для которого режим включён; `null` — выключен. */
  owner = $state<string | null>(null)

  /** Включён для этого аккаунта (Dev проверяет `access.ts`). */
  activeFor(userId: string | null | undefined): boolean {
    return this.owner !== null && this.owner === userId
  }

  /** Включить для вошедшего Dev; не Dev — ничего не меняет. → включился ли. */
  enable(user: Owner | null | undefined): boolean {
    if (!user || !isVerifiedDev(user)) return false
    this.owner = user.id
    return true
  }

  disable() {
    this.owner = null
  }

  /** Аккаунт сменился, вышел или пришёл `/me` без `dev` (или с неверной подписью) — режим сбрасывается. */
  sync(user: Owner | null | undefined) {
    if (this.owner === null) return
    if (!user || user.id !== this.owner || !isVerifiedDev(user)) this.owner = null
  }
}

export const freeTest = new FreeTest()

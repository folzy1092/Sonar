// Promo preview is advisory. Only the authenticated server computes the price.
import { normalizeUsername } from './plans'
import type { OrderRequest } from './pay-live'

export interface PromoQuote {
  readonly list_amount: number
  readonly amount: number
  readonly discount: number
  readonly currency: 'RUB'
  readonly request_id?: string
}

export function promosEnabled(config: unknown): boolean {
  return !!config && typeof config === 'object' && (config as Record<string, unknown>).promotions_enabled === true
}

export function ownPromo(username: string, viewer: string | null): boolean {
  const name = normalizeUsername(username)
  return name !== '' && name === normalizeUsername(viewer)
}

export function readPromoQuote(raw: unknown): PromoQuote | null {
  if (!raw || typeof raw !== 'object') return null
  const { list_amount, amount, discount, currency, request_id } = raw as PromoQuote
  if (currency !== 'RUB' || ![list_amount, amount, discount].every(Number.isSafeInteger) ||
      amount <= 0 || discount <= 0 || list_amount !== amount + discount) return null
  if (request_id !== undefined && (typeof request_id !== 'string' ||
      !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(request_id))) return null
  return { list_amount, amount, discount, currency, ...(request_id ? { request_id } : {}) }
}

export function promoBody(req: OrderRequest, code: string, quote?: PromoQuote): string {
  return JSON.stringify({ ...req, promo_code: code, ...(quote ? { agree: true, expected_amount: quote.amount } : {}) })
}

/** Generation rejects stale previews even if the form returns A → B → A. */
export class PromoPreview {
  private generation = 0
  private key = ''
  private accepted: PromoQuote | null = null
  private requesting = false
  get quote(): PromoQuote | null { return this.accepted }
  get pending(): boolean { return this.requesting }
  update(key: string): void {
    if (key !== this.key) {
      this.key = key
      this.invalidate()
    }
  }
  invalidate(): void {
    this.generation++
    this.accepted = null
    this.requesting = false
  }
  begin(): number {
    this.invalidate()
    this.requesting = true
    return this.generation
  }
  finish(generation: number, quote: PromoQuote | null): boolean {
    if (generation !== this.generation || !this.requesting) return false
    this.requesting = false
    this.accepted = quote
    return true
  }
}

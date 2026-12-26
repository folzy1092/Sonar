/** V2 is an explicitly chosen file, never a URL. The native parser owns full validation and account authorization. */
export const MAX_PROFILE_V2_BYTES = 65_536
const MAX_PRESET_FILE_BYTES = 2_050 // v1's 2,048 byte payload and optional CRLF

export type ProfileFileInput =
  | { kind: 'preset'; raw: string }
  | { kind: 'full'; bytes: Uint8Array }
  | { kind: 'invalid' | 'too-large' }

export async function readProfileFile(file: Pick<Blob, 'size' | 'slice'>): Promise<ProfileFileInput> {
  if (file.size > MAX_PROFILE_V2_BYTES) return { kind: 'too-large' }
  try {
    // Also bound the actual read. A prefix of an oversized file is not a valid import.
    const bytes = new Uint8Array(await file.slice(0, MAX_PROFILE_V2_BYTES + 1).arrayBuffer())
    if (bytes.length > MAX_PROFILE_V2_BYTES) return { kind: 'too-large' }
    if (bytes.length === 0 || bytes.length !== file.size) return { kind: 'invalid' }
    if (bytes[0] === 118 && bytes[1] === 49 && bytes[2] === 46) { // exact ASCII 'v1.'
      if (bytes.length > MAX_PRESET_FILE_BYTES || bytes.some(byte => byte > 127)) return { kind: 'invalid' }
      return { kind: 'preset', raw: new TextDecoder().decode(bytes).replace(/\r?\n$/, '') }
    }
    // Pass original bytes: don't decode away BOM, normalize UTF-8, or turn duplicate tuples into a map.
    return { kind: 'full', bytes }
  } catch {
    return { kind: 'invalid' }
  }
}

export type ProfileIntent = Readonly<{ nonce: number; epoch: number; scopeToken: string | undefined }>

/** A UI check in addition to the native authorization at commit, not a substitute for it. */
export function profileImportGate(scopeEpoch: () => number, stamp: () => string | undefined) {
  let nonce = 0
  let used = false
  const matches = (intent: ProfileIntent) => nonce === intent.nonce && scopeEpoch() === intent.epoch &&
    !!intent.scopeToken && stamp() === intent.scopeToken
  return {
    begin(): ProfileIntent { used = false; return { nonce: ++nonce, epoch: scopeEpoch(), scopeToken: stamp() } },
    current(intent: ProfileIntent): boolean { return matches(intent) && !used },
    cancel(): void { ++nonce; used = true },
    async confirm<T>(intent: ProfileIntent, apply: () => Promise<T>): Promise<{ applied: true; value: T } | { applied: false }> {
      if (!matches(intent) || used) return { applied: false }
      used = true
      const value = await apply()
      // A completion from an old screen/account must not update this renderer, even after a successful native write.
      return matches(intent) ? { applied: true, value } : { applied: false }
    },
  }
}

export type ProfileV2Value = string | number | boolean | null | ProfileV2Value[]
export type ProfileV2Row = {
  key: string
  group: string
  label?: string
  before: ProfileV2Value
  after: ProfileV2Value
  blocked?: string
}
export type ProfileV2Preview = { token: string; rows: ProfileV2Row[]; allowPartial?: boolean }
export function profileMayApply(preview: ProfileV2Preview): boolean {
  if (!preview.rows.length) return false
  return !preview.rows.some(row => !!row.blocked) ||
    (preview.allowPartial === true && preview.rows.some(row => !row.blocked))
}
export type ProfileV2RuntimeValue = ProfileV2Value | { [key: string]: ProfileV2RuntimeValue } | ProfileV2RuntimeValue[]
export type ProfileV2Overlay = { values: [string, ProfileV2RuntimeValue][]; scopeToken?: string; available?: boolean }
export type ProfileV2ManualAcceptance = ProfileV2Overlay & { scopeToken: string; accepted: { key: string; value: ProfileV2RuntimeValue; localOnly?: boolean } }
const overlayListeners = new Set<(overlay: ProfileV2Overlay) => void>()
export function onProfileV2Overlay(listener: (overlay: ProfileV2Overlay) => void): () => void {
  overlayListeners.add(listener)
  return () => { overlayListeners.delete(listener) }
}
export function publishProfileV2Overlay(overlay: ProfileV2Overlay): void {
  for (const listener of overlayListeners) listener(overlay)
}

/** A new account starts with no renderer overrides; only the newest native reply may fill them. */
export function watchProfileV2Scope(deps: {
  accountReady: Promise<unknown>
  scopeEpoch: () => number
  onScopeChange: (listener: () => void) => () => void
  load: () => Promise<ProfileV2Overlay>
  accept: (overlay: ProfileV2Overlay) => void
}): (() => void) & { refresh: () => void; firstScope: Promise<boolean> } {
  let resolveFirst!: (available: boolean) => void
  const firstScope = new Promise<boolean>(resolve => { resolveFirst = resolve })
  let ready = false, disposed = false, queued = false, revision = 0
  const refresh = () => {
    if (!ready || disposed) return
    const id = ++revision, scope = deps.scopeEpoch()
    void deps.load().then(overlay => {
      if (!disposed && id === revision && scope === deps.scopeEpoch()) {
        // Unknown returns no profile rows and must never project a valid renderer scope token.
        deps.accept(overlay.available === false ? { values: [] } : overlay)
        resolveFirst(overlay.available !== false)
      }
    }).catch(() => { if (!disposed && id === revision && scope === deps.scopeEpoch()) resolveFirst(false) })
  }
  const unwatchScope = deps.onScopeChange(() => {
    ++revision
    deps.accept({ values: [] })
    // Account boundary notifications precede updating the account/UI fields in the current turn.
    if (queued) return
    queued = true
    queueMicrotask(() => { queued = false; refresh() })
  })
  const unwatchApply = onProfileV2Overlay(overlay => {
    if (disposed || !ready) return
    ++revision // a read started before this committed change can no longer win
    deps.accept(overlay.available === false ? { values: [] } : overlay)
    resolveFirst(overlay.available !== false)
  })
  void deps.accountReady.then(() => {
    if (disposed) return
    ready = true
    refresh()
  }).catch(() => { resolveFirst(false) })
  return Object.assign(() => {
    disposed = true; ++revision; unwatchScope(); unwatchApply(); resolveFirst(false)
  }, { refresh, firstScope })
}


type RestoreMode = 'none' | 'track' | 'queue'
/** A local override can change what we show next boot, never erase an existing queue snapshot. */
export function profileRestoreMode(base: RestoreMode | null, override: unknown, provenScope: boolean) {
  const scoped = provenScope && (override === 'none' || override === 'track' || override === 'queue') ? override : undefined
  const mode = scoped ?? base
  return { mode, clearSnapshot: provenScope && scoped === undefined && mode === 'none' }
}

// Fixed, same-origin API requests only. A fetch rejection is not evidence that the origin is down.
// Classify only the fetch itself: HTTP, malformed response bodies and UI exceptions are different.
export class NoSonarResponse extends Error {}
export class SonarHttpError extends Error {
  constructor(readonly status: number) { super(`HTTP ${status}`) }
}

export async function fetchSonar(path: string, init: RequestInit): Promise<Response> {
  try {
    return await fetch(path, init)
  } catch (err) {
    if (err instanceof TypeError || (err instanceof DOMException && ['AbortError', 'TimeoutError'].includes(err.name))) {
      throw new NoSonarResponse('No response from Sonar')
    }
    throw err
  }
}

export function failureKind(err: unknown): 'network' | 'server' | 'other' {
  return err instanceof NoSonarResponse ? 'network' :
    err instanceof SonarHttpError && err.status >= 500 && err.status < 600 ? 'server' : 'other'
}

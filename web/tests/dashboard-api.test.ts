import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope } from 'vue'

describe('dashboardApi CSRF handling', () => {
  beforeEach(() => {
    vi.resetModules()
    vi.unstubAllGlobals()
  })
  afterEach(() => vi.useRealTimers())

  it('keeps the token in runtime memory and adds it to mutations', async () => {
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(jsonResponse(200, {
        id: '1',
        username: 'tester',
        avatarUrl: '',
        csrfToken: 'session-csrf-token',
      }))
      .mockResolvedValueOnce(jsonResponse(200, { ok: true }))
    vi.stubGlobal('fetch', fetchMock)
    const { dashboardApi } = await import('../src/dashboard/composables/useDashboardApi')

    await dashboardApi('/api/me')
    await dashboardApi('/api/guild/1/settings', { method: 'POST', body: '{}' })

    const mutationOptions = fetchMock.mock.calls[1]?.[1] as RequestInit
    expect(new Headers(mutationOptions.headers).get('X-CSRF-Token')).toBe('session-csrf-token')
  })

  it('does not retry a mutation rejected for an invalid token', async () => {
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(jsonResponse(200, { csrfToken: 'stale-token' }))
      .mockResolvedValueOnce(jsonResponse(403, {
        error: 'Invalid CSRF token',
        errorCode: 'INVALID_CSRF_TOKEN',
      }))
    vi.stubGlobal('fetch', fetchMock)
    const { dashboardApi } = await import('../src/dashboard/composables/useDashboardApi')

    await dashboardApi('/api/me')
    await expect(dashboardApi('/api/guild/1/number-chain/reset', { method: 'POST' }))
      .rejects.toThrow('Invalid CSRF token')
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })

  it('coalesces 100 readers, isolates caller cancellation and gives each reader its own data', async () => {
    let respond!: (response: Response) => void
    const fetchMock = vi.fn(() => new Promise<Response>(resolve => { respond = resolve }))
    vi.stubGlobal('fetch', fetchMock)
    const { dashboardApi } = await import('../src/dashboard/composables/useDashboardApi')
    const url = '/api/guild/1/settings/general'
    const departed = new AbortController()
    const aborted = expect(dashboardApi(url, { signal: departed.signal })).rejects.toMatchObject({ name: 'AbortError' })
    const readers = Array.from({ length: 99 }, () => dashboardApi<{ language: string }>(url))
    departed.abort()
    await aborted
    expect(fetchMock).toHaveBeenCalledTimes(1)
    respond(jsonResponse(200, { language: 'en' }))
    const results = await Promise.all(readers)
    results[0]!.language = 'changed'
    expect(results[1]!.language).toBe('en')
  })

  it('aborts the transport when its final reader leaves and does not keep the stale result', async () => {
    let respond!: (response: Response) => void
    const fetchMock = vi.fn()
      .mockImplementationOnce(() => new Promise<Response>(resolve => { respond = resolve }))
      .mockResolvedValueOnce(jsonResponse(200, { guild: 'new' }))
    vi.stubGlobal('fetch', fetchMock)
    const { dashboardApi } = await import('../src/dashboard/composables/useDashboardApi')
    const controller = new AbortController()
    const url = '/api/guild/1/analytics?days=7'
    const previous = expect(dashboardApi(url, { signal: controller.signal })).rejects.toMatchObject({ name: 'AbortError' })
    controller.abort()
    await previous
    const transport = fetchMock.mock.calls[0]?.[1] as RequestInit
    expect(transport.signal?.aborted).toBe(true)
    await expect(dashboardApi(url)).resolves.toEqual({ guild: 'new' })
    respond(jsonResponse(200, { guild: 'old' }))
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })

  it('honors the longest Retry-After and only stops requests in the affected guild and class', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-12-01T10:00:00Z'))
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(jsonResponse(429, { retryAfterSeconds: 3, rateLimitScope: 'guild-export' }, {
        'Retry-After': new Date(Date.now() + 7000).toUTCString(),
      }))
      .mockResolvedValueOnce(jsonResponse(200, { ok: true }))
      .mockResolvedValueOnce(jsonResponse(200, { ok: true }))
      .mockResolvedValueOnce(jsonResponse(200, { ok: true }))
    vi.stubGlobal('fetch', fetchMock)
    const { dashboardApi, dashboardRetrySeconds } = await import('../src/dashboard/composables/useDashboardApi')
    const exportUrl = '/api/guild/1/analytics?format=csv'
    await expect(dashboardApi(exportUrl)).rejects.toMatchObject({ status: 429, retryAfterSeconds: 7 })
    expect(dashboardRetrySeconds('/api/guild/1/leveling/export?format=json')).toBe(7)
    await expect(dashboardApi('/api/guild/1/leveling/export?format=json')).rejects.toMatchObject({ status: 429 })
    await dashboardApi('/api/guild/1/analytics')
    await dashboardApi('/api/guild/2/analytics?format=csv')
    expect(fetchMock).toHaveBeenCalledTimes(3)
    vi.advanceTimersByTime(7000)
    await expect(dashboardApi(exportUrl)).resolves.toEqual({ ok: true })
    expect(fetchMock).toHaveBeenCalledTimes(4)
  })

  it('clears recent settings after any successful write and refuses results for a different account', async () => {
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(jsonResponse(200, { id: '1', csrfToken: 'initial' }))
      .mockResolvedValueOnce(jsonResponse(200, { language: 'en' }))
      .mockResolvedValueOnce(jsonResponse(200, { ok: true }))
      .mockResolvedValueOnce(jsonResponse(200, { language: 'zh-TW' }))
      .mockResolvedValueOnce(jsonResponse(200, { language: 'private' }, { 'X-Dashboard-User': '2' }))
    vi.stubGlobal('fetch', fetchMock)
    const { dashboardApi, dashboardSessionChanged } = await import('../src/dashboard/composables/useDashboardApi')
    await dashboardApi('/api/me')
    const url = '/api/guild/1/settings/general'
    await expect(dashboardApi(url)).resolves.toEqual({ language: 'en' })
    await expect(dashboardApi(url)).resolves.toEqual({ language: 'en' })
    expect(fetchMock).toHaveBeenCalledTimes(2)
    await dashboardApi('/api/guild/1/settings', { method: 'POST' })
    await expect(dashboardApi(url)).resolves.toEqual({ language: 'zh-TW' })
    await expect(dashboardApi(url, { fresh: true })).rejects.toMatchObject({ name: 'AbortError' })
    expect(dashboardSessionChanged.value).toBe(1)
  })

  it('issues a single refresh for 100 immediate clicks and becomes available after five seconds', async () => {
    vi.useFakeTimers()
    const { useDashboardRefresh } = await import('../src/dashboard/composables/useDashboardRefresh')
    const scope = effectScope()
    const fetch = vi.fn(async () => undefined)
    const refresh = scope.run(() => useDashboardRefresh({
      key: () => 'guild-1:settings',
      requests: () => ['/api/guild/1/settings/general'],
      refresh: fetch,
    }))!
    try {
      await Promise.all(Array.from({ length: 100 }, () => refresh.run()))
      expect(fetch).toHaveBeenCalledTimes(1)
      expect(refresh.disabled.value).toBe(true)
      expect(refresh.remaining.value).toBe(5)
      await vi.advanceTimersByTimeAsync(4999)
      expect(refresh.disabled.value).toBe(true)
      await vi.advanceTimersByTimeAsync(1)
      expect(refresh.disabled.value).toBe(false)
      await refresh.run()
      expect(fetch).toHaveBeenCalledTimes(2)
    } finally {
      scope.stop()
    }
  })
})

function jsonResponse(status: number, payload: object, headers: Record<string, string> = {}) {
  return new Response(JSON.stringify(payload), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  })
}

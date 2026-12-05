import { ref } from 'vue'

interface ApiErrorPayload {
  error?: string
  message?: string
  errorCode?: string
  retryAfterSeconds?: number
  rateLimitScope?: string
  id?: string
  csrfToken?: string
  field?: string
  reason?: string
  min?: number
  max?: number
  roleId?: string
  roleName?: string
}

export interface DashboardRequestOptions extends RequestInit {
  fresh?: boolean
}

export class DashboardApiError extends Error {
  constructor(message: string, readonly code?: string, readonly status?: number, readonly retryAfterSeconds?: number,
    readonly validation?: Pick<ApiErrorPayload, 'field' | 'reason' | 'min' | 'max'>,
    readonly role?: Pick<ApiErrorPayload, 'roleId' | 'roleName'>) {
    super(message)
  }
}

interface Flight<T> {
  controller: AbortController
  promise: Promise<T>
  consumers: number
  guild: string
}

interface Recent {
  value: unknown
  expires: number
  guild: string
}

const flights = new Map<string, Flight<unknown>>()
const recent = new Map<string, Recent>()
const cooldowns = new Map<string, number>()
const cooldownChanged = ref(0)
const sessionKey = 'norule.dashboard.account'
const cooldownKey = 'norule.dashboard.cooldowns'
const guildWriteKey = 'norule.dashboard.guild-write'
export const dashboardSessionChanged = ref(0)
export const dashboardSignedOut = ref(false)
export const dashboardGuildChanged = ref({ guild: '', sequence: 0 })
let sessionUser = ''
let csrfToken = ''
let generation = 0
let listening = false

function readStorage(key: string) {
  try { return typeof window === 'undefined' ? null : window.localStorage.getItem(key) } catch { return null }
}

function writeStorage(key: string, value: string) {
  try { if (typeof window !== 'undefined') window.localStorage.setItem(key, value) } catch { /* storage is optional */ }
}

function abortError() {
  return new DOMException('Aborted', 'AbortError')
}

function clearSession(notify: boolean) {
  const hadSession = Boolean(sessionUser || csrfToken)
  sessionUser = ''
  csrfToken = ''
  generation++
  for (const flight of flights.values()) flight.controller.abort()
  flights.clear()
  recent.clear()
  cooldowns.clear()
  cooldownChanged.value++
  if (notify && hadSession) dashboardSessionChanged.value++
}

export function dashboardLogout() {
  clearSession(false)
  writeStorage(sessionKey, '')
}

function syncCooldowns() {
  if (!sessionUser) return
  try {
    const shared = JSON.parse(readStorage(cooldownKey) || 'null') as { user: string; entries: [string, number][] } | null
    if (shared?.user !== sessionUser || !Array.isArray(shared.entries)) return
    for (const [key, until] of cooldowns) if (until <= Date.now()) cooldowns.delete(key)
    for (const [key, until] of shared.entries.slice(-64)) {
      if (typeof key === 'string' && Number.isFinite(until) && until > Date.now()) {
        cooldowns.set(key, Math.max(cooldowns.get(key) ?? 0, until))
      }
    }
    while (cooldowns.size > 64) cooldowns.delete(cooldowns.keys().next().value!)
    cooldownChanged.value++
  } catch { /* discard invalid storage entries */ }
}

function listenForSessionChanges() {
  if (listening || typeof window === 'undefined') return
  listening = true
  window.addEventListener('storage', (event) => {
    if (event.key === cooldownKey) syncCooldowns()
    if (event.key === sessionKey && event.newValue !== sessionUser) {
      dashboardSignedOut.value = !event.newValue
      if (sessionUser) clearSession(true)
      else if (event.newValue) dashboardSessionChanged.value++
    }
    if (event.key === guildWriteKey && sessionUser && event.newValue) {
      const [user, guild] = event.newValue.split(':')
      if (user === sessionUser && guild && /^\d+$/.test(guild)) {
        invalidateGuild(guild)
        dashboardGuildChanged.value = { guild, sequence: dashboardGuildChanged.value.sequence + 1 }
      }
    }
  })
}

function classify(url: string, method: string) {
  const [path, query] = url.split('?', 2)
  const [, , api, guild, section, action, detail] = (path ?? '').split('/')
  const guildId = api === 'guild' ? String(Number.isSafeInteger(Number(guild)) ? Number(guild) : guild ?? '') : ''
  const leveling = section === 'leveling'
  const preview = leveling && action === 'notifications' && detail === 'preview' && method === 'POST'
  const writes = method !== 'GET' && !preview
  const base = writes ? 'dashboard-write' : 'dashboard-read'
  let kind = base as string
  if (preview) kind = 'preview'
  else if (method === 'GET') {
    if (section === 'analytics') kind = new URLSearchParams(query).get('format') === 'csv' ? 'export' : 'statistics'
    if (section === 'settings' && (!action || action === 'music')) kind = 'statistics'
    if (api === 'guilds' || section === 'channels' || section === 'roles' || leveling && action === 'members') kind = 'discord'
    if (section === 'ticket' && action === 'transcript' || leveling && action === 'export') kind = 'export'
    if (section === 'self-role' && action !== 'panel-state' || section === 'ticket' && action === 'transcripts'
      || leveling && ['leaderboard', 'stats', 'audit-logs'].includes(action ?? '')) kind = 'statistics'
  } else if (method === 'POST') {
    if (section === 'welcome' && action === 'preview' || section === 'ticket' && action === 'panel'
      || leveling && action === 'notifications' && detail === 'test') kind = 'notification'
    if (leveling && action === 'settings' && detail === 'preview') kind = 'statistics'
  }
  const scopes = api === 'bot' || api === 'web' ? ['public-metadata'] : ['global', base, kind]
  if (leveling && !writes) scopes.push('leveling-read')
  if (guildId) {
    scopes.push(`guild-${kind}:${guildId}`)
    if (writes) scopes.push(`guild-dashboard-write:${guildId}`)
  }
  scopes.push(`route:${method}:${path}`)
  return { path, guild: guildId, kind, scopes }
}

export function dashboardRetrySeconds(url: string, method = 'GET', now = Date.now()) {
  // Track changes when used from a computed value.
  void cooldownChanged.value
  const { scopes } = classify(url, method.toUpperCase())
  return Math.max(0, ...scopes.map(scope => Math.ceil(((cooldowns.get(scope) ?? 0) - now) / 1000)))
}

function rememberCooldown(url: string, method: string, scope: string | undefined, seconds: number) {
  const route = classify(url, method)
  const key = scope?.startsWith('guild-') ? `${scope}:${route.guild}` : scope
  const bucket = key && route.scopes.includes(key) ? key : `route:${method}:${route.path}`
  const now = Date.now()
  for (const [name, until] of cooldowns) if (until <= now) cooldowns.delete(name)
  cooldowns.set(bucket, Math.max(cooldowns.get(bucket) ?? 0, now + seconds * 1000))
  while (cooldowns.size > 64) cooldowns.delete(cooldowns.keys().next().value!)
  cooldownChanged.value++
  if (sessionUser) writeStorage(cooldownKey, JSON.stringify({ user: sessionUser, entries: [...cooldowns] }))
}

function retryAfter(header: string | null, body: number | undefined) {
  const dateOrSeconds = !header ? 0 : /^\d+(\.\d+)?$/.test(header.trim())
    ? Number(header) : (Date.parse(header) - Date.now()) / 1000
  return Math.ceil(Math.max(1, Number.isFinite(dateOrSeconds) ? dateOrSeconds : 0,
    typeof body === 'number' && Number.isFinite(body) ? body : 0))
}

function invalidateGuild(guild: string) {
  if (!guild) return
  for (const [key, entry] of recent) if (entry.guild === guild) recent.delete(key)
  for (const [key, flight] of flights) if (flight.guild === guild) {
    flights.delete(key)
    flight.controller.abort()
  }
}

async function request<T>(url: string, options: RequestInit, asFile: boolean, version: number): Promise<T> {
  const response = await fetch(url, { credentials: 'same-origin', ...options, cache: 'no-store' })
  if (options.signal?.aborted || version !== generation) throw abortError()
  const method = options.method ?? 'GET'
  const { path, guild } = classify(url, method)
  const user = response.headers.get('X-Dashboard-User')
  if (path !== '/api/me' && sessionUser && user && user !== sessionUser) {
    clearSession(true)
    throw abortError()
  }

  const contentType = response.headers.get('Content-Type') ?? ''
  const data = response.ok && asFile
    ? { blob: await response.blob(), disposition: response.headers.get('Content-Disposition') ?? '' }
    : contentType.includes('application/json') ? await response.json().catch(() => null) : null
  if (options.signal?.aborted || version !== generation) throw abortError()
  const payload = data as ApiErrorPayload | null
  if (!response.ok) {
    if (response.status === 401 || payload?.errorCode === 'INVALID_CSRF_TOKEN') clearSession(true)
    const seconds = response.status === 429 ? retryAfter(response.headers.get('Retry-After'), payload?.retryAfterSeconds) : undefined
    if (seconds !== undefined) rememberCooldown(url, method, payload?.rateLimitScope, seconds)
    const validation = payload?.field ? { field: payload.field, reason: payload.reason, min: payload.min, max: payload.max } : undefined
    const role = payload?.roleId ? { roleId: payload.roleId, roleName: payload.roleName } : undefined
    throw new DashboardApiError(payload?.error || payload?.message || `${response.status} ${response.statusText}`.trim(),
      seconds === undefined ? payload?.errorCode : 'RATE_LIMITED', response.status, seconds, validation, role)
  }

  if (path === '/api/me') {
    const nextUser = payload?.id ?? ''
    const nextToken = payload?.csrfToken ?? ''
    if (sessionUser && (sessionUser !== nextUser || csrfToken !== nextToken)) clearSession(true)
    sessionUser = nextUser
    csrfToken = nextToken
    dashboardSignedOut.value = false
    if (sessionUser && readStorage(sessionKey) !== sessionUser) writeStorage(sessionKey, sessionUser)
    syncCooldowns()
  } else if (method !== 'GET' && classify(url, method).kind !== 'preview') {
    invalidateGuild(guild)
    if (sessionUser && guild && !path.endsWith('/settings/preview')) {
      writeStorage(guildWriteKey, [sessionUser, guild, Date.now()].join(':'))
    }
  }
  return data as T
}

async function api<T>(url: string, options: DashboardRequestOptions, asFile: boolean): Promise<T> {
  listenForSessionChanges()
  const { fresh, signal, ...requestOptions } = options
  if (signal?.aborted) throw abortError()
  const method = String(options.method || 'GET').toUpperCase()
  const seconds = dashboardRetrySeconds(url, method)
  if (seconds > 0) throw new DashboardApiError('RATE_LIMITED', 'RATE_LIMITED', 429, seconds)
  const headers = new Headers(options.headers)
  headers.set('Accept', asFile ? '*/*' : 'application/json')
  if (csrfToken && ['POST', 'PUT', 'PATCH', 'DELETE'].includes(method)) headers.set('X-CSRF-Token', csrfToken)
  const init = { ...requestOptions, method, headers }
  const version = generation
  if (method !== 'GET') return request<T>(url, { ...init, signal }, asFile, version)

  const key = JSON.stringify([url, asFile, [...headers], init.credentials ?? 'same-origin', init.mode ?? 'same-origin'])
  const route = classify(url, method)
  const now = Date.now()
  for (const [entryKey, entry] of recent) if (entry.expires <= now) recent.delete(entryKey)
  const saved = !fresh && recent.get(key)
  if (saved) return structuredClone(saved.value) as T

  let flight = flights.get(key) as Flight<T> | undefined
  if (!flight) {
    const controller = new AbortController()
    const pending: Flight<T> = {
      controller,
      guild: route.guild,
      consumers: 0,
      promise: request<T>(url, { ...init, signal: controller.signal }, asFile, version),
    }
    pending.promise = pending.promise.then(value => {
      if (sessionUser && route.guild && !asFile && value !== null && !controller.signal.aborted) {
        // This window only bridges rapid tab remounts. Explicit reloads always go to the API.
        recent.set(key, { value, guild: route.guild, expires: Date.now() + 3000 })
        if (recent.size > 64) recent.delete(recent.keys().next().value!)
      }
      return value
    }).finally(() => {
      if (flights.get(key) === pending) flights.delete(key)
    })
    flights.set(key, pending)
    flight = pending
  }
  const shared = flight
  shared.consumers++
  return new Promise<T>((resolve, reject) => {
    const abort = () => {
      finish()
      if (!shared.consumers && flights.get(key) === shared) {
        flights.delete(key)
        shared.controller.abort()
      }
      reject(abortError())
    }
    const finish = () => {
      signal?.removeEventListener('abort', abort)
      shared.consumers--
    }
    signal?.addEventListener('abort', abort, { once: true })
    shared.promise.then(value => {
      if (signal?.aborted) return
      finish()
      resolve(structuredClone(value))
    }, error => {
      if (signal?.aborted) return
      finish()
      reject(error)
    })
  })
}

export function dashboardApi<T>(url: string, options: DashboardRequestOptions = {}) {
  return api<T>(url, options, false)
}

export async function dashboardDownload(url: string, fallback: string, signal?: AbortSignal) {
  const { blob, disposition } = await api<{ blob: Blob; disposition: string }>(url, { signal }, true)
  if (signal?.aborted) return
  const name = /filename="([^"\\/]+)"/i.exec(disposition)?.[1] ?? fallback
  const objectUrl = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = objectUrl
  link.download = name
  link.click()
  window.setTimeout(() => URL.revokeObjectURL(objectUrl), 1000)
}

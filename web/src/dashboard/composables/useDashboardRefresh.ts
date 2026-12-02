import { computed, ref, watch } from 'vue'
import { DashboardApiError, dashboardRetrySeconds } from './useDashboardApi'
import { useDashboardI18n } from './useDashboardI18n'

const deadlines = new Map<string, number>()
const changed = ref(0)
const manualCooldownMs = 5000

export function isDashboardAbort(error: unknown) {
  return error instanceof DOMException && error.name === 'AbortError'
}

export function dashboardErrorMessage(error: unknown, fallback: string) {
  if (error instanceof DashboardApiError && error.status === 429) {
    return useDashboardI18n().t('dashboard_rate_limit_wait', '操作過於頻繁，請等待 {seconds} 秒。', {
      seconds: error.retryAfterSeconds ?? 1,
    })
  }
  return error instanceof Error ? error.message : fallback
}

type Request = string | { url: string; method: string }

interface RefreshOptions {
  key: () => string
  requests: () => Request[]
  refresh: () => Promise<unknown>
  busy?: () => boolean
  confirm?: () => boolean
  cooldownMs?: number
}

export function useDashboardRefresh(options: RefreshOptions) {
  const { t } = useDashboardI18n()
  const pending = ref(false)
  const clock = ref(Date.now())
  const remaining = computed(() => {
    void changed.value
    const now = Math.max(clock.value, Date.now())
    const local = Math.ceil(((deadlines.get(options.key()) ?? 0) - now) / 1000)
    return Math.max(0, local, ...options.requests().map(request => typeof request === 'string'
      ? dashboardRetrySeconds(request, 'GET', now)
      : dashboardRetrySeconds(request.url, request.method, now)))
  })
  const busy = computed(() => pending.value || Boolean(options.busy?.()))
  const disabled = computed(() => busy.value || remaining.value > 0)
  watch(() => remaining.value > 0, (waiting, _, cleanup) => {
    if (!waiting) return
    const timer = setInterval(() => { clock.value = Date.now() }, 250)
    cleanup(() => clearInterval(timer))
  }, { immediate: true })

  async function run() {
    clock.value = Date.now()
    if (disabled.value || options.confirm?.() === false) return
    const duration = options.cooldownMs ?? manualCooldownMs
    if (duration > 0) {
      for (const [key, end] of deadlines) if (end <= clock.value) deadlines.delete(key)
      deadlines.set(options.key(), clock.value + duration)
      if (deadlines.size > 64) deadlines.delete(deadlines.keys().next().value!)
      changed.value++
    }
    pending.value = true
    try {
      await options.refresh()
    } finally {
      pending.value = false
    }
  }

  function label(idle: string) {
    if (busy.value) return t('dashboard_refreshing', '重新整理中…')
    if (remaining.value) return t('dashboard_refresh_wait', '{seconds} 秒後可重試', { seconds: remaining.value })
    return idle
  }

  return { run, disabled, remaining, label }
}

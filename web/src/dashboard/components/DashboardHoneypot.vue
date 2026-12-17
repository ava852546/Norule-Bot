<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { dashboardApi } from '../composables/useDashboardApi'
import { useDashboardI18n } from '../composables/useDashboardI18n'

const endpoint = '/api/security/honeypot'
const i18n = useDashboardI18n()
const t = (key: string, fallback: string) => i18n.t('honeypot_' + key, fallback)
const codeLabel = (code: string) => t('value_' + code, code)
const views = ['overview', 'events', 'blocks', 'whitelist', 'settings'] as const
const labels = { overview: 'Overview', events: 'Events', blocks: 'Blocks', whitelist: 'Allowlist', settings: 'Settings' }
type View = typeof views[number]
type Editable = { mode: string; threshold: number; durationSeconds: number; channel: string; rules: Record<string, boolean> }
type Bucket = { label: string; count: number }
type Summary = {
  health: {
    configuredMode: string; effectiveMode: string; reason: string; cloudflare: string; cloudflareList: string
    proxyVerified: boolean; discord: string; storage: boolean; dropped: number; lastError: string
  }
  settings?: Editable; whitelist?: string[]; todayEvents?: number; todayBlocks?: number; activeBlocks?: number
  trend24h?: Bucket[]; trend7d?: Bucket[]; trend30d?: Bucket[]; rules?: Bucket[]; sources?: Bucket[]
}
type AttackEvent = {
  id: number; occurred: number; ip: string; verified: boolean; method: string; path: string
  rule: string; score: number; total: number; action: string; dropListed: boolean
}
type Block = {
  id: string; ip: string; source: string; reason: string; eventId: number; created: number
  expires: number; state: string; remoteId: string; canRemove: boolean
}
type Page<T> = { items: T[]; hasMore: boolean }

const view = ref<View>('overview')
const summary = ref<Summary>()
const form = ref<Editable>()
const events = ref<AttackEvent[]>([])
const blocks = ref<Block[]>([])
const offset = ref(0)
const pageSize = 25
const hasMore = ref(false)
const busy = ref(false)
const feedback = ref('')
const failed = ref(false)
const ip = ref('')
const rule = ref('')
const from = ref('')
const to = ref('')
const trendRange = ref<'24h' | '7d' | '30d'>('24h')
const network = ref('')
const removeManaged = ref(false)
const blockIp = ref('')
const blockDuration = ref(86400)
const pendingRemoval = ref<Block>()
const lifecycle = new AbortController()
let blockRefreshTimer: number | undefined
let blockRefreshes = 0

const eventFilters = computed(() => {
  const query = new URLSearchParams()
  if (ip.value.trim()) query.set('ip', ip.value.trim())
  if (rule.value) query.set('rule', rule.value)
  if (from.value) query.set('from', String(Math.floor(new Date(from.value).getTime() / 1000)))
  if (to.value) query.set('to', String(Math.floor(new Date(to.value).getTime() / 1000)))
  return query
})

const trend = computed(() => {
  const data = summary.value?.['trend' + trendRange.value as 'trend24h' | 'trend7d' | 'trend30d'] ?? []
  const interval = trendRange.value === '24h' ? 3600 : 86400
  const count = trendRange.value === '24h' ? 24 : trendRange.value === '7d' ? 7 : 30
  const now = Math.floor(Date.now() / 1000 / interval) * interval
  const byTime = new Map(data.map((entry) => [Number(entry.label), entry.count]))
  const slots = Array.from({ length: count }, (_, index) => {
    const time = now - (count - index - 1) * interval
    return { time, count: byTime.get(time) ?? 0 }
  })
  const max = Math.max(1, ...slots.map((slot) => slot.count))
  return slots.map((slot) => ({ ...slot, percent: Math.round(slot.count * 100 / max) }))
})

function formatTime(seconds: number) {
  return new Intl.DateTimeFormat(i18n.state.language, { dateStyle: 'medium', timeStyle: 'short' })
    .format(new Date(seconds * 1000))
}

function url(section: string, query = new URLSearchParams()) {
  const params = new URLSearchParams(query)
  params.set('view', section)
  return endpoint + '?' + params
}

async function refreshSummary() {
  const value = await dashboardApi<Summary>(url('summary'), { signal: lifecycle.signal, fresh: true })
  summary.value = value
  if (value.settings) form.value = { ...value.settings, rules: { ...value.settings.rules } }
}

async function loadPage() {
  const query = view.value === 'events' ? new URLSearchParams(eventFilters.value) : new URLSearchParams()
  query.set('offset', String(offset.value))
  query.set('limit', String(pageSize))
  if (view.value === 'events') {
    const value = await dashboardApi<Page<AttackEvent>>(url('events', query), { signal: lifecycle.signal })
    events.value = value.items
    hasMore.value = value.hasMore
  } else if (view.value === 'blocks') {
    const value = await dashboardApi<Page<Block>>(url('blocks', query), { signal: lifecycle.signal, fresh: true })
    blocks.value = value.items
    hasMore.value = value.hasMore
    const removalId = pendingRemoval.value?.id
    if (removalId && !value.items.some((block) => block.id === removalId && block.canRemove)) {
      pendingRemoval.value = undefined
    }
  }
}

function scheduleBlockRefresh() {
  if (lifecycle.signal.aborted || failed.value || view.value !== 'blocks' || blockRefreshes >= 60
    || !blocks.value.some((block) => block.state === 'pending' || block.state === 'removing')) return

  // The command job finishes when the change is queued. The block record tracks Cloudflare's result.
  blockRefreshTimer = window.setTimeout(() => {
    blockRefreshes++
    void run(async () => {
      await loadPage()
      await refreshSummary()
    }, true)
  }, 5000)
}

async function run(action: () => Promise<void>, background = false) {
  if (busy.value || lifecycle.signal.aborted) return
  window.clearTimeout(blockRefreshTimer)
  busy.value = true
  if (!background) {
    blockRefreshes = 0
    failed.value = false
    feedback.value = ''
  }
  try {
    await action()
  } catch (error) {
    if (!lifecycle.signal.aborted) {
      const code = error instanceof Error ? error.message : ''
      failed.value = true
      feedback.value = t('value_' + code, t('request_failed', 'The request could not be completed.'))
    }
  } finally {
    busy.value = false
    scheduleBlockRefresh()
  }
}

function select(next: View) {
  void run(async () => {
    view.value = next
    offset.value = 0
    hasMore.value = false
    pendingRemoval.value = undefined
    if (next === 'overview') await refreshSummary()
    else await loadPage()
  })
}

function page(next: number) {
  void run(async () => {
    offset.value = next
    await loadPage()
  })
}

function submit(operation: string, fields: Record<string, unknown> = {}) {
  void run(async () => {
    const accepted = await dashboardApi<{ job: string }>(endpoint, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ operation, ...fields }), signal: lifecycle.signal,
    })
    for (let attempt = 0; attempt < 30 && !lifecycle.signal.aborted; attempt++) {
      await new Promise<void>((resolve) => window.setTimeout(resolve, 1000))
      if (lifecycle.signal.aborted) return
      const result = await dashboardApi<{ status: string; code: string }>(
        url('job', new URLSearchParams({ id: accepted.job })), { signal: lifecycle.signal, fresh: true },
      )
      if (result.status === 'failed') throw new Error(result.code)
      if (result.status === 'done') {
        feedback.value = operation === 'block' || operation === 'unblock'
          ? t('block_queued', 'The Cloudflare operation was queued.')
          : t('saved', 'Operation accepted.')
        pendingRemoval.value = undefined
        if (operation === 'whitelist-add') network.value = ''
        if (operation === 'block') blockIp.value = ''
        await loadPage()
        await refreshSummary()
        return
      }
    }
    if (!lifecycle.signal.aborted) {
      await loadPage()
      await refreshSummary()
      feedback.value = t('job_pending', 'The operation is still queued or running.')
    }
  })
}

function refresh() {
  void run(async () => {
    await refreshSummary()
    await loadPage()
  })
}

onMounted(refresh)
onBeforeUnmount(() => {
  lifecycle.abort()
  window.clearTimeout(blockRefreshTimer)
})
</script>

<template>
  <div class="nr-honeypot">
    <header class="nr-honeypot-head">
      <div>
        <h1>{{ t('title', 'Security center') }}</h1>
        <p>{{ t('description', 'Dashboard request monitoring and IP blocks') }}</p>
      </div>
      <button class="nr-button is-secondary" type="button" :disabled="busy" @click="refresh">
        <span aria-hidden="true">↻</span> {{ t('refresh', 'Refresh') }}
      </button>
    </header>

    <nav class="nr-honeypot-nav" :aria-label="t('title', 'Security center')">
      <button v-for="item in views" :key="item" type="button" class="nr-button"
        :aria-current="item === view ? 'page' : undefined"
        :disabled="busy" @click="select(item)">{{ t(item, labels[item]) }}</button>
    </nav>

    <div v-if="feedback || busy" class="nr-honeypot-feedback" :class="{ 'is-error': failed }">
      <p v-if="feedback" :role="failed ? 'alert' : 'status'">{{ feedback }}</p>
      <p v-else role="status">{{ t('working', 'Working…') }}</p>
    </div>

    <template v-if="view === 'overview' && summary">
      <dl v-if="summary.todayEvents !== undefined" class="nr-honeypot-status nr-honeypot-counts">
        <div><dt>{{ t('today_events', 'Events today (UTC)') }}</dt><dd>{{ summary.todayEvents }}</dd></div>
        <div><dt>{{ t('today_blocks', 'IPs blocked today (UTC)') }}</dt><dd>{{ summary.todayBlocks }}</dd></div>
        <div><dt>{{ t('active_blocks', 'Active blocks') }}</dt><dd>{{ summary.activeBlocks }}</dd></div>
      </dl>
      <dl class="nr-honeypot-status">
        <div><dt>{{ t('configured', 'Configured mode') }}</dt><dd>{{ codeLabel(summary.health.configuredMode) }}</dd></div>
        <div><dt>{{ t('effective', 'Effective mode') }}</dt><dd>{{ codeLabel(summary.health.effectiveMode) }}</dd></div>
        <div><dt>Cloudflare</dt><dd>{{ codeLabel(summary.health.cloudflare) }}<small v-if="summary.health.cloudflareList === 'LIST_READY' && summary.health.cloudflare !== 'READY'">{{ codeLabel(summary.health.cloudflareList) }}</small></dd></div>
        <div><dt>{{ t('proxy', 'Trusted proxy') }}</dt><dd>{{ summary.health.proxyVerified ? t('verified', 'Verified') : t('unverified', 'Unverified') }}</dd></div>
        <div><dt>Discord</dt><dd>{{ codeLabel(summary.health.discord) }}</dd></div>
        <div><dt>{{ t('storage', 'Storage') }}</dt><dd>{{ codeLabel(summary.health.storage ? 'OK' : 'STORAGE_UNAVAILABLE') }}</dd></div>
        <div v-if="summary.health.reason"><dt>{{ t('degraded', 'Current issue') }}</dt><dd>{{ codeLabel(summary.health.reason) }}</dd></div>
        <div v-if="summary.health.lastError"><dt>{{ t('last_error', 'Last error') }}</dt><dd>{{ codeLabel(summary.health.lastError) }}</dd></div>
        <div v-if="summary.health.dropped"><dt>{{ t('dropped', 'Dropped observations') }}</dt><dd>{{ summary.health.dropped }}</dd></div>
      </dl>
      <section v-if="summary.health.storage" class="nr-honeypot-section">
        <header class="nr-honeypot-row">
          <h2>{{ t('trend', 'Detection trend') }}</h2>
          <label>{{ t('period', 'Period') }}
            <select v-model="trendRange">
              <option value="24h">{{ t('last_24h', 'Last 24 hours') }}</option>
              <option value="7d">{{ t('last_7d', 'Last 7 days') }}</option>
              <option value="30d">{{ t('last_30d', 'Last 30 days') }}</option>
            </select>
          </label>
        </header>
        <ol class="nr-honeypot-chart" :aria-label="t('trend', 'Detection trend')">
          <li v-for="slot in trend" :key="slot.time" :title="formatTime(slot.time) + ' · ' + slot.count">
            <span :style="{ height: slot.percent + '%' }" />
            <span class="nr-honeypot-visually-hidden">{{ formatTime(slot.time) }} · {{ slot.count }}</span>
          </li>
        </ol>
        <div class="nr-honeypot-row nr-honeypot-axis"><time>{{ formatTime(trend[0]!.time) }}</time><time>{{ formatTime(trend[trend.length - 1]!.time) }}</time></div>
      </section>
      <div class="nr-honeypot-columns">
        <section v-for="key in (['rules', 'sources'] as const)" :key="key" class="nr-honeypot-section">
          <h2>{{ key === 'rules' ? t('top_rules', 'Top rules · 30 days') : t('top_sources', 'Top sources · 30 days') }}</h2>
          <p v-if="!summary[key]?.length">{{ t('empty', 'No records') }}</p>
          <ul class="nr-honeypot-list"><li v-for="item in summary[key]" :key="item.label"><code>{{ key === 'rules' ? codeLabel(item.label) : item.label }}</code><strong>{{ item.count }}</strong></li></ul>
        </section>
      </div>
    </template>

    <section v-else-if="view === 'events'" class="nr-honeypot-section">
      <form class="nr-honeypot-row" @submit.prevent="page(0)">
        <label>{{ t('ip', 'Source IP') }} <input v-model="ip" maxlength="45" placeholder="IPv4 / IPv6"></label>
        <label>{{ t('rule', 'Rule') }}
          <select v-model="rule"><option value="">{{ t('all_rules', 'All rules') }}</option>
            <option v-for="(_, key) in form?.rules" :key="key" :value="key">{{ codeLabel(key) }}</option>
          </select>
        </label>
        <label>{{ t('from', 'From') }} <input v-model="from" type="datetime-local"></label>
        <label>{{ t('to', 'To') }} <input v-model="to" type="datetime-local"></label>
        <button class="nr-button is-primary" :disabled="busy">{{ t('filter', 'Apply filters') }}</button>
        <a class="nr-button is-secondary" :href="url('events-csv', eventFilters)">{{ t('export', 'Export CSV') }}</a>
      </form>
      <div class="nr-honeypot-table">
        <table>
          <thead><tr><th>{{ t('time', 'Time') }}</th><th>IP</th><th>{{ t('method', 'Method') }}</th><th>{{ t('path', 'Path') }}</th><th>{{ t('rule', 'Rule') }}</th><th>{{ t('score', 'Score') }}</th><th>{{ t('total', 'Total') }}</th><th>{{ t('status', 'Status') }}</th></tr></thead>
          <tbody>
            <tr v-for="event in events" :key="event.id">
              <td>{{ formatTime(event.occurred) }}</td><td><code>{{ event.ip }}</code><small v-if="!event.verified">{{ t('unverified', 'Unverified') }}</small><small v-if="event.dropListed">Spamhaus DROP</small></td>
              <td>{{ event.method }}</td><td><code>{{ event.path }}</code></td><td>{{ codeLabel(event.rule) }}</td>
              <td>{{ event.score }}</td><td>{{ event.total }}</td><td>{{ codeLabel(event.action) }}</td>
            </tr>
            <tr v-if="!events.length"><td colspan="8">{{ t('empty', 'No records') }}</td></tr>
          </tbody>
        </table>
      </div>
    </section>

    <section v-else-if="view === 'blocks'" class="nr-honeypot-section">
      <form class="nr-honeypot-row" @submit.prevent="submit('block', { ip: blockIp.trim(), durationSeconds: blockDuration })">
        <label>{{ t('ip', 'Source IP') }} <input v-model="blockIp" required maxlength="45" placeholder="IPv4 / IPv6"></label>
        <label>{{ t('seconds', 'Duration (seconds)') }} <input v-model.number="blockDuration" type="number" required min="60" max="2592000"></label>
        <button class="nr-button is-primary" :disabled="busy || summary?.health.effectiveMode !== 'enforce'">{{ t('add_block', 'Block IP') }}</button>
        <button class="nr-button is-secondary" type="button" :disabled="busy" @click="submit('sync')">{{ t('sync', 'Sync Cloudflare') }}</button>
        <a class="nr-button is-secondary" :href="url('blocks-csv')">{{ t('export', 'Export CSV') }}</a>
      </form>
      <form v-if="pendingRemoval" class="nr-honeypot-row nr-honeypot-confirm"
        @submit.prevent="submit('unblock', { id: pendingRemoval.id })">
        <p>{{ t('confirm_unblock', 'Remove the managed block for') }} <code>{{ pendingRemoval.ip }}</code>?</p>
        <button class="nr-button is-primary" :disabled="busy">{{ t('unblock', 'Unblock') }}</button>
        <button class="nr-button is-secondary" type="button" :disabled="busy" @click="pendingRemoval = undefined">{{ t('cancel', 'Cancel') }}</button>
      </form>
      <div class="nr-honeypot-table">
        <table>
          <thead><tr><th>IP</th><th>{{ t('status', 'Status') }}</th><th>{{ t('source', 'Created by') }}</th><th>{{ t('rule', 'Rule') }}</th><th>{{ t('created', 'Created') }}</th><th>{{ t('expires', 'Expires') }}</th><th>Cloudflare</th><th>{{ t('actions', 'Actions') }}</th></tr></thead>
          <tbody>
            <tr v-for="block in blocks" :key="block.id">
              <td><code>{{ block.ip }}</code></td><td><span class="nr-honeypot-block-state" :data-state="block.state">{{ codeLabel(block.state) }}</span></td><td>{{ codeLabel(block.source) }}</td>
              <td>{{ codeLabel(block.reason) }} <small v-if="block.eventId">#{{ block.eventId }}</small></td>
              <td>{{ formatTime(block.created) }}</td><td>{{ block.expires ? formatTime(block.expires) : t('permanent', 'Permanent') }}</td>
              <td><code>{{ block.remoteId || '—' }}</code></td>
              <td><button v-if="block.canRemove" class="nr-button is-secondary" type="button" :disabled="busy" @click="pendingRemoval = block">{{ t('unblock', 'Unblock') }}</button></td>
            </tr>
            <tr v-if="!blocks.length"><td colspan="8">{{ t('empty', 'No records') }}</td></tr>
          </tbody>
        </table>
      </div>
    </section>

    <div v-if="view === 'events' || view === 'blocks'" class="nr-honeypot-row nr-honeypot-pagination">
      <button class="nr-button is-secondary" type="button" :disabled="busy || offset === 0" @click="page(offset - pageSize)">{{ t('previous', 'Previous') }}</button>
      <button class="nr-button is-secondary" type="button" :disabled="busy || !hasMore" @click="page(offset + pageSize)">{{ t('next', 'Next') }}</button>
    </div>

    <section v-if="view === 'whitelist'" class="nr-honeypot-section">
      <form class="nr-honeypot-row" @submit.prevent="submit('whitelist-add', { network: network.trim(), removeManaged })">
        <label>{{ t('network', 'IP or CIDR') }} <input v-model="network" maxlength="50" required placeholder="IPv4 / IPv6 / CIDR"></label>
        <label class="nr-honeypot-check"><input v-model="removeManaged" type="checkbox"> {{ t('remove_managed', 'Remove existing Honeypot blocks in this range') }}</label>
        <button class="nr-button is-primary" :disabled="busy">{{ t('add', 'Add') }}</button>
      </form>
      <ul class="nr-honeypot-list"><li v-for="item in summary?.whitelist" :key="item"><code>{{ item }}</code>
        <button class="nr-button is-secondary" type="button" :disabled="busy" @click="submit('whitelist-remove', { network: item })">{{ t('remove', 'Remove') }}</button>
      </li></ul>
      <p v-if="!summary?.whitelist?.length">{{ t('empty', 'No records') }}</p>
    </section>

    <section v-if="view === 'settings' && form" class="nr-honeypot-section">
      <form @submit.prevent="submit('settings', form)">
        <div class="nr-honeypot-row">
          <label>{{ t('configured', 'Configured mode') }}
            <select v-model="form.mode"><option v-for="mode in ['disabled', 'monitor', 'enforce']" :key="mode" :value="mode">{{ codeLabel(mode) }}</option></select>
          </label>
          <label>{{ t('threshold', 'Risk threshold') }} <input v-model.number="form.threshold" required type="number" min="30" max="1000"></label>
          <label>{{ t('seconds', 'Duration (seconds)') }} <input v-model.number="form.durationSeconds" required type="number" min="60" max="2592000"></label>
          <label>{{ t('channel', 'Discord channel ID') }} <input v-model="form.channel" inputmode="numeric" maxlength="20" pattern="[1-9][0-9]{0,19}"></label>
        </div>
        <fieldset class="nr-honeypot-rules">
          <legend>{{ t('rules', 'Detection rules') }}</legend>
          <label v-for="(_, key) in form.rules" :key="key" class="nr-honeypot-check"><input v-model="form.rules[key]" type="checkbox"> {{ codeLabel(key) }}</label>
        </fieldset>
        <div class="nr-honeypot-row">
          <button class="nr-button is-primary" :disabled="busy">{{ t('save', 'Save settings') }}</button>
          <button class="nr-button is-secondary" type="button" :disabled="busy" @click="submit('reload')">{{ t('reload', 'Reload YAML') }}</button>
          <button class="nr-button is-secondary" type="button" :disabled="busy" @click="submit('test-cloudflare')">{{ t('test_cloudflare', 'Test Cloudflare connection') }}</button>
          <button class="nr-button is-secondary" type="button" :disabled="busy" @click="submit('test-notification')">{{ t('test_discord', 'Send test Discord notice') }}</button>
        </div>
      </form>
    </section>
  </div>
</template>

<style scoped>
.nr-honeypot { display: grid; gap: 1.25rem; min-width: 0; }
.nr-honeypot :is(h1, h2, dl, dd, p) { margin: 0; }
.nr-honeypot-head { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; gap: .85rem; }
.nr-honeypot-head h1 { font-size: clamp(1.55rem, 3vw, 2.2rem); line-height: 1.15; }
.nr-honeypot-head p { margin-top: .35rem; color: var(--nr-muted); font-size: .875rem; line-height: 1.5; }
.nr-honeypot-nav, .nr-honeypot-row { display: flex; gap: .65rem; align-items: end; flex-wrap: wrap; }
.nr-honeypot-nav { gap: .15rem .5rem; border-bottom: 1px solid var(--nr-line-strong); }
.nr-honeypot-nav .nr-button { border: 0; border-bottom: 2px solid transparent; color: var(--nr-muted); }
.nr-honeypot-nav .nr-button[aria-current] { border-bottom-color: var(--nr-accent); color: var(--nr-ink); background: var(--nr-paper-raised); }
.nr-honeypot-feedback, .nr-honeypot-confirm { padding: .7rem .9rem; border-left: 2px solid var(--nr-accent); background: var(--nr-paper-deep); }
.nr-honeypot-feedback.is-error { border-color: var(--nr-red); }
.nr-honeypot-confirm { align-items: center; }
.nr-honeypot-status { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(10rem, 100%), 1fr)); gap: 1px; border: 1px solid var(--nr-line); background: var(--nr-line); }
.nr-honeypot-status > div { min-width: 0; padding: .8rem 1rem; background: var(--nr-paper-raised); overflow-wrap: anywhere; }
.nr-honeypot-status dt, .nr-honeypot label, .nr-honeypot-axis, .nr-honeypot-table small { color: var(--nr-muted); font-size: .83rem; }
.nr-honeypot-status dd { font-weight: 650; margin-top: .3rem; }
.nr-honeypot-status small { display: block; color: var(--nr-muted); }
.nr-honeypot-counts { grid-template-columns: repeat(3, minmax(0, 1fr)); }
.nr-honeypot-counts dd { font-size: 1.8rem; font-variant-numeric: tabular-nums; }
.nr-honeypot h2 { font-size: 1rem; }
.nr-honeypot-section { display: grid; gap: 1rem; min-width: 0; padding: clamp(.75rem, 2vw, 1.35rem); border: 1px solid var(--nr-line); background: var(--nr-paper-raised); }
.nr-honeypot-columns { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(18rem, 100%), 1fr)); gap: 1.5rem; align-items: start; }
.nr-honeypot-chart { padding: 0; margin: 0; list-style: none; height: 8rem; display: flex; gap: .2rem; align-items: stretch; border-bottom: 1px solid var(--nr-line-strong); }
.nr-honeypot-chart li { position: relative; flex: 1; display: flex; align-items: end; }
.nr-honeypot-chart li > span:first-child { width: 100%; background: var(--nr-accent); }
.nr-honeypot-axis { justify-content: space-between; }
.nr-honeypot-visually-hidden { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); white-space: nowrap; }
.nr-honeypot-list { margin: 0; padding: 0; list-style: none; }
.nr-honeypot-list li { display: flex; gap: 1rem; justify-content: space-between; align-items: center; padding: .55rem 0; border-bottom: 1px solid var(--nr-line); overflow-wrap: anywhere; }
.nr-honeypot form { display: grid; gap: 1rem; }
.nr-honeypot form.nr-honeypot-row { display: flex; }
.nr-honeypot label { display: grid; min-width: 0; max-width: 100%; gap: .3rem; }
.nr-honeypot label.nr-honeypot-check { display: flex; align-items: center; }
.nr-honeypot :is(input:not([type=checkbox]), select) { min-width: 0; min-height: 2.75rem; padding: .55rem; color: var(--nr-ink); font: inherit; background: var(--nr-paper); border: 1px solid var(--nr-line-strong); }
.nr-honeypot input[type=checkbox] { accent-color: var(--nr-accent); }
.nr-honeypot-rules { display: flex; min-width: 0; flex-wrap: wrap; gap: .6rem 1.2rem; border: 1px solid var(--nr-line); }
.nr-honeypot-table { overflow: auto; border: 1px solid var(--nr-line); background: var(--nr-paper); }
.nr-honeypot-table table { width: 100%; border-collapse: collapse; white-space: nowrap; text-align: left; font-size: .88rem; }
.nr-honeypot-table :is(th, td) { padding: .65rem .85rem; border-bottom: 1px solid var(--nr-line); }
.nr-honeypot-table th { background: var(--nr-paper-deep); color: var(--nr-muted); }
.nr-honeypot-table tbody tr:last-child td { border-bottom: 0; }
.nr-honeypot-table small { display: block; }
.nr-honeypot-block-state { display: inline-flex; align-items: center; gap: .4rem; }
.nr-honeypot-block-state::before { content: ''; width: .42rem; height: .42rem; border-radius: 50%; background: var(--nr-muted); }
.nr-honeypot-block-state[data-state="active"]::before { background: var(--nr-red); }
.nr-honeypot-block-state[data-state="pending"]::before,
.nr-honeypot-block-state[data-state="removing"]::before { background: var(--nr-blue); }
.nr-honeypot-block-state[data-state="removed"]::before { background: var(--nr-green); }
.nr-honeypot-pagination { justify-content: flex-end; }
@media (max-width: 36rem) {
  .nr-honeypot-head { grid-template-columns: minmax(0, 1fr); justify-items: start; }
  .nr-honeypot-counts > div { padding: .65rem .5rem; }
}
</style>

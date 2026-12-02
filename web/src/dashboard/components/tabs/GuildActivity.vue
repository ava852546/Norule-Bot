<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { dashboardApi, dashboardDownload } from '../../composables/useDashboardApi'
import { dashboardErrorMessage, useDashboardRefresh } from '../../composables/useDashboardRefresh'
import { useDashboard } from '../../composables/useDashboard'
import type { ActivityCounts, GuildActivityReport } from '../../types/dashboard'

const dashboard = useDashboard()
const { t } = dashboard.i18n
const days = ref(90)
const report = ref<GuildActivityReport | null>(null)
const loading = ref(false)
const failed = ref('')
const exportFailed = ref('')
const exportRequest = ref<AbortController | null>(null)
const trend = ref<'activeMembers' | 'membership'>('activeMembers')
const hourMetric = ref<keyof ActivityCounts>('messages')
const channelMetric = ref<'messages' | 'voiceMillis'>('messages')

const labels = computed(() => ({
  activeMembers: t('analytics_active_members', '活躍人數'),
  messages: t('analytics_messages', '訊息數'),
  voiceMillis: t('analytics_voice', '語音時長'),
  musicPlays: t('analytics_music', '音樂播放次數'),
  joined: t('analytics_joined', '加入'),
  left: t('analytics_left', '退出'),
  day7: t('analytics_day7', '7 日留存'),
  day30: t('analytics_day30', '30 日留存'),
}))
const metrics: Array<keyof ActivityCounts> = ['activeMembers', 'messages', 'voiceMillis', 'musicPlays']
const guildId = computed(() => dashboard.state.selectedGuildId)
const reportUrl = computed(() => `/api/guild/${encodeURIComponent(guildId.value)}/analytics?days=${days.value}`)
const number = computed(() => new Intl.NumberFormat(dashboard.i18n.state.language))
const percent = computed(() => new Intl.NumberFormat(dashboard.i18n.state.language, {
  style: 'percent', maximumFractionDigits: 1,
}))

const loadedUrl = ref('')
let currentRequest: AbortController | undefined
const exportUrl = computed(() => reportUrl.value + '&format=csv')

async function load(fresh = false) {
  if (!guildId.value) return
  currentRequest?.abort()
  const request = new AbortController()
  currentRequest = request
  const url = reportUrl.value
  failed.value = ''
  loading.value = true
  try {
    const result = await dashboardApi<GuildActivityReport>(url, { signal: request.signal, fresh })
    if (!request.signal.aborted) {
      report.value = result
      loadedUrl.value = url
    }
  } catch (error) {
    if (!request.signal.aborted) failed.value = dashboardErrorMessage(error,
      t('analytics_load_failed', '目前無法載入活動資料，請稍後重新載入。'))
  } finally {
    if (currentRequest === request) loading.value = false
  }
}

watch(reportUrl, (_url, old) => {
  currentRequest?.abort()
  exportRequest.value?.abort()
  exportFailed.value = ''
  if (old && old.split('?')[0] !== reportUrl.value.split('?')[0]) {
    report.value = null
    loadedUrl.value = ''
  }
  void load()
}, { immediate: true, flush: 'sync' })

const refresh = useDashboardRefresh({
  key: () => 'activity:' + guildId.value,
  requests: () => [reportUrl.value],
  busy: () => loading.value,
  refresh: () => load(true),
})
const csv = useDashboardRefresh({
  key: () => 'activity-export:' + guildId.value,
  requests: () => [exportUrl.value],
  busy: () => exportRequest.value !== null,
  refresh: download,
  cooldownMs: 0,
})

onBeforeUnmount(() => {
  currentRequest?.abort()
  exportRequest.value?.abort()
})

const dailyPeak = computed(() => Math.max(0, ...(report.value?.daily ?? []).map((day) =>
  trend.value === 'membership' ? Math.max(day.joined, day.left) : day.activeMembers,
)))
const hourPeak = computed(() => Math.max(0, ...(report.value?.hourly ?? []).map((hour) => hour[hourMetric.value])))
const popularChannels = computed(() => (report.value?.channels ?? [])
  .filter((channel) => channel[channelMetric.value] > 0)
  .sort((a, b) => b[channelMetric.value] - a[channelMetric.value] || a.name.localeCompare(b.name))
  .slice(0, 10))
const cohorts = computed(() => (report.value?.daily ?? []).filter((day) => day.joined > 0))
const retention = computed(() => cohorts.value.reduce((total, day) => ({
  eligible7: total.eligible7 + day.eligible7,
  retained7: total.retained7 + day.retained7,
  eligible30: total.eligible30 + day.eligible30,
  retained30: total.retained30 + day.retained30,
}), { eligible7: 0, retained7: 0, eligible30: 0, retained30: 0 }))

function barHeight(value: number, peak: number) {
  return peak > 0 ? `${value / peak * 100}%` : '0%'
}

function hourLabel(hour: number) {
  return `${String(hour).padStart(2, '0')}:00`
}

function metricValue(metric: keyof ActivityCounts, value: number) {
  if (metric !== 'voiceMillis') return number.value.format(value)
  if (value < 60_000) {
    return t('analytics_seconds', '{seconds} 秒', { seconds: number.value.format(Math.ceil(value / 1000)) })
  }
  const minutes = Math.floor(value / 60_000)
  return t('analytics_duration', '{hours} 小時 {minutes} 分', {
    hours: number.value.format(Math.floor(minutes / 60)),
    minutes: number.value.format(minutes % 60),
  })
}

function retentionRate(retained: number, eligible: number) {
  if (eligible === 0) return t('analytics_no_cohort', '觀察期未滿或沒有新成員')
  return `${percent.value.format(retained / eligible)} (${number.value.format(retained)} / ${number.value.format(eligible)})`
}

async function download() {
  const lastDay = report.value?.daily.at(-1)?.date
  if (!lastDay || exportRequest.value || loadedUrl.value !== reportUrl.value) return
  const request = new AbortController()
  exportRequest.value = request
  exportFailed.value = ''
  try {
    await dashboardDownload(exportUrl.value, ['activity', guildId.value, lastDay].join('-') + '.csv', request.signal)
  } catch (error) {
    if (!request.signal.aborted) exportFailed.value = dashboardErrorMessage(error,
      t('analytics_export_failed', 'CSV 匯出失敗，請再試一次。'))
  } finally {
    if (exportRequest.value === request) exportRequest.value = null
  }
}
</script>

<template>
  <div class="activity-report">
    <div class="activity-toolbar">
      <label class="nr-field">
        <span>{{ t('analytics_period', '統計期間') }}</span>
        <select v-model.number="days">
          <option v-for="period in [7, 30, 90]" :key="period" :value="period">
            {{ t('analytics_range_days', '最近 {days} 天', { days: period }) }}
          </option>
        </select>
      </label>
      <button type="button" class="nr-button is-secondary" :disabled="refresh.disabled.value" @click="refresh.run">
        {{ refresh.label(t('dashboard_reload_section', '重新載入')) }}
      </button>
      <button type="button" class="nr-button is-primary" :disabled="!report || loading || loadedUrl !== reportUrl || csv.disabled.value" @click="csv.run">
        {{ csv.label(t('analytics_export', '匯出 CSV')) }}
      </button>
    </div>
    <p v-if="exportFailed" role="alert">{{ exportFailed }}</p>
    <p v-if="loading" role="status">{{ t('analytics_loading', '正在載入活動資料…') }}</p>
    <p v-if="failed" role="alert">{{ failed }}</p>
    <p v-if="report && loadedUrl !== reportUrl" role="status">{{ t('dashboard_previous_result', '目前顯示上一次成功載入的報表。') }}</p>

    <template v-if="report">
      <p class="activity-note">
        {{ t('analytics_coverage', '以 {timezone} 統計，包含今天的部分資料。歷史訊息可回溯，其他指標自啟用後開始累計。', { timezone: report.timezone }) }}
      </p>

      <section class="activity-section">
        <header class="activity-section-head">
          <h2>{{ t('analytics_daily', '每日活動與成員趨勢') }}</h2>
          <label class="nr-field">
            <span>{{ t('analytics_metric', '指標') }}</span>
            <select v-model="trend">
              <option value="activeMembers">{{ labels.activeMembers }}</option>
              <option value="membership">{{ t('analytics_member_trend', '成員加入與退出') }}</option>
            </select>
          </label>
        </header>
        <p class="activity-note">{{ t('analytics_active_definition', '每天將發訊息、使用語音或點播並開始播放的成員合併去重。') }}</p>
        <div class="activity-scroll">
          <div class="activity-bars" :style="{ '--bar-columns': report.daily.length }" aria-hidden="true">
            <div v-for="day in report.daily" :key="day.date" class="activity-bar">
              <template v-if="trend === 'membership'">
                <span class="is-join" :style="{ height: barHeight(day.joined, dailyPeak) }" :title="`${day.date} · ${labels.joined} ${number.format(day.joined)}`" />
                <span class="is-leave" :style="{ height: barHeight(day.left, dailyPeak) }" :title="`${day.date} · ${labels.left} ${number.format(day.left)}`" />
              </template>
              <span v-else :style="{ height: barHeight(day.activeMembers, dailyPeak) }" :title="`${day.date} · ${number.format(day.activeMembers)}`" />
            </div>
          </div>
        </div>
        <div class="activity-axis" aria-hidden="true"><span>{{ report.daily[0]?.date }}</span><span>{{ report.daily.at(-1)?.date }}</span></div>
        <p v-if="trend === 'membership'" class="activity-legend">
          <span><i class="is-join" />{{ labels.joined }}</span>
          <span><i class="is-leave" />{{ labels.left }}</span>
        </p>
        <details>
          <summary>{{ t('analytics_view_daily', '查看每日明細') }}</summary>
          <div class="activity-scroll">
            <table>
              <thead><tr>
                <th scope="col">{{ t('analytics_date', '日期') }}</th>
                <th v-for="metric in metrics" :key="metric" scope="col">{{ labels[metric] }}</th>
                <th scope="col">{{ labels.joined }}</th><th scope="col">{{ labels.left }}</th>
              </tr></thead>
              <tbody>
                <tr v-for="day in report.daily" :key="day.date">
                  <th scope="row">{{ day.date }}</th>
                  <td v-for="metric in metrics" :key="metric">{{ metricValue(metric, day[metric]) }}</td>
                  <td>{{ number.format(day.joined) }}</td><td>{{ number.format(day.left) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </details>
      </section>

      <div class="activity-columns">
        <section class="activity-section">
          <header class="activity-section-head">
            <h2>{{ t('analytics_peak_hours', '活躍時段') }}</h2>
            <label class="nr-field">
              <span>{{ t('analytics_metric', '指標') }}</span>
              <select v-model="hourMetric">
                <option v-for="metric in metrics" :key="metric" :value="metric">{{ labels[metric] }}</option>
              </select>
            </label>
          </header>
          <p class="activity-note">{{ t('analytics_hour_definition', '合併期間內相同鐘點的活動，活躍人數按該鐘點去重。') }}</p>
          <div class="activity-bars is-hourly" aria-hidden="true">
            <div v-for="hour in report.hourly" :key="hour.hour" class="activity-bar">
              <span :style="{ height: barHeight(hour[hourMetric], hourPeak) }" :title="`${hourLabel(hour.hour)} · ${metricValue(hourMetric, hour[hourMetric])}`" />
            </div>
          </div>
          <div class="activity-axis" aria-hidden="true"><span>00:00</span><span>06:00</span><span>12:00</span><span>18:00</span><span>23:00</span></div>
          <details>
            <summary>{{ t('analytics_view_hourly', '查看各時段明細') }}</summary>
            <div class="activity-scroll">
              <table>
                <thead><tr><th scope="col">{{ report.timezone }}</th><th scope="col">{{ labels[hourMetric] }}</th></tr></thead>
                <tbody>
                  <tr v-for="hour in report.hourly" :key="hour.hour">
                    <th scope="row">{{ hourLabel(hour.hour) }}</th><td>{{ metricValue(hourMetric, hour[hourMetric]) }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </details>
        </section>

        <section class="activity-section">
          <header class="activity-section-head">
            <h2>{{ t('analytics_popular_channels', '熱門頻道') }}</h2>
            <label class="nr-field">
              <span>{{ t('analytics_metric', '指標') }}</span>
              <select v-model="channelMetric">
                <option value="messages">{{ labels.messages }}</option>
                <option value="voiceMillis">{{ labels.voiceMillis }}</option>
              </select>
            </label>
          </header>
          <p v-if="popularChannels.length === 0" class="activity-note">{{ t('analytics_empty_channels', '這段期間內沒有可顯示的頻道活動。') }}</p>
          <table v-else>
            <thead><tr>
              <th scope="col">{{ t('analytics_channel', '頻道') }}</th><th scope="col">{{ labels[channelMetric] }}</th>
            </tr></thead>
            <tbody>
              <tr v-for="channel in popularChannels" :key="channel.id">
                <th scope="row">{{ channel.name }}</th><td>{{ metricValue(channelMetric, channel[channelMetric]) }}</td>
              </tr>
            </tbody>
          </table>
        </section>
      </div>

      <section class="activity-section">
        <header class="activity-section-head"><h2>{{ t('analytics_retention', '成員留存') }}</h2></header>
        <p class="activity-note">
          {{ t('analytics_retention_definition', '按加入日分組，計算加入滿 7 或 30 天時仍留在伺服器的比例。以 Bot 收到的成員事件為準，觀察期未滿的成員不列入比例。') }}
        </p>
        <dl class="activity-retention">
          <div><dt>{{ labels.day7 }}</dt><dd>{{ retentionRate(retention.retained7, retention.eligible7) }}</dd></div>
          <div><dt>{{ labels.day30 }}</dt><dd>{{ retentionRate(retention.retained30, retention.eligible30) }}</dd></div>
        </dl>
        <details v-if="cohorts.length">
          <summary>{{ t('analytics_view_cohorts', '依加入日查看留存') }}</summary>
          <div class="activity-scroll">
            <table>
              <thead><tr><th scope="col">{{ t('analytics_date', '日期') }}</th><th scope="col">{{ labels.joined }}</th><th scope="col">{{ labels.day7 }}</th><th scope="col">{{ labels.day30 }}</th></tr></thead>
              <tbody>
                <tr v-for="day in cohorts" :key="day.date">
                  <th scope="row">{{ day.date }}</th><td>{{ number.format(day.joined) }}</td>
                  <td>{{ retentionRate(day.retained7, day.eligible7) }}</td><td>{{ retentionRate(day.retained30, day.eligible30) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </details>
      </section>
    </template>
  </div>
</template>

<style scoped>
.activity-report { display: grid; gap: 1.5rem; }
.activity-toolbar { display: flex; align-items: end; flex-wrap: wrap; gap: .75rem; }
.activity-toolbar .nr-button { min-height: 2.9rem; }
.activity-columns { display: grid; grid-template-columns: minmax(0, 3fr) minmax(0, 2fr); gap: 2rem; }
.activity-section { min-width: 0; border-top: 2px solid var(--nr-line-strong); padding-top: 1rem; }
.activity-section-head { display: flex; justify-content: space-between; align-items: start; gap: .75rem; flex-wrap: wrap; }
.activity-section h2 { margin: 0; font-family: var(--nr-display); font-size: 1.3rem; }
.activity-note { color: var(--nr-muted); font-size: .84rem; line-height: 1.55; margin: .5rem 0 .9rem; }
.activity-scroll { overflow: auto; }
.activity-bars { display: grid; grid-template-columns: repeat(var(--bar-columns), minmax(2px, 1fr)); gap: 2px; height: 9rem; border-bottom: 1px solid var(--nr-line-strong); background: var(--nr-paper-raised); }
.activity-bars.is-hourly { --bar-columns: 24; height: 7rem; }
.activity-bar { display: flex; align-items: end; justify-content: center; width: 100%; }
.activity-bar span { flex: 1; max-width: 2.25rem; background: var(--nr-accent); }
.activity-axis, .activity-legend { display: flex; justify-content: space-between; gap: .25rem; font: .72rem var(--nr-mono); color: var(--nr-muted); margin: .5rem 0; }
.activity-legend { justify-content: flex-start; gap: 1rem; }
.activity-legend i { display: inline-block; width: .6rem; height: .6rem; margin-right: .35rem; }
.activity-bar .is-join, .activity-legend .is-join { background: var(--nr-green); }
.activity-bar .is-leave, .activity-legend .is-leave { background: var(--nr-red); }
details { margin-top: 1rem; }
summary { width: fit-content; color: var(--nr-blue); cursor: pointer; }
table { width: 100%; border-collapse: collapse; font-size: .84rem; margin-top: .75rem; font-variant-numeric: tabular-nums; }
th, td { text-align: right; padding: .55rem .45rem; border-bottom: 1px solid var(--nr-line); white-space: nowrap; }
th:first-child { text-align: left; }
tbody th { font-weight: 500; white-space: normal; overflow-wrap: anywhere; }
thead th { color: var(--nr-muted); font-weight: 650; }
.activity-retention { display: flex; flex-wrap: wrap; column-gap: 2rem; row-gap: .75rem; }
.activity-retention dt { color: var(--nr-muted); }
.activity-retention dd { margin: .25rem 0 0; font: 1.1rem var(--nr-display); font-variant-numeric: tabular-nums; }
@media (max-width: 900px) { .activity-columns { grid-template-columns: minmax(0, 1fr); } }
</style>

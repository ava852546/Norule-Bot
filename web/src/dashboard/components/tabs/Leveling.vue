<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { DashboardApiError, dashboardApi } from '../../composables/useDashboardApi'
import { useDashboard } from '../../composables/useDashboard'
import type { LevelingAudit, LevelingBoard, LevelingMember, LevelingReward, LevelingSettings, LevelingSummary } from '../../types/leveling'

const dashboard = useDashboard()
const { t } = dashboard.i18n
const views = ['overview', 'rules', 'rewards', 'leaderboard', 'members', 'notifications', 'appearance', 'multipliers', 'data'] as const
type View = typeof views[number]
type Request = <T>(path: string, options?: RequestInit) => Promise<T>
const view = ref<View>('overview')
const form = ref<LevelingSettings>()
const summary = ref<LevelingSummary>()
const board = ref<LevelingBoard>()
const rewards = ref<LevelingReward[]>([])
const audits = ref<LevelingAudit[]>([])
const members = ref<LevelingMember[]>([])
const busy = ref(false)
const status = ref('')
const failed = ref(false)
const boardType = ref('TOTAL')
const boardSearch = ref('')
const period = ref('ALL')
const search = ref('')
const selected = ref<LevelingMember>()
const operation = ref<'ADD' | 'REMOVE' | 'SET' | 'RESET'>('ADD')
const amount = ref(0)
const rewardRole = ref('')
const rewardLevel = ref(1)
const importFile = ref<File>()
const importRevision = ref('')
const savedFormula = ref('')
let currentRequest: AbortController | undefined

const base = computed(() => `/api/guild/${encodeURIComponent(dashboard.state.selectedGuildId)}/leveling`)
const number = computed(() => new Intl.NumberFormat(dashboard.i18n.state.language))
const today = computed(() => summary.value?.days.find(day => day.day === summary.value?.today))
const dailyPeak = computed(() => Math.max(1, ...(summary.value?.days ?? []).map(day => Math.max(day.textXp, day.voiceXp))))
const channels = computed(() => [...dashboard.state.textChannels, ...dashboard.state.voiceChannels])
const boardPages = computed(() => board.value ? Math.max(1, Math.ceil(board.value.total / board.value.pageSize)) : 1)
const noticePreview = computed(() => {
  const template = form.value?.notification.template || t('leveling_notice_default', '恭喜 {user}！你已升到 Lv. {level}。')
  const values: Record<string, string> = {
    user: dashboard.state.user?.username ?? 'Discord', username: dashboard.state.user?.username ?? 'Discord',
    level: '10', old_level: '9', xp: '4,925', rank: '3', role: '—', server: dashboard.selectedGuild.value?.name ?? 'Discord',
  }
  return template.replace(/\{([a-z_]+)\}/g, (match, key: string) => values[key] ?? match)
})
const noticeColor = computed(() => `#${(form.value?.notification.color ?? 0x2b9d8f).toString(16).padStart(6, '0')}`)
const excludedMembers = computed({
  get: () => form.value?.options.leaderboardExcludedMembers.join('\n') ?? '',
  set: (value: string) => {
    if (form.value) form.value.options.leaderboardExcludedMembers = value.trim().split(/[\s,]+/).filter(Boolean)
  },
})

function label(key: string, fallback = '') {
  return t(`leveling_${key}`, fallback)
}

const viewLabels = computed(() => ({
  overview: label('overview', '總覽'), rules: label('rules', 'XP 規則'), rewards: label('rewards', '等級獎勵'),
  leaderboard: label('leaderboard', '排行榜'), members: label('members', '成員'),
  notifications: label('notifications', '升級通知'), data: label('data', '資料與紀錄'),
  appearance: label('appearance', '等級卡片'), multipliers: label('multipliers', 'XP 加成'),
}))

const multiplierScopes = computed(() => ({
  SERVER: label('boost_server', '全伺服器'), ROLE: label('boost_role', '身分組'),
  CHANNEL: label('boost_channel', '文字頻道'), VOICE_CHANNEL: label('boost_voice', '語音頻道'),
  WEEKEND: label('boost_weekend', '週末'), SCHEDULED: label('boost_scheduled', '限時活動'),
}))

function hex(value: number) { return `#${value.toString(16).padStart(6, '0')}` }
function color(event: Event) { return Number.parseInt((event.target as HTMLInputElement).value.slice(1), 16) }

function setForm(settings: LevelingSettings) {
  form.value = settings
  savedFormula.value = JSON.stringify(settings.formula)
}

function payload(method: string, data: object): RequestInit {
  return { method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(data) }
}

function format(value: number) { return number.value.format(value) }

function apiError(error: unknown) {
  const code = error instanceof DashboardApiError ? error.code : undefined
  if (code === 'LEVELING_SETTINGS_CHANGED') return label('stale', '設定已更新，請重新載入後再試。')
  if (code === 'LEVELING_CONFIRMATION_REQUIRED') return label('expired', '確認已過期，請重新預覽。')
  if (code === 'LEVELING_MANAGE_ROLES_REQUIRED') return label('role_permission', '這項操作需要管理身分組權限。')
  if (code === 'RATE_LIMITED') return label('rate_limit', '操作過於頻繁，請稍後再試。')
  if (code === 'INVALID_LEVELING_INPUT') return label('invalid', '請檢查輸入值或匯入檔案。')
  return label('failed', '操作失敗，請稍後再試。')
}

async function run(action: (request: Request, signal: AbortSignal) => Promise<void>) {
  if (busy.value || !dashboard.state.selectedGuildId) return
  const controller = new AbortController()
  currentRequest = controller
  const origin = base.value
  const request: Request = async <T,>(path: string, options?: RequestInit) => {
    const result = await dashboardApi<T>(`${origin}${path}`, { ...options, signal: controller.signal })
    if (controller.signal.aborted) throw new DOMException('Aborted', 'AbortError')
    return result
  }
  busy.value = true
  failed.value = false
  status.value = ''
  try {
    await action(request, controller.signal)
  } catch (error) {
    if (!controller.signal.aborted) {
      failed.value = true
      status.value = apiError(error)
    }
  } finally {
    if (currentRequest === controller) busy.value = false
  }
}

async function loadBoard(request: Request, page = 1, target = '') {
  board.value = await request<LevelingBoard>(`/leaderboard?type=${boardType.value}&period=${period.value}&page=${page}${target ? `&userId=${encodeURIComponent(target)}` : ''}`)
  if (target) status.value = board.value.targetRank ? `${label('rank', '排名')} #${format(board.value.targetRank)}` : label('unranked', '這位成員在此範圍沒有排名。')
}

async function loadView(request: Request) {
  if (!form.value) setForm(await request<LevelingSettings>('/settings'))
  if (view.value === 'overview') summary.value = await request<LevelingSummary>('/stats')
  if (view.value === 'leaderboard') await loadBoard(request)
  if (view.value === 'rewards') rewards.value = (await request<{ rewards: LevelingReward[] }>('/rewards')).rewards
  if (view.value === 'data') audits.value = (await request<{ entries: LevelingAudit[] }>('/audit-logs')).entries
}

function open(section: View) {
  view.value = section
  void run(loadView)
}

watch(base, () => {
  currentRequest?.abort()
  currentRequest = undefined
  busy.value = false
  form.value = undefined
  summary.value = undefined
  board.value = undefined
  boardSearch.value = ''
  rewards.value = []
  audits.value = []
  members.value = []
  selected.value = undefined
  rewardRole.value = ''
  search.value = ''
  importFile.value = undefined
  importRevision.value = base.value
  void run(loadView)
}, { immediate: true })
onBeforeUnmount(() => currentRequest?.abort())

function save() {
  void run(async request => {
    const settings = form.value
    if (!settings) return
    let confirmation = ''
    if (JSON.stringify(settings.formula) !== savedFormula.value) {
      const impact = await request<{ token: string; members: number; increases: number; decreases: number }>('/settings/preview',
        payload('POST', { revision: settings.revision, formula: settings.formula }))
      if (!window.confirm(t('leveling_formula_impact', '共 {members} 位成員。{increases} 位升級，{decreases} 位降級。確定套用？', {
        members: format(impact.members), increases: format(impact.increases), decreases: format(impact.decreases),
      }))) return
      confirmation = impact.token
    }
    setForm(await request<LevelingSettings>('/settings', payload('PATCH', { ...settings, confirmation })))
    status.value = label('saved', '已儲存。')
  })
}

function reload() {
  form.value = undefined
  void run(loadView)
}

function selectPage(page: number) { void run(request => loadBoard(request, page)) }

function findRank() { void run(request => loadBoard(request, 1, boardSearch.value.trim())) }

function editReward(roleId = '') {
  void run(async request => {
    if (roleId) {
      await request(`/rewards/${encodeURIComponent(roleId)}`, { method: 'DELETE' })
    } else {
      await request('/rewards', payload('POST', { roleId: rewardRole.value, level: rewardLevel.value }))
      rewardRole.value = ''
    }
    await loadView(request)
    status.value = label('saved', '已儲存。')
  })
}

function findMembers() {
  void run(async request => {
    selected.value = undefined
    members.value = (await request<{ members: LevelingMember[] }>(`/members?q=${encodeURIComponent(search.value.trim())}`)).members
    if (!members.value.length) status.value = label('no_members', '找不到成員。')
  })
}

function adjust() {
  void run(async request => {
    const member = selected.value
    if (!member) return
    if (operation.value === 'RESET' && !window.confirm(label('reset_member', '要永久重設這位成員的 XP 與統計嗎？'))) return
    const updated = await request<LevelingMember>('/xp/adjust', payload('POST', {
      userId: member.userId, operation: operation.value, amount: operation.value === 'RESET' ? 0 : amount.value,
      requestId: window.crypto.randomUUID(),
    }))
    members.value = members.value.map(row => row.userId === updated.userId ? updated : row)
    selected.value = updated
    status.value = label('saved', '已儲存。')
  })
}

function setFile(event: Event) { importFile.value = (event.target as HTMLInputElement).files?.[0] }

function importData() {
  void run(async (request, signal) => {
    const file = importFile.value
    const settings = form.value
    if (!file || !settings) return
    if (file.size > 400_000) throw new DashboardApiError('', 'INVALID_LEVELING_INPUT')
    const data = { content: await file.text(), revision: settings.revision, format: file.name.toLowerCase().endsWith('.json') ? 'json' : 'csv' }
    if (signal.aborted) return
    const preview = await request<{ token: string; members: number }>('/import/preview', payload('POST', data))
    if (!window.confirm(t('leveling_import_impact', '將更新 {members} 位成員的累積 XP。確定匯入？', { members: format(preview.members) }))) return
    await request('/import', payload('POST', { ...data, confirmation: preview.token }))
    setForm(await request<LevelingSettings>('/settings'))
    await loadView(request)
    importFile.value = undefined
    importRevision.value += ':'
    status.value = label('saved', '已儲存。')
  })
}

function olderAudits() {
  const cursor = audits.value.at(-1)?.id
  if (!cursor) return
  void run(async request => {
    const entries = (await request<{ entries: LevelingAudit[] }>(`/audit-logs?before=${cursor}`)).entries
    if (entries.length) audits.value = entries
    else status.value = label('end_audit', '沒有更早的紀錄。')
  })
}
</script>

<template>
  <section class="leveling-workspace" :aria-busy="busy">
    <nav class="leveling-tools" :aria-label="label('title', '等級與經驗值')">
      <button v-for="section in views" :key="section" type="button" class="nr-button"
              :class="{ 'is-primary': view === section }" :aria-current="view === section ? 'page' : undefined"
              :disabled="busy" @click="open(section)">{{ viewLabels[section] }}</button>
      <button type="button" class="nr-button" :disabled="busy" @click="reload">{{ label('reload', '重新載入') }}</button>
    </nav>
    <p v-if="status" :role="failed ? 'alert' : 'status'" class="leveling-status">{{ status }}</p>
    <p v-else-if="busy" role="status" class="leveling-status">{{ label('loading', '處理中…') }}</p>

    <template v-if="form">
      <DashboardSection v-if="view === 'overview' && summary" :title="viewLabels.overview">
        <dl class="leveling-metrics">
          <div><dt>{{ label('participants', '參與成員') }}</dt><dd>{{ format(summary.members) }}</dd></div>
          <div><dt>{{ label('today_xp', '今日獲得 XP') }}</dt><dd>{{ format((today?.textXp ?? 0) + (today?.voiceXp ?? 0)) }}</dd></div>
          <div><dt>{{ label('today_levels', '今日升級人數') }}</dt><dd>{{ format(today?.levelUps ?? 0) }}</dd></div>
          <div><dt>{{ viewLabels.rewards }}</dt><dd>{{ format(summary.rewards) }}</dd></div>
        </dl>
        <h3>{{ label('trend', '最近七日 XP') }}</h3>
        <p v-if="!summary.days.length">{{ label('no_xp', '這個期間還沒有 XP 資料。') }}</p>
        <table v-else class="leveling-table">
          <thead><tr><th>{{ label('date', '日期') }}</th><th>{{ label('text_xp', '文字 XP') }}</th><th>{{ label('voice_xp', '語音 XP') }}</th></tr></thead>
          <tbody><tr v-for="day in summary.days" :key="day.day">
            <td>{{ day.day }}</td>
            <td><meter :value="day.textXp" :max="dailyPeak" aria-hidden="true" /> {{ format(day.textXp) }}</td>
            <td><meter :value="day.voiceXp" :max="dailyPeak" aria-hidden="true" /> {{ format(day.voiceXp) }}</td>
          </tr></tbody>
        </table>
        <details v-if="summary.distribution.length" class="leveling-distribution">
          <summary>{{ label('distribution', '等級分布') }}</summary>
          <table class="leveling-table"><thead><tr><th>{{ label('level', '等級') }}</th><th>{{ label('members_count', '成員人數') }}</th></tr></thead>
            <tbody><tr v-for="row in summary.distribution" :key="row.level"><td>{{ row.level }}</td><td>{{ format(row.members) }}</td></tr></tbody>
          </table>
        </details>
      </DashboardSection>

      <form v-if="view === 'rules'" class="leveling-workspace" @submit.prevent="save">
        <DashboardSection :title="label('general', '基本設定')">
          <DashboardToggle v-model="form.enabled" :label="label('enable', '啟用等級系統')" :disabled="busy" />
          <div class="leveling-fields">
            <label class="nr-field"><span>{{ label('timezone', '統計時區') }}</span><input v-model.trim="form.zone" placeholder="Asia/Taipei" maxlength="64" required></label>
            <label class="nr-field"><span>{{ label('maximum_level', '最高等級') }}</span><input v-model.number="form.formula.maximumLevel" type="number" min="1" max="1000" required></label>
            <label class="nr-field"><span>{{ label('quadratic', '二次項係數') }}</span><input v-model.number="form.formula.quadratic" type="number" min="0" max="10000" required></label>
            <label class="nr-field"><span>{{ label('linear', '一次項係數') }}</span><input v-model.number="form.formula.linear" type="number" min="0" max="10000" required></label>
            <label class="nr-field"><span>{{ label('base', '基礎 XP') }}</span><input v-model.number="form.formula.base" type="number" min="1" max="100000" required></label>
          </div>
        </DashboardSection>
        <DashboardSection :title="label('text_xp', '文字 XP')">
          <div class="leveling-fields">
            <label class="nr-field"><span>{{ label('minimum_xp', '每則最低 XP') }}</span><input v-model.number="form.text.minimumXp" type="number" min="1" max="10000" required></label>
            <label class="nr-field"><span>{{ label('maximum_xp', '每則最高 XP') }}</span><input v-model.number="form.text.maximumXp" type="number" :min="form.text.minimumXp" max="10000" required></label>
            <label class="nr-field"><span>{{ label('cooldown', '冷卻秒數') }}</span><input v-model.number="form.text.cooldownSeconds" type="number" min="1" max="86400" required></label>
            <label class="nr-field"><span>{{ label('minimum_length', '最少字元') }}</span><input v-model.number="form.text.minimumLength" type="number" min="1" max="4000" required></label>
            <label class="nr-field"><span>{{ label('daily_cap', '每日 XP 上限') }}</span><input v-model.number="form.text.dailyCap" type="number" min="1" max="1000000" required></label>
            <label class="nr-field"><span>{{ label('duplicate', '重複訊息比對秒數（0 為關閉）') }}</span><input v-model.number="form.text.duplicateSeconds" type="number" min="0" max="86400" required></label>
          </div>
          <DashboardToggle v-model="form.text.allowNonAlphanumeric" :label="label('symbols', '允許只有表情符號或符號的訊息')" :disabled="busy" />
        </DashboardSection>
        <DashboardSection :title="label('voice_xp', '語音 XP')">
          <div class="leveling-fields">
            <label class="nr-field"><span>{{ label('voice_rate', '每分鐘 XP') }}</span><input v-model.number="form.voice.xpPerMinute" type="number" min="1" max="10000" required></label>
            <label class="nr-field"><span>{{ label('voice_humans', '最少有效真人數') }}</span><input v-model.number="form.voice.minimumHumans" type="number" min="2" max="99" required></label>
            <label class="nr-field"><span>{{ label('daily_cap', '每日 XP 上限') }}</span><input v-model.number="form.voice.dailyCap" type="number" min="1" max="1000000" required></label>
            <label class="nr-field"><span>{{ label('settlement', '語音結算間隔（秒）') }}</span><input v-model.number="form.options.voiceSettlementSeconds" type="number" min="15" max="120" required></label>
          </div>
          <DashboardToggle v-model="form.voice.allowSelfMute" :label="label('self_mute', '計入自行靜音的成員')" :disabled="busy" />
          <DashboardToggle v-model="form.voice.allowSelfDeafen" :label="label('self_deafen', '計入自行拒聽的成員')" :disabled="busy" />
          <DashboardToggle v-model="form.voice.allowServerDeafen" :label="label('server_deafen', '計入伺服器拒聽的成員')" :disabled="busy" />
          <DashboardToggle v-model="form.voice.allowStage" :label="label('stage', '計入舞台頻道')" :disabled="busy" />
          <DashboardToggle v-model="form.voice.allowPrivateRooms" :label="label('private_rooms', '計入私人語音房間')" :disabled="busy" />
        </DashboardSection>
        <DashboardSection :title="label('exclusions', '排除規則')">
          <div class="leveling-fields">
            <label class="nr-field"><span>{{ label('excluded_channels', '排除頻道') }}</span><select v-model="form.excludedChannels" multiple><option v-for="channel in channels" :key="channel.id" :value="channel.id">{{ channel.name }}</option></select></label>
            <label class="nr-field"><span>{{ label('excluded_roles', '排除身分組') }}</span><select v-model="form.excludedRoles" multiple><option v-for="role in dashboard.state.roles" :key="role.id" :value="role.id">{{ role.name }}</option></select></label>
            <label class="nr-field is-full"><span>{{ label('excluded_members', '從排行榜排除的 Discord 成員 ID') }}</span><textarea v-model.lazy="excludedMembers" maxlength="5200" /><small>{{ label('multiple_ids', '可用換行或逗號分隔。') }}</small></label>
          </div>
        </DashboardSection>
        <div><button type="submit" class="nr-button is-primary" :disabled="busy">{{ label('save', '儲存設定') }}</button></div>
      </form>

      <DashboardSection v-if="view === 'rewards'" :title="viewLabels.rewards">
        <form class="leveling-tools" @submit.prevent="save">
          <label class="nr-field"><span>{{ label('reward_mode', '授予模式') }}</span><select v-model="form.rewardMode"><option value="STACK">{{ label('stack', '累積') }}</option><option value="REPLACE">{{ label('replace', '只保留最高獎勵') }}</option></select></label>
          <button type="submit" class="nr-button" :disabled="busy">{{ label('save', '儲存設定') }}</button>
        </form>
        <ul v-if="rewards.length" class="leveling-list">
          <li v-for="reward in rewards" :key="reward.roleId"><span>Lv. {{ reward.level }} · {{ reward.name || reward.roleId }}</span><button type="button" class="nr-button" :disabled="busy" @click="editReward(reward.roleId)">{{ label('remove', '移除') }}</button></li>
        </ul>
        <p v-else>{{ label('no_rewards', '目前沒有等級獎勵。') }}</p>
        <form class="leveling-tools" @submit.prevent="editReward()">
          <label class="nr-field"><span>{{ label('level', '等級') }}</span><input v-model.number="rewardLevel" type="number" min="1" max="1000" required></label>
          <label class="nr-field"><span>{{ label('role', '身分組') }}</span><select v-model="rewardRole" required><option value="" disabled>—</option><option v-for="role in dashboard.state.roles" :key="role.id" :value="role.id">{{ role.name }}</option></select></label>
          <button type="submit" class="nr-button is-primary" :disabled="busy">{{ label('add_reward', '新增獎勵') }}</button>
        </form>
      </DashboardSection>

      <DashboardSection v-if="view === 'leaderboard'" :title="viewLabels.leaderboard">
        <div class="leveling-tools">
          <label class="nr-field"><span>{{ label('source', 'XP 來源') }}</span><select v-model="boardType" :disabled="busy" @change="selectPage(1)"><option value="TOTAL">{{ label('total_xp', '總 XP') }}</option><option value="TEXT">{{ label('text_xp', '文字 XP') }}</option><option value="VOICE">{{ label('voice_xp', '語音 XP') }}</option></select></label>
          <label class="nr-field"><span>{{ label('period', '期間') }}</span><select v-model="period" :disabled="busy" @change="selectPage(1)"><option value="ALL">{{ label('all_time', '全部期間') }}</option><option value="DAY">{{ label('today', '今日') }}</option><option value="WEEK">{{ label('week', '本週') }}</option><option value="MONTH">{{ label('month', '本月') }}</option></select></label>
        </div>
        <form class="leveling-tools" @submit.prevent="findRank">
          <label class="nr-field"><span>{{ label('rank_search', '以 Discord 成員 ID 尋找排名') }}</span><input v-model.trim="boardSearch" inputmode="numeric" pattern="[0-9]{17,19}" required></label>
          <button type="submit" class="nr-button" :disabled="busy">{{ label('search', '搜尋') }}</button>
        </form>
        <table v-if="board?.members.length" class="leveling-table">
          <thead><tr><th>{{ label('rank', '排名') }}</th><th>{{ label('member', '成員') }}</th><th>XP</th><th>{{ label('level', '等級') }}</th></tr></thead>
          <tbody><tr v-for="(member, index) in board.members" :key="member.userId"><td>{{ (board.page - 1) * board.pageSize + index + 1 }}</td><td>{{ member.name }}</td><td>{{ format(member.xp) }}</td><td>{{ member.level }}</td></tr></tbody>
        </table>
        <p v-else-if="board">{{ label('no_xp', '這個期間還沒有 XP 資料。') }}</p>
        <div v-if="board && boardPages > 1" class="leveling-tools">
          <button type="button" class="nr-button" :disabled="busy || board.page === 1" @click="selectPage(1)">{{ label('first', '首頁') }}</button>
          <button type="button" class="nr-button" :disabled="busy || board.page === 1" @click="selectPage(board.page - 1)">{{ label('previous', '上一頁') }}</button>
          <span>{{ board.page }} / {{ boardPages }}</span>
          <button type="button" class="nr-button" :disabled="busy || board.page === boardPages" @click="selectPage(board.page + 1)">{{ label('next', '下一頁') }}</button>
          <button type="button" class="nr-button" :disabled="busy || board.page === boardPages" @click="selectPage(boardPages)">{{ label('last', '末頁') }}</button>
        </div>
      </DashboardSection>

      <DashboardSection v-if="view === 'members'" :title="viewLabels.members">
        <form class="leveling-tools" @submit.prevent="findMembers">
          <label class="nr-field"><span>{{ label('member_search', '使用者名稱或 Discord ID') }}</span><input v-model="search" type="search" maxlength="32" required></label>
          <button type="submit" class="nr-button" :disabled="busy">{{ label('search', '搜尋') }}</button>
        </form>
        <ul v-if="members.length" class="leveling-list"><li v-for="member in members" :key="member.userId">
          <span>{{ member.name }} · Lv. {{ member.level }} · {{ format(member.totalXp) }} XP <template v-if="member.rank">· #{{ member.rank }}</template></span>
          <button type="button" class="nr-button" :disabled="busy" @click="selected = member">{{ label('adjust', '調整 XP') }}</button>
        </li></ul>
        <form v-if="selected" class="leveling-tools" @submit.prevent="adjust">
          <strong>{{ selected.name }}</strong>
          <label class="nr-field"><span>{{ label('operation', '操作') }}</span><select v-model="operation"><option value="ADD">{{ label('add', '新增') }}</option><option value="REMOVE">{{ label('remove', '移除') }}</option><option value="SET">{{ label('set_xp', '設定總 XP') }}</option><option value="RESET">{{ label('reset_xp', '重設') }}</option></select></label>
          <label v-if="operation !== 'RESET'" class="nr-field"><span>XP</span><input v-model.number="amount" type="number" min="0" max="1000000000000" required></label>
          <button type="submit" class="nr-button is-primary" :disabled="busy">{{ label('apply', '套用') }}</button>
        </form>
      </DashboardSection>

      <form v-if="view === 'notifications'" @submit.prevent="save">
        <DashboardSection :title="viewLabels.notifications">
          <div class="leveling-fields">
            <label class="nr-field"><span>{{ label('destination', '通知位置') }}</span><select v-model="form.notification.destination"><option value="OFF">{{ label('off', '關閉') }}</option><option value="ORIGINAL">{{ label('original', '原頻道') }}</option><option value="CHANNEL">{{ label('channel', '指定頻道') }}</option><option value="DIRECT">{{ label('direct', '私訊') }}</option></select></label>
            <label v-if="form.notification.destination === 'CHANNEL'" class="nr-field"><span>{{ label('channel', '指定頻道') }}</span><select v-model="form.notification.channelId" required><option value="0" disabled>—</option><option v-for="channel in dashboard.state.textChannels" :key="channel.id" :value="channel.id">{{ channel.name }}</option></select></label>
            <label class="nr-field"><span>{{ label('condition', '通知條件') }}</span><select v-model="form.notification.when"><option value="EVERY_LEVEL">{{ label('every_level', '每次升級') }}</option><option value="MILESTONE">{{ label('milestone', '每隔指定等級') }}</option><option value="REWARD">{{ label('on_reward', '獲得獎勵') }}</option></select></label>
            <label v-if="form.notification.when === 'MILESTONE'" class="nr-field"><span>{{ label('milestone_interval', '等級間隔') }}</span><input v-model.number="form.notification.milestone" type="number" min="1" max="1000" required></label>
            <label class="nr-field"><span>{{ label('color', 'Embed 顏色') }}</span><input type="color" :value="noticeColor" @input="form.notification.color = Number.parseInt(($event.target as HTMLInputElement).value.slice(1), 16)"></label>
            <label class="nr-field"><span>{{ label('image', 'Embed 圖片 HTTPS 網址') }}</span><input v-model.trim="form.notification.image" type="url" maxlength="1024"></label>
            <label class="nr-field is-full"><span>{{ label('template', '訊息模板') }}</span><textarea v-model="form.notification.template" maxlength="1500" /><small v-pre>{user}, {username}, {level}, {old_level}, {xp}, {rank}, {role}, {server}</small></label>
          </div>
          <DashboardToggle v-model="form.notification.embed" :label="label('embed', '使用 Embed')" :disabled="busy" />
          <DashboardToggle v-model="form.notification.mention" :label="label('mention', '提及升級成員')" :disabled="busy" />
          <figure class="leveling-preview" :style="{ borderInlineStartColor: form.notification.embed ? noticeColor : 'transparent' }"><figcaption>{{ label('preview', '通知預覽') }}</figcaption><p>{{ noticePreview }}</p></figure>
          <button type="submit" class="nr-button is-primary" :disabled="busy">{{ label('save', '儲存設定') }}</button>
        </DashboardSection>
      </form>

      <form v-if="view === 'appearance'" @submit.prevent="save">
        <DashboardSection :title="viewLabels.appearance">
          <div class="leveling-fields">
            <label class="nr-field"><span>{{ label('card_background', '卡片底色') }}</span><input type="color" :value="hex(form.options.rankStyle.background)" @input="form.options.rankStyle.background = color($event)"></label>
            <label class="nr-field"><span>{{ label('card_accent', '進度條顏色') }}</span><input type="color" :value="hex(form.options.rankStyle.accent)" @input="form.options.rankStyle.accent = color($event)"></label>
            <label class="nr-field is-full"><span>{{ label('card_image', '背景圖片的 Discord 附件網址') }}</span><input v-model.trim="form.options.rankStyle.image" type="url" maxlength="1024"><small>{{ label('card_image_hint', '接受 cdn.discordapp.com 的附件網址。連結失效時會使用卡片底色。') }}</small></label>
          </div>
          <button type="submit" class="nr-button is-primary" :disabled="busy">{{ label('save', '儲存設定') }}</button>
        </DashboardSection>
      </form>

      <form v-if="view === 'multipliers'" @submit.prevent="save">
        <DashboardSection :title="viewLabels.multipliers" :description="label('boost_rule', '同一類型採用最高倍率。不同類型相乘，最多達到設定上限。')">
          <label class="nr-field"><span>{{ label('boost_cap', '倍率上限') }}</span><input v-model.number="form.options.multiplierCap" type="number" min="1" max="10" step="0.01" required></label>
          <fieldset v-for="(rule, index) in form.options.multipliers" :key="index" class="leveling-fields leveling-boost">
            <legend>{{ multiplierScopes[rule.scope] }}</legend>
            <label class="nr-field"><span>{{ label('boost_scope', '加成類型') }}</span><select v-model="rule.scope" @change="rule.target = '0'"><option v-for="(name, key) in multiplierScopes" :key="key" :value="key">{{ name }}</option></select></label>
            <label v-if="rule.scope === 'ROLE'" class="nr-field"><span>{{ label('role', '身分組') }}</span><select v-model="rule.target" required><option value="0" disabled>—</option><option v-for="role in dashboard.state.roles" :key="role.id" :value="role.id">{{ role.name }}</option></select></label>
            <label v-if="rule.scope === 'CHANNEL' || rule.scope === 'VOICE_CHANNEL'" class="nr-field"><span>{{ label('channel', '指定頻道') }}</span><select v-model="rule.target" required><option value="0" disabled>—</option><option v-for="channel in (rule.scope === 'CHANNEL' ? dashboard.state.textChannels : dashboard.state.voiceChannels)" :key="channel.id" :value="channel.id">{{ channel.name }}</option></select></label>
            <label class="nr-field"><span>{{ label('boost_factor', 'XP 倍率') }}</span><input v-model.number="rule.factor" type="number" min="1" max="10" step="0.01" required></label>
            <label class="nr-field"><span>{{ label('boost_start', '開始時間（UTC）') }}</span><input v-model.trim="rule.start" placeholder="2026-12-01T00:00:00Z" :required="rule.scope === 'SCHEDULED' || Boolean(rule.end)"></label>
            <label class="nr-field"><span>{{ label('boost_end', '結束時間（UTC）') }}</span><input v-model.trim="rule.end" placeholder="2026-12-02T00:00:00Z" :required="rule.scope === 'SCHEDULED' || Boolean(rule.start)"></label>
            <div><button type="button" class="nr-button" :disabled="busy" @click="form.options.multipliers.splice(index, 1)">{{ label('remove', '移除') }}</button></div>
          </fieldset>
          <div class="leveling-tools">
            <button type="button" class="nr-button" :disabled="busy || form.options.multipliers.length >= 100" @click="form.options.multipliers.push({ scope: 'SERVER', target: '0', factor: 1.5, start: '', end: '' })">{{ label('boost_add', '新增加成') }}</button>
            <button type="submit" class="nr-button is-primary" :disabled="busy">{{ label('save', '儲存設定') }}</button>
          </div>
        </DashboardSection>
      </form>

      <template v-if="view === 'data'">
        <DashboardSection :title="label('import_export', '匯入與匯出')">
          <div class="leveling-tools"><a class="nr-button" :href="`${base}/export?format=csv`">{{ label('export_csv', '匯出 CSV') }}</a><a class="nr-button" :href="`${base}/export?format=json`">{{ label('export_json', '匯出 JSON') }}</a></div>
          <form class="leveling-tools" @submit.prevent="importData"><label class="nr-field"><span>{{ label('import_file', 'XP 資料檔案（CSV 或 JSON）') }}</span><input :key="importRevision" type="file" accept=".csv,.json" @change="setFile"></label><button type="submit" class="nr-button is-primary" :disabled="busy || !importFile || !form.revision">{{ label('preview_import', '預覽匯入') }}</button></form>
        </DashboardSection>
        <DashboardSection :title="label('audit', '操作紀錄')">
          <p v-if="!audits.length">{{ label('no_audit', '目前沒有操作紀錄。') }}</p>
          <template v-else>
            <table class="leveling-table"><thead><tr><th>{{ label('date', '日期') }}</th><th>{{ label('operator', '操作者') }}</th><th>{{ label('operation', '操作') }}</th><th>{{ label('detail', '明細') }}</th></tr></thead>
              <tbody><tr v-for="audit in audits" :key="audit.id"><td>{{ new Date(audit.at).toLocaleString(dashboard.i18n.state.language) }}</td><td>{{ audit.actorId === '0' ? label('system', '系統') : audit.actorId }}</td><td>{{ label(`audit_${audit.action}`, audit.action) }}</td><td>{{ audit.detail || '—' }}</td></tr></tbody>
            </table>
            <button type="button" class="nr-button" :disabled="busy" @click="olderAudits">{{ label('older', '更早紀錄') }}</button>
          </template>
        </DashboardSection>
      </template>
    </template>
  </section>
</template>

<style scoped>
.leveling-workspace { display: grid; gap: 1rem; }
.leveling-tools { display: flex; flex-wrap: wrap; gap: .65rem; align-items: end; }
.leveling-fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(12rem, 100%), 1fr)); gap: .85rem; margin-block: .85rem; }
.leveling-boost { border: 1px solid var(--nr-line); padding: .75rem; }
.leveling-status { margin: 0; color: var(--nr-muted); }
.leveling-status[role='alert'] { color: var(--nr-ink); font-weight: 700; }
.leveling-metrics { display: grid; grid-template-columns: repeat(auto-fit, minmax(9rem, 1fr)); gap: 1rem; margin: 0 0 1.5rem; }
.leveling-metrics > div { border-bottom: 1px solid var(--nr-line); padding-bottom: .5rem; }
.leveling-metrics dt { color: var(--nr-muted); font-size: .85rem; }
.leveling-metrics dd { margin: .25rem 0 0; font-size: 1.5rem; font-weight: 700; }
.leveling-table { border-collapse: collapse; width: 100%; margin-block: .8rem; text-align: left; }
.leveling-table th, .leveling-table td { border-bottom: 1px solid var(--nr-line); padding: .55rem .35rem; overflow-wrap: anywhere; }
.leveling-table meter { inline-size: min(15vw, 9rem); accent-color: var(--nr-accent); }
.leveling-list { list-style: none; padding: 0; }
.leveling-distribution { margin-top: 1rem; }
.leveling-list li { display: flex; justify-content: space-between; align-items: center; gap: .65rem; padding: .5rem 0; border-bottom: 1px solid var(--nr-line); }
.leveling-preview { margin: .85rem 0; border-inline-start: 3px solid var(--nr-accent); padding: .65rem .9rem; white-space: pre-wrap; overflow-wrap: anywhere; }
.leveling-preview figcaption { color: var(--nr-muted); font-size: .8rem; }
.leveling-preview p { margin: .35rem 0 0; }
</style>

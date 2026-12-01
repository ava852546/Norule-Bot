<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { dashboardApi } from '../../composables/useDashboardApi'
import { useDashboard } from '../../composables/useDashboard'
import type { RoleAudit, RoleDashboard, RolePanel, RolePanelState, RoleSettings } from '../../types/selfRole'
import SelfRolePanelEditor from './SelfRolePanelEditor.vue'
import SelfRoleRules from './SelfRoleRules.vue'

const dashboard = useDashboard()
const { t } = dashboard.i18n
const key = (name: string, replacements?: Record<string, string | number>) => t('self_role_' + name, '', replacements)
const data = ref<RoleDashboard | null>(null)
const panel = ref<RolePanel | null>(null)
const settings = ref<RoleSettings | null>(null)
const tab = ref<'panels' | 'rules' | 'logs'>('panels')
const error = ref('')
const notice = ref('')
const busy = ref(false)
const isNew = ref(false)
const dialog = ref<'delete' | 'clone' | null>(null)
const cloneId = ref('')
const cloneName = ref('')
const logs = ref<RoleAudit[]>([])
const logMember = ref('')
const logRole = ref('')
const logDays = ref(90)
const guild = computed(() => dashboard.state.selectedGuildId)
const lang = computed(() => dashboard.i18n.state.language)
const roleName = (id: string) => data.value?.roles.find(role => role.id === id)?.name || id
const selected = computed(() => isNew.value ? undefined : data.value?.panels.find(value => value.id === panel.value?.id))
const panelState = computed(() => selected.value && data.value?.panelStates[selected.value.id])
const isDeleting = (state?: RolePanelState) => state?.status === 'deleting' || state?.status === 'delete_failed'
const deleting = computed(() => isDeleting(panelState.value))
const panelUrl = computed(() => !deleting.value && selected.value?.messageId
  ? `https://discord.com/channels/${guild.value}/${selected.value.channelId}/${selected.value.messageId}` : '')
const cleanupPending = computed(() => Object.values(data.value?.panelStates ?? {}).some(state => state.cleanupPending))
const copy = <T>(value: T): T => JSON.parse(JSON.stringify(value)) as T
const pendingDeletes = new Set<string>()
let requestVersion = 0
let mutationVersion = 0

function url(action = '', query: Record<string, string> = {}) {
  const params = new URLSearchParams({ lang: lang.value, ...query })
  return `/api/guild/${encodeURIComponent(guild.value)}/self-role${action ? '/' + action : ''}?${params}`
}

function selectPanel(value: RolePanel | null, create = false) {
  panel.value = value ? copy(value) : null
  isNew.value = create
  dialog.value = null
}

async function reload(signal?: AbortSignal, id = panel.value?.id) {
  const version = requestVersion
  const result = await dashboardApi<{ data: RoleDashboard }>(url(), { signal })
  if (signal?.aborted || version !== requestVersion) return
  data.value = result.data
  settings.value = copy(result.data.settings)
  selectPanel(result.data.panels.find(value => value.id === id) ?? result.data.panels[0] ?? null)
  reportCompletedDeletes(result.data)
}

function reportCompletedDeletes(result: Pick<RoleDashboard, 'panels'>) {
  for (const id of pendingDeletes) {
    if (result.panels.some(value => value.id === id)) continue
    pendingDeletes.delete(id)
    notice.value = key('deleted')
  }
}

watch([cleanupPending, guild], ([pending], _, onCleanup) => {
  if (!pending) return
  const controller = new AbortController()
  let loading = false
  const timer = setInterval(async () => {
    if (loading || busy.value) return
    loading = true
    const version = requestVersion
    const mutation = mutationVersion
    try {
      const { data: result } = await dashboardApi<{ data: Pick<RoleDashboard, 'panels' | 'panelStates'> }>(
        url('panel-state'), { signal: controller.signal },
      )
      if (controller.signal.aborted || version !== requestVersion || mutation !== mutationVersion || !data.value) return
      const current = selected.value
      data.value = { ...data.value, panels: result.panels, panelStates: result.panelStates }
      if (current && !result.panels.some(value => value.id === current.id)) selectPanel(result.panels[0] ?? null)
      reportCompletedDeletes(result)
    } catch {
      // Keep the current view and retry the refresh on the next interval.
    } finally {
      loading = false
    }
  }, 3000)
  onCleanup(() => {
    clearInterval(timer)
    controller.abort()
  })
})

watch(guild, async (_, __, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  requestVersion++
  pendingDeletes.clear()
  data.value = null
  settings.value = null
  selectPanel(null)
  logs.value = []
  notice.value = ''
  error.value = ''
  tab.value = 'panels'
  busy.value = true
  try {
    await reload(controller.signal)
  } catch (failure) {
    if (!controller.signal.aborted) error.value = message(failure)
  } finally {
    if (!controller.signal.aborted) busy.value = false
  }
}, { immediate: true })

function message(failure: unknown) {
  return failure instanceof Error ? failure.message : key('failed')
}

function newPanel() {
  selectPanel({ id: '', version: 1, name: '', title: '', description: '', color: '#5865f2', image: '',
    thumbnail: '', footer: '', placeholder: '', layout: 'BUTTONS', mode: 'TOGGLE', enabled: true,
    min: 0, max: 25, channelId: '', messageId: '', items: [] }, true)
}

async function perform(work: () => Promise<void>) {
  if (busy.value) return
  const version = requestVersion
  mutationVersion++
  busy.value = true
  notice.value = ''
  error.value = ''
  try {
    await work()
  } catch (failure) {
    if (version === requestVersion) error.value = message(failure)
  } finally {
    if (version === requestVersion) busy.value = false
  }
}

async function mutate(action: string, payload: unknown, id?: string) {
  const version = requestVersion
  await perform(async () => {
    await dashboardApi(url(action), { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload) })
    if (version !== requestVersion) return
    notice.value = key(action === 'publish' ? 'published' : action === 'retry-cleanup' ? 'cleanup_pending' : 'saved')
    await reload(undefined, id)
  })
}

async function savePanel() {
  if (panel.value) await mutate(isNew.value ? 'create' : 'save', { ...panel.value, messageId: '' }, panel.value.id)
}

async function publish() {
  const current = panel.value
  if (!current) return
  await mutate('publish', { id: current.id, draft: { ...current, messageId: '' } }, current.id)
}

async function deletePanel(current: RolePanel) {
  const version = requestVersion
  await perform(async () => {
    const { data: result } = await dashboardApi<{ data: { complete: boolean } }>(url('delete'), {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ id: current.id, version: current.version }),
    })
    if (version !== requestVersion) return
    dialog.value = null
    if (!result.complete) pendingDeletes.add(current.id)
    else notice.value = key('deleted')
    await reload(undefined, current.id)
  })
}

function loadLogs() {
  const version = requestVersion
  return perform(async () => {
    const result = await dashboardApi<{ data: RoleAudit[] }>(url('logs', { member: logMember.value, role: logRole.value, days: String(logDays.value || 90) }))
    if (version === requestVersion) logs.value = result.data
  })
}

function switchTab(next: typeof tab.value) {
  tab.value = next
  if (next === 'logs') void loadLogs()
}
</script>

<template>
  <div class="self-roles">
    <p v-if="error" role="alert" class="role-error">{{ error }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <button v-if="!data && error" type="button" class="nr-button" @click="perform(() => reload())">{{ key('reload') }}</button>

    <template v-if="data">
      <nav class="role-tools" :aria-label="key('title_section')">
        <button v-for="view in (['panels', 'rules', 'logs'] as const)" :key="view" type="button" class="nr-button" :class="{ 'is-primary': tab === view }" :aria-pressed="tab === view" :disabled="busy" @click="switchTab(view)">{{ key(view) }}</button>
        <button type="button" class="nr-button" :disabled="busy" @click="perform(() => reload())">{{ key('reload') }}</button>
      </nav>

      <template v-if="tab === 'panels'">
        <DashboardSection :title="key('panels')" :description="key('summary', { total: data.panels.length, enabled: data.panels.filter(p => p.enabled && !isDeleting(data?.panelStates[p.id])).length, published: data.panels.filter(p => data?.panelStates[p.id]?.status === 'published').length })">
          <p>{{ key('activity_summary', { days: data.days, ...data.totals }) }}</p>
          <div class="role-tools">
            <button v-for="item in data.panels" :key="item.id" type="button" class="nr-button" :class="{ 'is-primary': item.id === panel?.id && !isNew }" :disabled="busy" @click="selectPanel(item)">{{ item.name }} · {{ key(data.panelStates[item.id]?.status || 'draft') }}</button>
            <button type="button" class="nr-button" :disabled="busy" @click="newPanel">{{ key('new_panel') }}</button>
          </div>
        </DashboardSection>
        <DashboardSection v-if="deleting && selected" :title="selected.name">
          <p v-if="panelState?.status === 'deleting'" role="status">{{ key('deleting') }}</p>
          <template v-else>
            <p role="alert" class="role-error">{{ key(panelState?.reason || 'delete_unavailable') }}</p>
            <button type="button" class="nr-button" :disabled="busy" @click="deletePanel(selected)">{{ key('retry_delete') }}</button>
          </template>
        </DashboardSection>
        <template v-else-if="panelState && selected">
          <p v-if="panelState.cleanupPending" role="status">{{ key('cleanup_pending') }}</p>
          <div v-else-if="panelState.reason" class="role-tools">
            <p role="alert" class="role-error">{{ key(panelState.reason) }}</p>
            <button type="button" class="nr-button" :disabled="busy" @click="mutate('retry-cleanup', { id: selected.id }, selected.id)">{{ key('retry_cleanup') }}</button>
          </div>
        </template>
        <a v-if="panelUrl && !isNew" class="nr-button" :href="panelUrl" target="_blank" rel="noopener noreferrer">{{ key('open_message') }}</a>
        <SelfRolePanelEditor v-if="panel && !deleting" :key="isNew ? 'new' : panel.id" v-model="panel" :data="data" :is-new="isNew" :busy="busy"
          @save="savePanel" @publish="publish" @toggle="mutate(panel.enabled ? 'disable' : 'enable', { id: panel.id }, panel.id)"
          @clone="cloneId = ''; cloneName = ''; dialog = 'clone'" @remove="dialog = 'delete'" />
      </template>

      <SelfRoleRules v-else-if="tab === 'rules' && settings" v-model="settings" :data="data" :busy="busy" @save="mutate('settings', settings)" />

      <DashboardSection v-else-if="tab === 'logs'" :title="key('logs')">
        <form class="role-tools" @submit.prevent="loadLogs">
          <label class="nr-field"><span>{{ key('member') }}</span><input v-model.trim="logMember" inputmode="numeric" pattern="[0-9]{1,20}"></label>
          <label class="nr-field"><span>{{ key('role') }}</span><select v-model="logRole"><option value="">{{ key('all') }}</option><option v-for="role in data.roles" :key="role.id" :value="role.id">{{ role.name }}</option></select></label>
          <label class="nr-field"><span>{{ key('days') }}</span><input v-model.number="logDays" type="number" min="1" max="365" required></label>
          <button type="submit" class="nr-button" :disabled="busy">{{ key('search') }}</button>
        </form>
        <div class="role-table"><table v-if="logs.length">
          <thead><tr><th>{{ key('time') }}</th><th>{{ key('member') }}</th><th>{{ key('role') }}</th><th>{{ key('action') }}</th><th>{{ key('panel_id') }}</th></tr></thead>
          <tbody><tr v-for="(entry, index) in logs" :key="index"><td>{{ new Date(entry.at).toLocaleString(lang) }}</td><td>{{ entry.memberId }}</td><td>{{ roleName(entry.roleId) }}</td><td>{{ key(entry.added ? 'added' : 'removed') }}</td><td>{{ entry.panel || '—' }}</td></tr></tbody>
        </table></div>
        <p v-if="!logs.length && !busy">{{ key('empty_logs') }}</p>
      </DashboardSection>
    </template>

    <DashboardModal :open="dialog === 'delete' && !!panel" :title="key('delete')" :description="key('delete_confirm')" @close="dialog = null">
      <template #footer><button type="button" class="nr-button" @click="dialog = null">{{ key('cancel') }}</button><button v-if="selected" type="button" class="nr-button is-danger" :disabled="busy" @click="deletePanel(selected)">{{ key('delete') }}</button></template>
    </DashboardModal>
    <DashboardModal :open="dialog === 'clone' && !!panel" :title="key('clone')" @close="dialog = null">
      <form v-if="panel" class="nr-form-grid" @submit.prevent="mutate('clone', { id: panel.id, newId: cloneId, name: cloneName }, cloneId)">
        <label class="nr-field"><span>{{ key('panel_id') }}</span><input v-model.trim="cloneId" required pattern="[a-z0-9][a-z0-9_\-]{0,31}" maxlength="32"></label>
        <label class="nr-field"><span>{{ key('name') }}</span><input v-model.trim="cloneName" required maxlength="80"></label>
        <button type="submit" class="nr-button is-primary" :disabled="busy">{{ key('clone') }}</button>
      </form>
    </DashboardModal>
  </div>
</template>

<style scoped>
.self-roles { display: grid; gap: 1rem; }
.role-tools { display: flex; flex-wrap: wrap; align-items: end; gap: .7rem; margin-bottom: .5rem; }
.role-tools .nr-field { min-width: 8rem; }
.role-error { border-inline-start: 3px solid #b93b38; padding: .55rem .85rem; }
.role-table { overflow-x: auto; }
table { border-collapse: collapse; width: 100%; min-width: 36rem; }
td, th { text-align: start; padding: .65rem; border-bottom: 1px solid var(--nr-line); }
</style>

import { computed, reactive, watch } from 'vue'
import type {
  BotProfile,
  DashboardSettings,
  DashboardTab,
  DiscordOption,
  GuildSummary,
  TicketOption,
  TicketTranscript,
  ToastMessage,
  UserProfile,
} from '../types/dashboard'
import { DashboardApiError, dashboardApi, dashboardGuildChanged, dashboardSessionChanged, dashboardSignedOut } from './useDashboardApi'
import { dashboardErrorMessage, isDashboardAbort } from './useDashboardRefresh'
import { useDashboardI18n } from './useDashboardI18n'

function createDefaultTicketOption(overrides: Partial<TicketOption> = {}): TicketOption {
  return {
    id: overrides.id || `option-${Date.now().toString(36)}`,
    label: overrides.label || '',
    panelTitle: overrides.panelTitle || '',
    panelDescription: overrides.panelDescription || '',
    panelButtonStyle: overrides.panelButtonStyle || 'PRIMARY',
    welcomeMessage: overrides.welcomeMessage || '',
    preOpenFormEnabled: overrides.preOpenFormEnabled || false,
    preOpenFormTitle: overrides.preOpenFormTitle || '',
    preOpenFormLabel: overrides.preOpenFormLabel || '',
    preOpenFormPlaceholder: overrides.preOpenFormPlaceholder || '',
  }
}

function createDefaultSettings(): DashboardSettings {
  return {
    language: 'zh-TW',
    notifications: {
      enabled: true,
      memberJoinEnabled: true,
      memberLeaveEnabled: true,
      voiceLogEnabled: true,
      memberChannelId: '',
      memberJoinChannelId: '',
      memberLeaveChannelId: '',
      voiceChannelId: '',
      memberJoinTitle: '',
      memberJoinMessage: '',
      memberJoinThumbnailUrl: '',
      memberJoinImageUrl: '',
      memberLeaveMessage: '',
      memberJoinColor: '#2ECC71',
      memberLeaveColor: '#E74C3C',
      voiceJoinMessage: '',
      voiceLeaveMessage: '',
      voiceMoveMessage: '',
      voiceJoinColor: '#2ECC71',
      voiceLeaveColor: '#E74C3C',
      voiceMoveColor: '#5865F2',
    },
    welcome: {
      enabled: false,
      channelId: '',
      title: '',
      message: '',
      thumbnailUrl: '',
      imageUrl: '',
    },
    messageLogs: {
      enabled: true,
      channelId: '',
      messageLogChannelId: '',
      commandUsageChannelId: '',
      channelLifecycleChannelId: '',
      roleLogChannelId: '',
      moderationLogChannelId: '',
      roleLogEnabled: true,
      channelLifecycleLogEnabled: true,
      moderationLogEnabled: true,
      commandUsageLogEnabled: true,
      ignoredMemberIds: '',
      ignoredRoleIds: '',
      ignoredChannelIds: '',
      ignoredPrefixes: '',
    },
    music: {
      musicPanelMode: 'MODERN',
      autoplayEnabled: true,
      defaultRepeatMode: 'OFF',
      commandChannelId: '',
      historyLimit: 50,
      statsRetentionDays: 0,
    },
    musicStats: {
      topSongLabel: '',
      topSongCount: 0,
      topRequesterDisplay: '',
      topRequesterCount: 0,
      todayPlaybackMillis: 0,
      todayPlaybackDisplay: '00:00',
      historyCount: 0,
    },
    privateRoom: {
      enabled: true,
      triggerVoiceChannelId: '',
      userLimit: 0,
    },
    numberChain: {
      enabled: false,
      channelId: '',
      nextNumber: 1,
      highestNumber: 0,
      topContributors: [],
    },
    ticket: {
      enabled: false,
      panelChannelId: '',
      autoCloseDays: 3,
      maxOpenPerUser: 1,
      openUiMode: 'BUTTONS',
      panelTitle: '',
      panelDescription: '',
      panelColor: '#5865F2',
      panelButtonStyle: 'PRIMARY',
      panelButtonLimit: 3,
      preOpenFormEnabled: false,
      preOpenFormTitle: '',
      preOpenFormLabel: '',
      preOpenFormPlaceholder: '',
      welcomeMessage: '',
      optionLabels: '',
      options: [createDefaultTicketOption({ id: 'general' })],
      supportRoleIds: [],
      blacklistedUserIds: '',
    },
  }
}

function clone<T>(value: T): T {
  return JSON.parse(JSON.stringify(value)) as T
}

function listText(value: unknown): string {
  return Array.isArray(value) ? value.join(', ') : String(value ?? '')
}

function normalizeTicketOption(value: Partial<TicketOption>, index: number): TicketOption {
  const style = String(value.panelButtonStyle || 'PRIMARY').toUpperCase()
  return createDefaultTicketOption({
    ...value,
    id: String(value.id || `option-${index + 1}`),
    panelButtonStyle: ['PRIMARY', 'SECONDARY', 'SUCCESS', 'DANGER'].includes(style)
      ? style as TicketOption['panelButtonStyle']
      : 'PRIMARY',
  })
}

function createDashboardStore() {
  const i18n = useDashboardI18n()
  const state = reactive({
    initialized: false,
    authenticating: true,
    authenticated: false,
    loadingGuilds: false,
    loadingSection: false,
    loadingMetadata: false,
    historyLoading: false,
    enabledFeatureCount: null as number | null,
    saving: false,
    sidebarOpen: false,
    guildDirectoryOpen: false,
    atHome: true,
    currentTab: 'general' as DashboardTab,
    bot: null as BotProfile | null,
    user: null as UserProfile | null,
    guilds: [] as GuildSummary[],
    selectedGuildId: '',
    textChannels: [] as DiscordOption[],
    voiceChannels: [] as DiscordOption[],
    roles: [] as DiscordOption[],
    settings: createDefaultSettings(),
    loadedSections: new Set<DashboardTab>(),
    dirtySections: new Set<DashboardTab>(),
    status: '',
    toasts: [] as ToastMessage[],
    toastSequence: 0,
    ticketHistory: [] as TicketTranscript[],
    ticketHistoryLoaded: false,
    ticketHistoryRetentionDays: 90,
    ticketHistoryCleaned: 0,
    pendingTranscriptDelete: '',
    selectedTicketOptionId: 'general',
  })

  let guildRequest: AbortController | undefined
  let sectionRequest: AbortController | undefined
  let overviewRequest: AbortController | undefined
  let metadataRequest: AbortController | undefined
  let ticketRequest: AbortController | undefined
  let guildListRequest: Promise<void> | undefined
  let accountRevision = 0
  const dirtyVersions = new Map<DashboardTab, number>()
  const sectionLoadedAt = new Map<DashboardTab, number>()
  const metadataLoadedAt = new Map<string, number>()
  const draftChecks = new Set<() => boolean>()
  const manageableGuilds = computed(() => state.guilds.filter((guild) => guild.botInGuild))
  const invitationalGuilds = computed(() => state.guilds.filter((guild) => !guild.botInGuild))
  const currentGuild = computed(() => state.guilds.find((guild) => guild.id === state.selectedGuildId) || null)
  const hasDirtyChanges = computed(() => state.dirtySections.size > 0)

  function toast(message: string, tone: ToastMessage['tone'] = 'info') {
    if (!message) return
    const id = ++state.toastSequence
    state.toasts.push({ id, message, tone })
    if (import.meta.client) {
      window.setTimeout(() => dismissToast(id), 4200)
    }
  }

  function dismissToast(id: number) {
    const index = state.toasts.findIndex((item) => item.id === id)
    if (index >= 0) state.toasts.splice(index, 1)
  }

  function setStatus(message: string) {
    state.status = message
  }

  function markDirty(section: DashboardTab) {
    if (!state.loadedSections.has(section)) return
    state.dirtySections.add(section)
    dirtyVersions.set(section, (dirtyVersions.get(section) ?? 0) + 1)
  }

  function markClean(section: DashboardTab) {
    state.dirtySections.delete(section)
  }

  function confirmDiscard(sections: DashboardTab[] = [...state.dirtySections]) {
    const dirtySections = sections.filter((section) => state.dirtySections.has(section))
    if (dirtySections.length === 0) return true
    const tabNames = dirtySections.map((section) => i18n.t(`tabs_${section}`, section)).join(', ')
    const message = dirtySections.length === 1
      ? i18n.t('unsavedChangesConfirmSingle', '「{tab}」分頁有尚未儲存的變更，確定要捨棄嗎？', { tab: tabNames })
      : i18n.t('unsavedChangesConfirmMulti', '目前有 {count} 個分頁尚未儲存：{tabs}。確定要全部捨棄嗎？', { count: dirtySections.length, tabs: tabNames })
    return window.confirm(message)
  }

  function mergeSettings(data: Partial<DashboardSettings>) {
    if (typeof data.language === 'string') state.settings.language = data.language
    if (data.notifications) Object.assign(state.settings.notifications, data.notifications)
    if (data.welcome) Object.assign(state.settings.welcome, data.welcome)
    if (data.messageLogs) {
      Object.assign(state.settings.messageLogs, data.messageLogs, {
        ignoredMemberIds: listText(data.messageLogs.ignoredMemberIds),
        ignoredRoleIds: listText(data.messageLogs.ignoredRoleIds),
        ignoredChannelIds: listText(data.messageLogs.ignoredChannelIds),
        ignoredPrefixes: listText(data.messageLogs.ignoredPrefixes),
      })
    }
    if (data.music) Object.assign(state.settings.music, data.music)
    if (data.musicStats) Object.assign(state.settings.musicStats, data.musicStats)
    if (data.privateRoom) Object.assign(state.settings.privateRoom, data.privateRoom)
    if (data.numberChain) Object.assign(state.settings.numberChain, data.numberChain)
    if (data.ticket) {
      const options = Array.isArray(data.ticket.options)
        ? data.ticket.options.map(normalizeTicketOption)
        : []
      const mode = String(data.ticket.openUiMode || 'BUTTONS').toUpperCase()
      Object.assign(state.settings.ticket, data.ticket, {
        openUiMode: mode === 'SELECT' ? 'SELECT' : 'BUTTONS',
        optionLabels: listText(data.ticket.optionLabels),
        supportRoleIds: Array.isArray(data.ticket.supportRoleIds)
          ? data.ticket.supportRoleIds.map(String)
          : listText(data.ticket.supportRoleIds).split(',').map((item) => item.trim()).filter(Boolean),
        blacklistedUserIds: listText(data.ticket.blacklistedUserIds),
        options: options.length ? options : [createDefaultTicketOption({ id: 'general' })],
      })
      state.selectedTicketOptionId = state.settings.ticket.options[0]?.id || 'general'
    }
  }

  function notificationDefault(key: string) {
    const language = state.settings.language || i18n.state.language
    return i18n.bundleText(language, key)
      || i18n.bundleText(i18n.state.language, key)
      || i18n.bundleText('zh-TW', key)
      || ''
  }

  function applyLanguageDefaults(section?: DashboardTab) {
    const mappings: Array<[keyof DashboardSettings['notifications'], string]> = [
      ['memberJoinTitle', 'notifications_default_member_join_title'],
      ['memberJoinMessage', 'notifications_default_member_join'],
      ['memberLeaveMessage', 'notifications_default_member_leave'],
      ['voiceJoinMessage', 'notifications_default_voice_join'],
      ['voiceLeaveMessage', 'notifications_default_voice_leave'],
      ['voiceMoveMessage', 'notifications_default_voice_move'],
    ]
    for (const [field, key] of section && section !== 'notifications' ? [] : mappings) {
      const current = String(state.settings.notifications[field] || '').trim()
      const knownDefaults = new Set(['zh-TW', 'zh-CN', 'en'].map((lang) => i18n.bundleText(lang, key)).filter(Boolean))
      if (!current || knownDefaults.has(current)) {
        state.settings.notifications[field] = notificationDefault(key) as never
      }
    }
    const ticketDefaults: Array<[keyof DashboardSettings['ticket'], string]> = [
      ['panelTitle', 'ticket_default_panel_title'],
      ['panelDescription', 'ticket_default_panel_desc'],
    ]
    for (const [field, key] of section && section !== 'ticket' ? [] : ticketDefaults) {
      const current = String(state.settings.ticket[field] || '').trim()
      const knownDefaults = new Set(['zh-TW', 'zh-CN', 'en'].map((lang) => i18n.bundleText(lang, key)).filter(Boolean))
      if (!current || knownDefaults.has(current)) {
        state.settings.ticket[field] = notificationDefault(key) as never
      }
    }
  }

  function showError(error: unknown, key: string, fallback: string) {
    if (isDashboardAbort(error)) return
    const message = dashboardErrorMessage(error, i18n.t(key, fallback))
    setStatus(message)
    toast(message, 'error')
  }

  function resetGuild(guildId = '') {
    guildRequest?.abort()
    sectionRequest?.abort()
    metadataRequest?.abort()
    overviewRequest?.abort()
    ticketRequest?.abort()
    guildRequest = guildId ? new AbortController() : undefined
    state.selectedGuildId = guildId
    state.settings = createDefaultSettings()
    state.enabledFeatureCount = null
    state.textChannels = []
    state.voiceChannels = []
    state.roles = []
    state.loadingSection = false
    state.loadingMetadata = false
    state.historyLoading = false
    state.loadedSections.clear()
    state.dirtySections.clear()
    dirtyVersions.clear()
    sectionLoadedAt.clear()
    metadataLoadedAt.clear()
    resetTicketHistory()
  }

  function registerDraft(check: () => boolean) {
    draftChecks.add(check)
    return () => { draftChecks.delete(check) }
  }

  function confirmIndependentDrafts() {
    return ![...draftChecks].some(check => check())
      || window.confirm(i18n.t('dashboard_discard_draft', '有尚未儲存的設定，確定要捨棄嗎？'))
  }

  async function checkSession() {
    const revision = accountRevision
    try {
      const user = await dashboardApi<UserProfile>('/api/me')
      if (revision !== accountRevision) return
      const needsGuilds = !state.authenticated
      state.user = user
      state.authenticated = true
      if (needsGuilds) await loadGuilds()
    } catch (error) {
      if (revision !== accountRevision) return
      if (!(error instanceof DashboardApiError && error.status === 401)) {
        showError(error, 'dashboard_load_guilds_failed', '伺服器清單載入失敗')
      }
    }
  }

  watch(dashboardSessionChanged, () => {
    accountRevision++
    state.authenticated = false
    state.user = null
    state.guilds = []
    guildListRequest = undefined
    state.loadingGuilds = false
    state.saving = false
    resetGuild()
    if (!dashboardSignedOut.value) void checkSession()
  })

  watch(dashboardGuildChanged, ({ guild }) => {
    if (guild !== state.selectedGuildId) return
    sectionLoadedAt.clear()
    metadataLoadedAt.clear()
    state.ticketHistoryLoaded = false
  })

  async function initialize() {
    if (state.initialized) return
    try {
      await i18n.initializeI18n()
      try {
        state.bot = await dashboardApi<BotProfile>('/api/bot')
      } catch {
        state.bot = null
      }
      await checkSession()
    } finally {
      state.authenticating = false
      state.initialized = true
    }
  }

  async function loadGuilds(fresh = false, refreshOverview = false) {
    if (guildListRequest) return guildListRequest
    const revision = accountRevision
    state.loadingGuilds = true
    const request = (async () => {
      try {
        const response = await dashboardApi<{ guilds: GuildSummary[] }>('/api/guilds', { fresh })
        if (revision !== accountRevision) return
        state.guilds = response.guilds || []
        if (currentGuild.value?.botInGuild) {
          if (refreshOverview && state.atHome) await loadOverview(true)
          return
        }
        const requestedGuild = new URLSearchParams(window.location.search).get('guild') || ''
        const firstGuild = manageableGuilds.value.find(guild => guild.id === requestedGuild) || manageableGuilds.value[0]
        if (firstGuild) await selectGuild(firstGuild.id, { confirm: false })
        else resetGuild()
      } catch (error) {
        if (revision === accountRevision) showError(error, 'dashboard_load_guilds_failed', '伺服器清單載入失敗')
      } finally {
        if (revision === accountRevision) {
          state.loadingGuilds = false
          guildListRequest = undefined
        }
      }
    })()
    guildListRequest = request
    return request
  }

  async function loadOverview(fresh = false) {
    if (!state.selectedGuildId) return
    overviewRequest?.abort()
    const request = new AbortController()
    overviewRequest = request
    try {
      const data = await dashboardApi<{ enabledFeatureCount: number }>(
        `/api/guild/${state.selectedGuildId}/settings/overview`, { signal: request.signal, fresh },
      )
      if (!request.signal.aborted) state.enabledFeatureCount = data.enabledFeatureCount
    } catch (error) {
      if (!request.signal.aborted) showError(error, 'dashboard_load_settings_failed', '載入設定失敗')
    }
  }

  function metadataUrls(tab: DashboardTab) {
    if (['general', 'analytics', 'selfRole'].includes(tab)) return []
    const base = `/api/guild/${state.selectedGuildId}`
    return [`${base}/channels`, ...(['ticket', 'leveling'].includes(tab) ? [`${base}/roles`] : [])]
  }

  async function loadGuildMetadata(tab: DashboardTab, fresh = false) {
    metadataRequest?.abort()
    const request = new AbortController()
    metadataRequest = request
    const urls = metadataUrls(tab).filter(url => fresh || Date.now() - (metadataLoadedAt.get(url) ?? 0) >= 60_000)
    state.loadingMetadata = urls.length > 0
    await Promise.all(urls.map(async url => {
      try {
        const result = await dashboardApi<{ textChannels?: DiscordOption[]; voiceChannels?: DiscordOption[]; roles?: DiscordOption[] }>(
          url, { signal: request.signal, fresh },
        )
        if (request.signal.aborted) return
        if (result.textChannels) state.textChannels = result.textChannels
        if (result.voiceChannels) state.voiceChannels = result.voiceChannels
        if (result.roles) state.roles = result.roles
        metadataLoadedAt.set(url, Date.now())
      } catch (error) {
        if (!request.signal.aborted) showError(error, 'dashboard_load_settings_failed', '載入設定失敗')
      }
    }))
    if (metadataRequest === request) state.loadingMetadata = false
  }

  async function selectGuild(guildId: string, options: { confirm?: boolean } = {}) {
    if (state.saving || !guildId || guildId === state.selectedGuildId) return
    if (options.confirm !== false && (!confirmDiscard() || !confirmIndependentDrafts())) return
    resetGuild(guildId)
    const url = new URL(window.location.href)
    url.searchParams.set('guild', guildId)
    history.replaceState(null, '', url)
    state.guildDirectoryOpen = false
    if (state.atHome) await loadOverview()
    else await loadCurrentTab()
  }

  function isIndependentTab(tab: DashboardTab) {
    return tab === 'analytics' || tab === 'selfRole' || tab === 'leveling'
  }

  async function loadCurrentTab(fresh = false) {
    if (!state.selectedGuildId) return
    const tab = state.currentTab
    await Promise.all([
      loadSection(tab, fresh),
      tab === 'leveling' ? undefined : loadGuildMetadata(tab, fresh),
      tab === 'ticket' && !fresh ? loadTicketHistory() : undefined,
    ])
  }

  async function switchTab(tab: DashboardTab) {
    if (state.saving) return
    if (!state.atHome && state.currentTab === tab) return
    if (!confirmIndependentDrafts()) return
    sectionRequest?.abort()
    overviewRequest?.abort()
    metadataRequest?.abort()
    ticketRequest?.abort()
    state.loadingSection = false
    state.loadingMetadata = false
    state.historyLoading = false
    state.atHome = false
    state.currentTab = tab
    state.sidebarOpen = false
    history.replaceState(null, '', `${window.location.pathname}${window.location.search}#${tab}`)
    await loadCurrentTab()
  }

  function openHome() {
    if (state.atHome || state.saving || !confirmIndependentDrafts()) return
    sectionRequest?.abort()
    ticketRequest?.abort()
    metadataRequest?.abort()
    state.loadingSection = false
    state.loadingMetadata = false
    state.historyLoading = false
    state.atHome = true
    state.sidebarOpen = false
    history.replaceState(null, '', `${window.location.pathname}${window.location.search}#home`)
    window.scrollTo({ top: 0, behavior: 'smooth' })
    void loadOverview()
  }

  async function loadSection(section: DashboardTab, fresh = false) {
    if (isIndependentTab(section) || !state.selectedGuildId) return
    if (!fresh && (state.dirtySections.has(section)
      || Date.now() - (sectionLoadedAt.get(section) ?? 0) < 15_000)) return
    sectionRequest?.abort()
    const request = new AbortController()
    sectionRequest = request
    const revision = dirtyVersions.get(section)
    state.loadingSection = true
    try {
      const data = await dashboardApi<Partial<DashboardSettings>>(
        `/api/guild/${state.selectedGuildId}/settings/${section}`, { signal: request.signal, fresh },
      )
      if (request.signal.aborted || revision !== dirtyVersions.get(section)) return
      mergeSettings(data)
      state.loadedSections.add(section)
      sectionLoadedAt.set(section, Date.now())
      markClean(section)
      applyLanguageDefaults(section)
      setStatus(i18n.t('settingsLoaded', '設定已載入'))
    } catch (error) {
      if (!request.signal.aborted) showError(error, 'dashboard_load_settings_failed', '載入設定失敗')
    } finally {
      if (sectionRequest === request) state.loadingSection = false
    }
  }

  function buildSavePayload(sections: DashboardTab[]): Partial<DashboardSettings> {
    const payload: Partial<DashboardSettings> = {}
    for (const section of sections) {
      if (section === 'general') payload.language = state.settings.language
      if (section === 'notifications') payload.notifications = clone(state.settings.notifications)
      if (section === 'welcome') payload.welcome = clone(state.settings.welcome)
      if (section === 'logs') payload.messageLogs = clone(state.settings.messageLogs)
      if (section === 'music') payload.music = clone(state.settings.music)
      if (section === 'privateRoom') payload.privateRoom = clone(state.settings.privateRoom)
      if (section === 'numberChain') {
        payload.numberChain = {
          ...clone(state.settings.numberChain),
          nextNumber: state.settings.numberChain.nextNumber,
        }
      }
      if (section === 'ticket') payload.ticket = clone(state.settings.ticket)
    }
    return payload
  }

  async function saveSettings(): Promise<boolean> {
    if (!state.selectedGuildId || state.saving || state.loadingSection) return false
    const sections = [...state.dirtySections]
    if (!sections.length) return true
    const versions = new Map(dirtyVersions)
    const revision = accountRevision
    state.saving = true
    try {
      const result = await dashboardApi<{ privateRoomWarning?: string }>(`/api/guild/${state.selectedGuildId}/settings`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(buildSavePayload(sections)),
        signal: guildRequest?.signal,
      })
      if (revision !== accountRevision) return false
      for (const section of sections) {
        if (versions.get(section) !== dirtyVersions.get(section)) continue
        markClean(section)
        sectionLoadedAt.delete(section)
      }
      state.enabledFeatureCount = null
      if (state.atHome) await loadOverview(true)
      else if (!state.dirtySections.has(state.currentTab)) await loadSection(state.currentTab, true)
      if (result.privateRoomWarning) {
        setStatus(result.privateRoomWarning)
        toast(result.privateRoomWarning, 'error')
        return false
      }
      const message = i18n.t('settingsSaved', '設定已儲存')
      setStatus(message)
      toast(message, 'success')
      return true
    } catch (error) {
      const message = error instanceof Error ? error.message : i18n.t('dashboard_save_failed', '儲存失敗')
      setStatus(message)
      toast(message, 'error')
      return false
    } finally {
      state.saving = false
    }
  }

  function resetSection(section: DashboardTab) {
    const defaults = createDefaultSettings()
    if (section === 'general') state.settings.language = defaults.language
    if (section === 'notifications') Object.assign(state.settings.notifications, defaults.notifications)
    if (section === 'welcome') Object.assign(state.settings.welcome, defaults.welcome)
    if (section === 'logs') Object.assign(state.settings.messageLogs, defaults.messageLogs)
    if (section === 'music') Object.assign(state.settings.music, defaults.music)
    if (section === 'privateRoom') Object.assign(state.settings.privateRoom, defaults.privateRoom)
    if (section === 'numberChain') Object.assign(state.settings.numberChain, defaults.numberChain)
    if (section === 'ticket') {
      Object.assign(state.settings.ticket, defaults.ticket)
      state.selectedTicketOptionId = 'general'
    }
    state.loadedSections.add(section)
    markDirty(section)
    applyLanguageDefaults()
    toast(i18n.t('sectionResetDone', '此區設定已重設，請儲存以套用。'), 'success')
  }

  async function sendWelcomePreview() {
    if (!state.selectedGuildId) return
    const signal = guildRequest?.signal
    try {
      const result = await dashboardApi<{ message?: string }>(`/api/guild/${state.selectedGuildId}/welcome/preview`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ welcome: state.settings.welcome }),
        signal,
      })
      if (signal?.aborted) return
      toast(result.message || i18n.t('welcomePreviewSent', '歡迎訊息預覽已送出'), 'success')
    } catch (error) {
      showError(error, 'welcomePreviewSendFailed', '預覽傳送失敗')
    }
  }

  async function resetNumberChainProgress() {
    if (!state.selectedGuildId) return
    const signal = guildRequest?.signal
    try {
      const result = await dashboardApi<{ nextNumber: number }>(`/api/guild/${state.selectedGuildId}/number-chain/reset`, { method: 'POST', signal })
      if (signal?.aborted) return
      state.settings.numberChain.nextNumber = result.nextNumber ?? 1
      toast(i18n.t('numberChainResetSuccess', '數字接龍進度已重設'), 'success')
    } catch (error) {
      showError(error, 'numberChainResetFailed', '重設失敗')
    }
  }

  async function sendTicketPanel() {
    if (!state.selectedGuildId) return
    const signal = guildRequest?.signal
    try {
      const result = await dashboardApi<{ message?: string }>(`/api/guild/${state.selectedGuildId}/ticket/panel`, { method: 'POST', signal })
      if (signal?.aborted) return
      toast(result.message || i18n.t('ticketPanelSent', '票券面板已送出'), 'success')
    } catch (error) {
      showError(error, 'ticketPanelSendFailed', '票券面板傳送失敗')
    }
  }

  function resetTicketHistory() {
    state.ticketHistory = []
    state.ticketHistoryLoaded = false
    state.ticketHistoryRetentionDays = 90
    state.ticketHistoryCleaned = 0
    state.pendingTranscriptDelete = ''
  }

  async function loadTicketHistory(fresh = false) {
    if (!state.selectedGuildId || state.historyLoading || state.ticketHistoryLoaded && !fresh) return
    ticketRequest?.abort()
    const request = new AbortController()
    ticketRequest = request
    state.historyLoading = true
    try {
      const result = await dashboardApi<{ files: TicketTranscript[]; retentionDays: number; cleaned: number }>(
        `/api/guild/${state.selectedGuildId}/ticket/transcripts`, { signal: request.signal, fresh },
      )
      if (request.signal.aborted) return
      state.ticketHistory = result.files || []
      state.ticketHistoryRetentionDays = Number(result.retentionDays || 90)
      state.ticketHistoryCleaned = Number(result.cleaned || 0)
      state.ticketHistoryLoaded = true
    } catch (error) {
      if (!request.signal.aborted) showError(error, 'ticket_history_load_failed', '歷史紀錄載入失敗')
    } finally {
      if (ticketRequest === request) state.historyLoading = false
    }
  }

  async function deleteTranscript(file: TicketTranscript) {
    if (!state.selectedGuildId || !file.name) return
    const signal = guildRequest?.signal
    try {
      const result = await dashboardApi<{ message?: string }>(
        `/api/guild/${state.selectedGuildId}/ticket/transcript/${encodeURIComponent(file.name)}`,
        { method: 'DELETE', signal },
      )
      if (signal?.aborted) return
      state.ticketHistory = state.ticketHistory.filter((item) => item.name !== file.name)
      state.pendingTranscriptDelete = ''
      toast(result.message || i18n.t('ticket_history_delete_success', '歷史紀錄已刪除'), 'success')
    } catch (error) {
      showError(error, 'ticket_history_delete_failed', '刪除失敗')
    }
  }

  function addTicketOption() {
    const option = createDefaultTicketOption({
      welcomeMessage: i18n.t('ticket_default_welcome_message', ''),
    })
    state.settings.ticket.options.push(option)
    state.selectedTicketOptionId = option.id
    markDirty('ticket')
  }

  function deleteTicketOption(optionId: string) {
    if (state.settings.ticket.options.length <= 1) {
      toast(i18n.t('ticket_option_delete_blocked', '至少需要保留一個票券類型'), 'error')
      return
    }
    state.settings.ticket.options = state.settings.ticket.options.filter((option) => option.id !== optionId)
    state.selectedTicketOptionId = state.settings.ticket.options[0]?.id || ''
    markDirty('ticket')
    toast(i18n.t('ticket_option_deleted', '票券類型已刪除'), 'success')
  }

  function beforeUnload(event: BeforeUnloadEvent) {
    if (!hasDirtyChanges.value && ![...draftChecks].some(check => check())) return
    event.preventDefault()
    event.returnValue = ''
  }

  return {
    state,
    i18n,
    manageableGuilds,
    invitationalGuilds,
    currentGuild,
    hasDirtyChanges,
    initialize,
    loadGuilds,
    loadGuildMetadata,
    metadataUrls,
    loadCurrentTab,
    checkSession,
    registerDraft,
    selectGuild,
    switchTab,
    openHome,
    loadSection,
    saveSettings,
    resetSection,
    markDirty,
    applyLanguageDefaults,
    confirmDiscard,
    sendWelcomePreview,
    resetNumberChainProgress,
    sendTicketPanel,
    loadTicketHistory,
    deleteTranscript,
    addTicketOption,
    deleteTicketOption,
    toast,
    dismissToast,
    beforeUnload,
  }
}

let dashboardStore: ReturnType<typeof createDashboardStore> | null = null

export function useDashboard() {
  if (!dashboardStore) dashboardStore = createDashboardStore()
  return dashboardStore
}

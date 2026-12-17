<script setup lang="ts">
import { computed, ref } from 'vue'
import type { DashboardTabDefinition } from '../types/dashboard'
import { dashboardLogout } from '../composables/useDashboardApi'
import { useDashboard } from '../composables/useDashboard'

const dashboard = useDashboard()
defineProps<{ securityAvailable?: boolean; securityOpen?: boolean }>()
const emit = defineEmits<{ openSecurity: []; closeSecurity: [] }>()
const logoutConfirmOpen = ref(false)

const tabs = computed<DashboardTabDefinition[]>(() => [
  { id: 'general', labelKey: 'tabs_general', fallback: '一般設定', caption: dashboard.i18n.t('dashboard_nav_general_caption', '語言與基礎偏好'), icon: '01' },
  { id: 'notifications', labelKey: 'tabs_notifications', fallback: '通知設定', caption: dashboard.i18n.t('dashboard_nav_notifications_caption', '成員與語音通知'), icon: '02' },
  { id: 'logs', labelKey: 'tabs_logs', fallback: '日誌紀錄', caption: dashboard.i18n.t('dashboard_nav_logs_caption', '事件記錄與排除規則'), icon: '03' },
  { id: 'music', labelKey: 'tabs_music', fallback: '音樂設定', caption: dashboard.i18n.t('dashboard_nav_music_caption', '播放行為與統計'), icon: '04' },
  { id: 'privateRoom', labelKey: 'tabs_privateRoom', fallback: '私人房間', caption: dashboard.i18n.t('dashboard_nav_private_room_caption', '動態語音房間'), icon: '05' },
  { id: 'welcome', labelKey: 'tabs_welcome', fallback: '歡迎訊息', caption: dashboard.i18n.t('dashboard_nav_welcome_caption', '新成員迎賓流程'), icon: '06' },
  { id: 'numberChain', labelKey: 'tabs_numberChain', fallback: '數字接龍', caption: dashboard.i18n.t('dashboard_nav_number_chain_caption', '頻道與遊戲進度'), icon: '07' },
  { id: 'ticket', labelKey: 'tabs_ticket', fallback: '票券系統', caption: dashboard.i18n.t('dashboard_nav_ticket_caption', '客服流程與歷史'), icon: '08' },
  { id: 'selfRole', labelKey: 'self_role_title_section', fallback: '', caption: dashboard.i18n.t('self_role_nav', ''), icon: '10' },
  { id: 'analytics', labelKey: 'tabs_analytics', fallback: '活動分析', caption: dashboard.i18n.t('analytics_nav_caption', '活躍人數與成員留存'), icon: '09' },
  { id: 'leveling', labelKey: 'leveling_title', fallback: '等級與經驗值', caption: dashboard.i18n.t('leveling_nav', 'XP、排行榜與身分組獎勵'), icon: '11' },
])

function requestLogout() {
  dashboard.state.sidebarOpen = false
  logoutConfirmOpen.value = true
}

function logout() {
  window.addEventListener('pagehide', dashboardLogout, { once: true })
  window.location.assign('/auth/logout')
}

function goHome() {
  emit('closeSecurity')
  dashboard.openHome()
}

function goToTab(id: DashboardTabDefinition['id']) {
  emit('closeSecurity')
  dashboard.switchTab(id)
}
</script>

<template>
  <aside class="nr-sidebar" :class="{ 'is-open': dashboard.state.sidebarOpen }">
    <button type="button" class="nr-sidebar-scrim" :aria-label="dashboard.i18n.t('dashboard_close_menu', '關閉選單')" @click="dashboard.state.sidebarOpen = false" />
    <div class="nr-sidebar-panel">
      <button type="button" class="nr-brand" :aria-label="dashboard.i18n.t('dashboard_return_home', '返回控制台首頁')" @click="goHome">
        <span class="nr-brand-mark"><img v-if="dashboard.state.bot?.avatarUrl" :src="dashboard.state.bot.avatarUrl" :alt="dashboard.state.bot.username" referrerpolicy="no-referrer"><template v-else>N</template><i /></span>
        <span><strong>{{ dashboard.state.bot?.username || 'NoRule' }}</strong><small>{{ dashboard.i18n.t('dashboard_brand_console', 'BOT 控制台') }}</small></span>
      </button>

      <nav class="nr-nav" :aria-label="dashboard.i18n.t('dashboard_navigation', '控制面板功能')">
        <p>MODULE INDEX / {{ dashboard.i18n.t('dashboard_workspace', '工作區') }}</p>
        <button
          v-for="tab in tabs"
          :key="tab.id"
          type="button"
          class="nr-nav-item"
          :class="{ active: !securityOpen && !dashboard.state.atHome && dashboard.state.currentTab === tab.id }"
          @click="goToTab(tab.id)"
        >
          <span class="nr-nav-icon">{{ tab.icon }}</span>
          <span><strong>{{ dashboard.i18n.t(tab.labelKey, tab.fallback) }}</strong><small>{{ tab.caption }}</small></span>
          <i v-if="dashboard.state.dirtySections.has(tab.id)" class="nr-dirty-dot" :title="dashboard.i18n.t('unsavedChangesBadge', '有未儲存的變更')" />
        </button>
        <button v-if="securityAvailable" class="nr-nav-item" :class="{ active: securityOpen }"
          type="button" :aria-current="securityOpen ? 'page' : undefined" @click="emit('openSecurity')">
          <span style="grid-column: 1 / -1"><strong>{{ dashboard.i18n.t('honeypot_title', 'Security center') }}</strong></span>
        </button>
      </nav>

      <div class="nr-sidebar-foot">
        <button type="button" class="nr-server-directory" @click="dashboard.state.guildDirectoryOpen = true">
          <img v-if="dashboard.currentGuild.value?.iconUrl" class="nr-guild-mini is-image" :src="dashboard.currentGuild.value.iconUrl" :alt="dashboard.currentGuild.value.name" referrerpolicy="no-referrer">
          <span v-else class="nr-guild-mini">{{ dashboard.currentGuild.value?.name?.slice(0, 2).toUpperCase() || 'NR' }}</span>
          <span><strong>{{ dashboard.currentGuild.value?.name || dashboard.i18n.t('dashboard_select_guild', '選擇伺服器') }}</strong><small>{{ dashboard.i18n.t('dashboard_manage_invite_bot', '管理與邀請 Bot') }}</small></span>
          <i>↗</i>
        </button>
        <div v-if="dashboard.state.user" class="nr-account">
          <img v-if="dashboard.state.user.avatarUrl" :src="dashboard.state.user.avatarUrl" :alt="dashboard.state.user.username" referrerpolicy="no-referrer" />
          <span v-else class="nr-avatar-fallback">{{ dashboard.state.user.username.slice(0, 1).toUpperCase() }}</span>
          <span><strong>{{ dashboard.state.user.username }}</strong><small>{{ dashboard.i18n.t('dashboard_discord_admin', 'Discord 管理者') }}</small></span>
          <button type="button" :aria-label="dashboard.i18n.t('logoutBtn', '登出')" @click="requestLogout">↪</button>
        </div>
        <DashboardExternalLinks />
      </div>
    </div>
  </aside>

  <DashboardModal
    :open="logoutConfirmOpen"
    :title="dashboard.i18n.t('logout_confirm_title', '確認登出')"
    :description="dashboard.i18n.t('logout_confirm_description', '登出後，需要再次透過 Discord 驗證才能管理伺服器。')"
    @close="logoutConfirmOpen = false"
  >
    <div class="nr-logout-confirm">
      <span>↪</span>
      <div><strong>{{ dashboard.i18n.t('logout_confirm_question', '確定要登出 NoRule Bot 控制台嗎？') }}</strong><p v-if="dashboard.hasDirtyChanges.value">{{ dashboard.i18n.t('logout_unsaved_warning', '目前仍有未儲存的設定，登出後這些變更會遺失。') }}</p></div>
    </div>
    <template #footer><button type="button" class="nr-button" @click="logoutConfirmOpen = false">{{ dashboard.i18n.t('cancelBtn', '取消') }}</button><button type="button" class="nr-button is-danger" @click="logout">{{ dashboard.i18n.t('logout_confirm_button', '確認登出') }}</button></template>
  </DashboardModal>
</template>

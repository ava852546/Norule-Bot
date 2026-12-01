export type RoleMode = 'TOGGLE' | 'SINGLE' | 'MULTIPLE' | 'ADD_ONLY' | 'REMOVE_ONLY'
export type RoleLayout = 'BUTTONS' | 'SELECT'
export type RoleStyle = 'SECONDARY' | 'PRIMARY' | 'SUCCESS' | 'DANGER'
export type RolePanelStatus = 'draft' | 'published' | 'disabled' | 'message_lost' | 'deleting' | 'delete_failed'

export interface RolePanelState {
  status: RolePanelStatus
  reason: string
  cleanupPending: boolean
}

export interface RoleItem {
  roleId: string
  label: string
  style: RoleStyle
  emoji: string
  enabled: boolean
  capacity: number
}

export interface RolePanel {
  id: string
  version: number
  name: string
  title: string
  description: string
  color: string
  image: string
  thumbnail: string
  footer: string
  placeholder: string
  layout: RoleLayout
  mode: RoleMode
  enabled: boolean
  min: number
  max: number
  channelId: string
  messageId: string
  items: RoleItem[]
}

export interface RoleSettings {
  revision: number
  globalLimit: number
  retentionDays: number
  cooldownSeconds: number
  removeUnqualified: boolean
  groups: { id: string; max: number; conflict: 'REPLACE' | 'REJECT'; roleIds: string[] }[]
  rules: { roleId: string; condition: 'ALL' | 'ANY' | 'NONE'; requires: string[] }[]
}

export interface RoleAudit {
  memberId: string
  panel: string
  roleId: string
  added: boolean
  at: number
}

export interface RoleDashboard {
  panels: RolePanel[]
  panelStates: Record<string, RolePanelState>
  settings: RoleSettings
  channels: { id: string; name: string }[]
  roles: { id: string; name: string }[]
  assignable: string[]
  days: number
  totals: { added: number; removed: number }
}

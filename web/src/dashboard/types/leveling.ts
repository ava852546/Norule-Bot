export type VoiceXpField = 'voice.xpPerMinute' | 'voice.minimumHumans' | 'voice.dailyCap' | 'options.voiceSettlementSeconds'
export interface VoiceXpRange { min: number; max: number }

export interface LevelingSettings {
  revision: number
  enabled: boolean
  zone: string
  formula: { quadratic: number; linear: number; base: number; maximumLevel: number }
  text: { minimumXp: number; maximumXp: number; cooldownSeconds: number; minimumLength: number; dailyCap: number; duplicateSeconds: number; allowNonAlphanumeric: boolean }
  voice: { xpPerMinute: number; minimumHumans: number; dailyCap: number; allowSelfMute: boolean; allowSelfDeafen: boolean; allowServerDeafen: boolean; allowStage: boolean; allowPrivateRooms: boolean }
  voiceLimits: Record<VoiceXpField, VoiceXpRange>
  excludedChannels: string[]
  excludedRoles: string[]
  rewardMode: 'STACK' | 'REPLACE'
  options: {
    voiceSettlementSeconds: number
    leaderboardExcludedMembers: string[]
    multiplierCap: number
    multipliers: Array<{
      scope: 'SERVER' | 'ROLE' | 'CHANNEL' | 'VOICE_CHANNEL' | 'WEEKEND' | 'SCHEDULED'
      target: string
      factor: number
      start: string
      end: string
    }>
    rankStyle: { background: number; accent: number; image: string }
  }
  notification: LevelNotificationSettings
}

export interface LevelNotificationSettings {
  destination: 'OFF' | 'ORIGINAL' | 'CHANNEL'
  channelId: string
  embed: boolean
  when: 'EVERY_LEVEL' | 'MILESTONE' | 'SPECIFIC' | 'REWARD'
  milestone: number
  specificLevels: number[]
  color: number
  image: string
  mention: boolean
  title: string
  template: string
  showAvatar: boolean
  showXp: boolean
  showRank: boolean
  showProgress: boolean
  showRewards: boolean
  deleteAfterSeconds: number
}

export interface LevelNoticePreview {
  content?: string
  embeds?: Array<{
    title?: string
    description?: string
    color?: number
    thumbnail?: { url: string }
    image?: { url: string }
    fields?: Array<{ name: string; value: string }>
  }>
}

export interface LevelNoticeStatus {
  eventId: string
  userId: string
  channelId: string
  oldLevel: number
  newLevel: number
  at: string
  status: 'QUEUED' | 'SENT' | 'SKIPPED' | 'FAILED' | 'RETRY'
  reason: string
}

export interface LevelingSummary {
  today: string
  members: number
  rewards: number
  days: Array<{ day: string; textXp: number; voiceXp: number; levelUps: number }>
  distribution: Array<{ level: number; members: number }>
}

export interface LevelingBoard {
  members: Array<{ userId: string; name: string; xp: number; level: number }>
  total: number
  page: number
  pageSize: number
  targetRank: number
}

export interface LevelingMember {
  userId: string
  name: string
  level: number
  rank: number
  totalXp: number
}

export interface LevelingReward {
  roleId: string
  name: string
  level: number
  state: 'ACTIVE' | 'INVALID' | 'BLOCKED' | 'UNVERIFIED' | 'DISABLED'
  ruleVersion: string
  issueCode?: string
  deliveryIssueCode?: string
}

export interface LevelingAudit {
  id: string
  actorId: string
  action: string
  at: string
  detail: string
}

export interface LevelingSettings {
  revision: number
  enabled: boolean
  zone: string
  formula: { quadratic: number; linear: number; base: number; maximumLevel: number }
  text: { minimumXp: number; maximumXp: number; cooldownSeconds: number; minimumLength: number; dailyCap: number; duplicateSeconds: number; allowNonAlphanumeric: boolean }
  voice: { xpPerMinute: number; minimumHumans: number; dailyCap: number; allowSelfMute: boolean; allowSelfDeafen: boolean; allowServerDeafen: boolean; allowStage: boolean; allowPrivateRooms: boolean }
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
  notification: {
    destination: 'OFF' | 'ORIGINAL' | 'CHANNEL' | 'DIRECT'
    channelId: string
    embed: boolean
    when: 'EVERY_LEVEL' | 'MILESTONE' | 'REWARD'
    milestone: number
    color: number
    image: string
    mention: boolean
    template: string
  }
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
}

export interface LevelingAudit {
  id: string
  actorId: string
  action: string
  at: string
  detail: string
}

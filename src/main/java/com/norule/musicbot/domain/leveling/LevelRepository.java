package com.norule.musicbot.domain.leveling;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

public interface LevelRepository {
    long MAX_XP = 1_000_000_000_000L;

    enum Source { TEXT, VOICE, MANUAL }
    enum Ranking { TOTAL, TEXT, VOICE }
    enum Adjustment { ADD, REMOVE, SET, RESET }
    enum JobKind { ROLES, NOTIFICATION }

    record Reward(int level, long roleId) {
        public Reward {
            if (level < 1 || level > 1_000 || roleId < 1) {
                throw new IllegalArgumentException("Invalid level reward");
            }
        }
    }

    record Job(long guildId, long userId, String key, JobKind kind, long generation, int attempts,
               long channelId, int oldLevel, int level, long xp) {}

    enum NoticeStatus { QUEUED, SENT, SKIPPED, FAILED, RETRY }

    enum NoticeReason {
        LEVEL_UP, DISABLED, CONDITION, NO_REWARD, MEMBER_MISSING, LEVEL_CHANGED, PROFILE_RESET,
        GUILD_UNAVAILABLE, CHANNEL_MISSING, UNSUPPORTED_CHANNEL, CANNOT_SEND, MISSING_EMBED_PERMISSION,
        DISCORD_PERMISSION, DM_CLOSED, TIMEOUT, DISCORD_ERROR, ROLE_UNAVAILABLE, SENT
    }

    record NoticeResult(long guildId, String eventId, long userId, long channelId, int oldLevel, int newLevel, Instant at,
                        NoticeStatus status, NoticeReason reason) {}

    record Audit(long id, long actorId, String action, Instant at, String detail) {}

    record ImportedProfile(long userId, long textXp, long voiceXp, long manualXp) {
        public ImportedProfile {
            if (userId < 1 || textXp < 0 || textXp > MAX_XP || voiceXp < 0 || voiceXp > MAX_XP
                    || manualXp < -2 * MAX_XP || manualXp > MAX_XP || textXp + voiceXp + manualXp < 0
                    || textXp + voiceXp + manualXp > MAX_XP) {
                throw new IllegalArgumentException("Invalid imported XP profile");
            }
        }

        public long total() { return textXp + voiceXp + manualXp; }
    }

    record Profile(long userId, long textXp, long voiceXp, long manualXp, int level, boolean present) {
        public long totalXp() {
            return textXp + voiceXp + manualXp;
        }
    }

    record Award(long guildId, long userId, long channelId, Source source, String eventKey, Instant occurredAt,
                 LocalDate day, int amount, int dailyCap, int cooldownSeconds, int duplicateSeconds,
                 String fingerprint, long settingsRevision) {}

    record VoiceProgress(long guildId, long userId, LocalDate day, long revision, Instant at, long millis, long weightedXp) {}

    record VoiceCheckpoint(VoiceProgress progress, Award award) {}

    record MemberRank(Profile profile, long rank) {}

    record RankSnapshot(MemberRank member, LevelFormula formula, LevelOptions.RankStyle style) {
        public RankProgress progress() {
            Profile profile = member.profile();
            int level = profile.level();
            if (level == formula.maximumLevel()) {
                return new RankProgress(0, 0);
            }
            long start = formula.threshold(level);
            return new RankProgress(profile.totalXp() - start, formula.threshold(level + 1) - start);
        }
    }

    record RankProgress(long earned, long required) {
        public boolean maxLevel() { return required == 0; }
        public long remaining() { return required - earned; }
        public int percent() { return maxLevel() ? 100 : (int) (100 * earned / required); }
        public double fraction() { return maxLevel() ? 1.0 : (double) earned / required; }
    }

    record RankedMember(long userId, int level, long xp) {}

    record Leaderboard(List<RankedMember> members, long total, int page, int pageSize, long targetRank) {}

    record DayStats(LocalDate day, long textXp, long voiceXp, long levelUps) {}

    record LevelCount(int level, long members) {}

    record FormulaImpact(long members, long increases, long decreases) {}

    record SettingsVersion(LevelSettings settings, long revision) {}

    List<Long> configuredGuilds();

    SettingsVersion settings(long guildId);

    SettingsVersion saveSettings(long guildId, long actorId, long revision, LevelSettings settings, Instant now);

    FormulaImpact previewFormula(long guildId, LevelFormula formula);

    List<Award> award(List<Award> awards);
    List<VoiceProgress> recentVoiceProgress(Instant since, int limit);
    void checkpointVoice(List<VoiceCheckpoint> checkpoints, Instant expireBefore);

    void membership(long guildId, long userId, boolean present, Instant observedAt);

    MemberRank rank(long guildId, long userId);
    RankSnapshot rankSnapshot(long guildId, long userId);

    Leaderboard leaderboard(long guildId, Ranking ranking, LocalDate from, LocalDate through, int page, int pageSize);

    Leaderboard leaderboard(long guildId, Ranking ranking, LocalDate from, LocalDate through, int page, int pageSize, long targetUser);

    List<DayStats> dailyStats(long guildId, LocalDate from, LocalDate through);

    List<LevelCount> levelDistribution(long guildId);

    Profile adjust(long guildId, long actorId, long userId, Adjustment operation, long amount, String key, Instant now);

    SettingsVersion resetGuild(long guildId, long actorId, long revision, String key, Instant now);

    SettingsVersion importProfiles(long guildId, long actorId, long revision, String key,
                                  List<ImportedProfile> profiles, Set<Long> currentMembers, Instant now);

    List<Profile> profiles(long guildId, long afterId, int limit);

    List<Audit> audits(long guildId, long beforeId, int limit);

    List<Reward> rewards(long guildId);

    void updateReward(long guildId, long actorId, Reward reward, boolean add, Instant now);

    void updateReward(long guildId, long actorId, long revision, List<Reward> expected, Reward reward, boolean add, Instant now);

    void syncRoles(long guildId, long userId, Instant now);

    Set<Long> managedRoles(long guildId, long userId);

    void roleGrant(long guildId, long userId, long roleId, boolean granted);

    String recordRewardGrant(Job job, long roleId);

    Set<Long> notificationRewards(Job job);

    List<NoticeResult> recentNotices(long guildId);

    List<Job> pendingJobs(Instant now, int limit);

    boolean jobCurrent(Job job);

    boolean finishJob(Job job, Instant retryAt, NoticeResult result);
}

package com.norule.musicbot.service.leveling;

import com.norule.musicbot.discord.bot.gateway.command.registry.DiscordCommandCatalog;
import com.norule.musicbot.domain.leveling.LevelFormula;
import com.norule.musicbot.domain.leveling.LevelOptions;
import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelRepository.Adjustment;
import com.norule.musicbot.domain.leveling.LevelRepository.Award;
import com.norule.musicbot.domain.leveling.LevelRepository.NoticeReason;
import com.norule.musicbot.domain.leveling.LevelRepository.NoticeStatus;
import com.norule.musicbot.domain.leveling.LevelRepository.Ranking;
import com.norule.musicbot.domain.leveling.LevelRepository.Source;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.domain.roles.RoleAssignmentReason;
import com.norule.musicbot.storage.sqlite.LevelingSqliteRepository;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class LevelingServiceTest {
    private static final long GUILD = 42;
    private static final long ADMIN = 501;
    private static final Instant NOW = Instant.parse("2026-12-01T16:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    @TempDir Path temp;
    private SqliteDatabase database;
    private LevelingSqliteRepository repository;

    @BeforeEach
    void createDatabase() {
        database = new SqliteDatabase(temp.resolve("shared.db"));
        repository = new LevelingSqliteRepository(database);
    }

    @Test
    void formulaUsesCumulativeThresholdsAndCapsLevels() {
        var formula = LevelFormula.DEFAULT;
        assertEquals(0, formula.threshold(0));
        assertEquals(100, formula.threshold(1));
        assertEquals(255, formula.threshold(2));
        assertEquals(475, formula.threshold(3));
        assertEquals(2, formula.levelFor(474));
        assertEquals(3, formula.levelFor(475));
        assertEquals(formula.maximumLevel(), formula.levelFor(Long.MAX_VALUE));
        assertThrows(IllegalArgumentException.class, () -> new LevelFormula(-1, 0, 100, 100));
    }

    @Test
    void rankSnapshotMatchesAdjustmentAuditAndAllTimeLeaderboard() throws Exception {
        long user = 17;
        LocalDate day = LocalDate.of(2026, 12, 1);
        try (var service = new LevelingService(repository, CLOCK)) {
            var settings = LevelSettings.DEFAULT.withEnabled(true);
            long revision = service.saveSettings(GUILD, ADMIN, 0, settings).revision();
            var award = new Award(GUILD, user, 8, Source.TEXT, "rank-message", NOW, day, 105, 1_000, 0, 0, null, revision);
            assertEquals(List.of(award), repository.award(List.of(award)));
            service.adjust(GUILD, ADMIN, user, Adjustment.REMOVE, 6, "rank-adjustment");
            var snapshot = service.rankSnapshot(GUILD, user);
            var profile = snapshot.member().profile();
            assertEquals(105, profile.textXp());
            assertEquals(0, profile.voiceXp());
            assertEquals(-6, profile.manualXp());
            assertEquals(99, profile.totalXp());
            assertEquals(0, profile.level());
            assertEquals(99, snapshot.progress().percent());
            assertEquals(1, snapshot.progress().remaining());
            assertEquals(0.99, snapshot.progress().fraction());
            assertEquals(1, snapshot.member().rank());
            var board = service.leaderboard(GUILD, Ranking.TOTAL, LevelingService.Period.ALL, 1, 10, user);
            assertEquals(snapshot.member().rank(), board.targetRank());
            assertEquals(new LevelRepository.RankedMember(user, profile.level(), profile.totalXp()), board.members().getFirst());
            assertTrue(service.audits(GUILD, Long.MAX_VALUE, 10).stream().anyMatch(audit ->
                    audit.actorId() == ADMIN && audit.action().equals("xp_remove") && audit.detail().startsWith(user + " 105 ")));
            try (var connection = database.open();
                 var query = connection.prepareStatement("""
                         SELECT source, amount FROM level_xp_transactions WHERE guild_id = ? AND user_id = ? AND event_key = ?
                         """)) {
                query.setLong(1, GUILD);
                query.setLong(2, user);
                query.setString(3, "manual:rank-adjustment");
                try (var row = query.executeQuery()) {
                    assertTrue(row.next());
                    assertEquals("MANUAL", row.getString("source"));
                    assertEquals(-6, row.getLong("amount"));
                }
            }
            service.adjust(GUILD, ADMIN, user, Adjustment.ADD, 1, "rank-100");
            var next = service.rankSnapshot(GUILD, user);
            assertEquals(100, next.member().profile().totalXp());
            assertEquals(1, next.member().profile().level());
            assertEquals(0, next.progress().percent());

            var shorter = new LevelFormula(0, 0, 99, 1);
            var capped = new LevelSettings(settings.enabled(), settings.zone(), shorter, settings.text(), settings.voice(),
                    settings.excludedChannels(), settings.excludedRoles(), settings.rewardMode(), settings.notification(),
                    settings.options());
            service.saveSettings(GUILD, ADMIN, revision, capped);
            var max = service.rankSnapshot(GUILD, user);
            assertEquals(shorter, max.formula());
            assertTrue(max.progress().maxLevel());
            assertEquals(100, max.progress().percent());
            assertEquals(1.0, max.progress().fraction());
            assertEquals(99, snapshot.progress().percent());
        }
    }

    @Test
    void staleDiscordRewardEditorCannotReplaceDashboardChangesOrWriteToAnotherGuild() {
        var reward = new LevelRepository.Reward(4, 8);
        try (var service = new LevelingService(repository, CLOCK)) {
            var screen = service.settings(GUILD);
            var displayedRewards = service.rewards(GUILD);
            // A Dashboard write uses the same service and repository as the Discord panel.
            service.updateReward(GUILD, ADMIN, reward, true);
            assertThrows(ConcurrentModificationException.class, () -> service.updateReward(GUILD, ADMIN, screen.revision(),
                    displayedRewards, new LevelRepository.Reward(5, reward.roleId()), true));
            assertEquals(List.of(reward), new LevelingSqliteRepository(database).rewards(GUILD));
            assertTrue(service.rewards(GUILD + 1).isEmpty());
            service.updateReward(GUILD, ADMIN, screen.revision(), List.of(reward), reward, false);
            assertTrue(service.rewards(GUILD).isEmpty());
        }
    }

    @Test
    void textChecksNormalizedDuplicatesCooldownDailyCapAndGuildIsolation() {
        var defaults = LevelSettings.DEFAULT;
        var settings = new LevelSettings(true, ZoneId.of("Asia/Taipei"), defaults.formula(),
                new LevelSettings.Text(20, 20, 60, 3, 30, 600, false), defaults.voice(),
                Set.of(80L), Set.of(91L), defaults.rewardMode(), defaults.notification(), defaults.options());
        try (var service = new LevelingService(repository, CLOCK)) {
            service.text(GUILD, 1, 8, 0, Set.of(), 90, NOW, "disabled message");
            service.saveSettings(GUILD, ADMIN, 0, settings);
            service.text(GUILD, 1, 8, 80, Set.of(), 91, NOW, "blocked parent");
            service.text(GUILD, 1, 8, 0, Set.of(91L), 92, NOW, "blocked role");
            service.text(GUILD, 1, 8, 0, Set.of(), 93, NOW, "<:emoji:12345>");
            service.text(GUILD, 1, 8, 0, Set.of(), 100, NOW, "ＴＥＳＴ　message");
            service.text(GUILD, 1, 9, 0, Set.of(), 101, NOW.plusSeconds(45), "other channel");
            service.text(GUILD, 1, 9, 0, Set.of(), 102, NOW.plusSeconds(60), " test\u200b   message ");
            service.text(GUILD, 1, 9, 0, Set.of(), 100, NOW.plusSeconds(61), "replayed message id");
            service.text(GUILD, 1, 9, 0, Set.of(), 103, NOW.plusSeconds(62), "another message");
            service.text(GUILD + 1, 1, 9, 0, Set.of(), 105, NOW.plusSeconds(62), "different guild");
        }
        assertEquals(30, repository.rank(GUILD, 1).profile().textXp());
        assertEquals(0, repository.rank(GUILD + 1, 1).profile().totalXp());
        assertEquals(30, repository.dailyStats(GUILD, LocalDate.parse("2026-12-02"), LocalDate.parse("2026-12-02")).getFirst().textXp());
        assertTrue(repository.dailyStats(GUILD, LocalDate.parse("2026-12-01"), LocalDate.parse("2026-12-01")).isEmpty());
    }

    @Test
    void voiceAccumulatesOnlyObservedTimeAcrossChannelsAndStopsAtDisconnect() {
        try (var service = new LevelingService(repository, CLOCK)) {
            var active = service.saveSettings(GUILD, ADMIN, 0, LevelSettings.DEFAULT.withEnabled(true));
            var voice = new VoiceXpService(service);
            Map<Long, Set<Long>> eligible = Map.of(2L, Set.of(), 3L, Set.of());
            voice.observe(GUILD, 1, active, eligible, NOW);
            voice.observe(GUILD, 1, active, Map.of(), NOW.plusSeconds(30));
            voice.observe(GUILD, 3, active, eligible, NOW.plusSeconds(30));
            voice.observe(GUILD, 3, active, eligible, NOW.plusSeconds(30));
            voice.observe(GUILD, 3, active, eligible, NOW.plusSeconds(60));
            voice.discontinue(GUILD);
            voice.observe(GUILD, 3, active, eligible, NOW.plusSeconds(600));
            voice.observe(GUILD, 3, active, Map.of(), NOW.plusSeconds(659));
        }
        assertEquals(5, repository.rank(GUILD, 2).profile().voiceXp());
        assertEquals(5, repository.rank(GUILD, 3).profile().voiceXp());
        assertEquals(0, repository.rank(GUILD, 4).profile().voiceXp());
    }

    @Test
    void voiceRestartsFromACommittedPartialMinuteWithoutCountingDowntime() {
        Map<Long, Set<Long>> eligible = Map.of(2L, Set.of(), 3L, Set.of());
        try (var service = new LevelingService(repository, CLOCK)) {
            var active = service.saveSettings(GUILD, ADMIN, 0, LevelSettings.DEFAULT.withEnabled(true));
            var voice = new VoiceXpService(service);
            voice.observe(GUILD, 9, active, eligible, NOW);
            voice.observe(GUILD, 9, active, eligible, NOW.plusSeconds(35));
        }
        assertEquals(0, repository.rank(GUILD, 2).profile().voiceXp());
        try (var service = new LevelingService(new LevelingSqliteRepository(database), Clock.fixed(NOW.plusSeconds(100), ZoneOffset.UTC))) {
            var voice = new VoiceXpService(service);
            voice.observe(GUILD, 9, service.active(GUILD), eligible, NOW.plusSeconds(100));
            voice.observe(GUILD, 9, service.active(GUILD), eligible, NOW.plusSeconds(125));
        }
        assertEquals(5, repository.rank(GUILD, 2).profile().voiceXp());
    }

    @Test
    void replayedAwardAndConcurrentWritersOnlyGrantOnce() throws Exception {
        long revision = repository.saveSettings(GUILD, ADMIN, 0, LevelSettings.DEFAULT.withEnabled(true), NOW).revision();
        var award = award(1, "same-event", revision);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var other = new LevelingSqliteRepository(database);
            var one = pool.submit(() -> { start.await(); repository.award(List.of(award)); return null; });
            var two = pool.submit(() -> { start.await(); other.award(List.of(award)); return null; });
            start.countDown();
            one.get();
            two.get();
        }
        assertEquals(150, repository.rank(GUILD, 1).profile().totalXp());
        assertEquals(1, repository.rank(GUILD, 1).profile().level());
        assertEquals(1, repository.dailyStats(GUILD, award.day(), award.day()).getFirst().levelUps());
    }

    @Test
    void ledgerAndProfileRollBackWhenDailyStatisticsFail() throws Exception {
        long revision = repository.saveSettings(GUILD, ADMIN, 0, LevelSettings.DEFAULT.withEnabled(true), NOW).revision();
        database.write("test", "fixture", com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority.CRITICAL, connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TRIGGER leveling_test_abort BEFORE INSERT ON level_daily_stats BEGIN SELECT RAISE(ABORT, 'failed daily'); END");
            }
            return null;
        });
        var award = award(1, "atomic-event", revision);
        assertThrows(IllegalStateException.class, () -> repository.award(List.of(award)));
        assertEquals(0, repository.rank(GUILD, 1).profile().totalXp());
        database.write("test", "fixture", com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority.CRITICAL, connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("DROP TRIGGER leveling_test_abort");
            }
            return null;
        });
        repository.award(List.of(award));
        assertEquals(150, repository.rank(GUILD, 1).profile().totalXp());
    }

    @Test
    void rankingUsesNumericTieBreakAndRetainsFormerMemberXp() {
        long revision = repository.saveSettings(GUILD, ADMIN, 0, LevelSettings.DEFAULT.withEnabled(true), NOW).revision();
        var two = award(2, "two", revision);
        var ten = award(10, "ten", revision);
        repository.award(List.of(ten, two));
        var board = repository.leaderboard(GUILD, Ranking.TOTAL, two.day(), two.day(), 1, 10);
        assertEquals(List.of(2L, 10L), board.members().stream().map(LevelRepository.RankedMember::userId).toList());
        assertEquals(2, repository.rank(GUILD, 10).rank());
        repository.membership(GUILD, 2, false, NOW.plusSeconds(10));
        assertEquals(1, repository.rank(GUILD, 10).rank());
        assertEquals(0, repository.rank(GUILD, 2).rank());
        assertEquals(150, repository.rank(GUILD, 2).profile().totalXp());
        repository.membership(GUILD, 2, true, NOW.plusSeconds(20));
        assertEquals(1, repository.rank(GUILD, 2).rank());
    }

    @Test
    void revisionsGuardBulkChangesAndManualXpDoesNotInflateActivity() {
        long revision = repository.saveSettings(GUILD, ADMIN, 0, LevelSettings.DEFAULT.withEnabled(true), NOW).revision();
        var award = award(4, "earned", revision);
        repository.award(List.of(award));
        repository.adjust(GUILD, ADMIN, 4, Adjustment.ADD, 200, "interaction", NOW);
        repository.adjust(GUILD, ADMIN, 4, Adjustment.ADD, 200, "interaction", NOW);
        assertEquals(350, repository.rank(GUILD, 4).profile().totalXp());
        assertEquals(150, repository.dailyStats(GUILD, award.day(), award.day()).getFirst().textXp());
        var formula = new LevelFormula(0, 0, 50, 100);
        assertEquals(1, repository.previewFormula(GUILD, formula).increases());
        assertThrows(ConcurrentModificationException.class, () -> repository.resetGuild(GUILD, ADMIN, 0, "stale", NOW));
        assertEquals(350, repository.rank(GUILD, 4).profile().totalXp());
        repository.resetGuild(GUILD, ADMIN, revision, "confirmed", NOW);
        repository.award(List.of(award(4, "queued-before-reset", revision)));
        assertEquals(0, repository.rank(GUILD, 4).profile().totalXp());
        assertTrue(repository.dailyStats(GUILD, award.day(), award.day()).isEmpty());
        assertEquals("xp_reset_all", repository.audits(GUILD, Long.MAX_VALUE, 10).getFirst().action());
    }

    @Test
    void rewardAndNotificationJobsAreCommittedWithXpAndSurviveRestart() {
        var defaults = LevelSettings.DEFAULT;
        var notice = new LevelSettings.Notification(LevelSettings.Destination.ORIGINAL, 0, true,
                LevelSettings.NoticeWhen.EVERY_LEVEL, 1, 0x2b9d8f, "", true, "{user} {level}");
        var settings = new LevelSettings(true, defaults.zone(), defaults.formula(), defaults.text(), defaults.voice(),
                defaults.excludedChannels(), defaults.excludedRoles(), defaults.rewardMode(), notice, defaults.options());
        repository.updateReward(GUILD, ADMIN, new LevelRepository.Reward(1, 8), true, NOW);
        var version = repository.saveSettings(GUILD, ADMIN, 0, settings, NOW);
        var award = award(1, "with-outbox", version.revision());
        repository.award(List.of(award, award));
        var restarted = new LevelingSqliteRepository(database);
        assertEquals(settings, restarted.settings(GUILD).settings());
        var jobs = restarted.pendingJobs(NOW, 10);
        assertEquals(Set.of(LevelRepository.JobKind.ROLES, LevelRepository.JobKind.NOTIFICATION),
                jobs.stream().map(LevelRepository.Job::kind).collect(java.util.stream.Collectors.toSet()));
        String eventId = restarted.recordRewardGrant(jobs.getFirst(), 8);
        assertEquals("notice:with-outbox", eventId);
        assertEquals(Set.of(8L), restarted.managedRoles(GUILD, 1));
        restarted.finishJob(jobs.getFirst(), NOW.plusSeconds(5), null);
        var notification = restarted.pendingJobs(NOW, 10).getFirst();
        assertEquals(LevelRepository.JobKind.NOTIFICATION, notification.kind());
        assertEquals(Set.of(8L), restarted.notificationRewards(notification));
        var retry = restarted.pendingJobs(NOW.plusSeconds(5), 10).stream()
                .filter(job -> job.kind() == LevelRepository.JobKind.ROLES).findFirst().orElseThrow();
        assertEquals(1, retry.attempts());
        assertFalse(restarted.finishJob(jobs.getFirst(), null, null));
        assertTrue(restarted.finishJob(retry, null, null));
        assertEquals(150, restarted.rank(GUILD, 1).profile().totalXp());
    }

    @Test
    void defaultTextNotificationQueuesOnlyOnCrossingAndKeepsXpAfterDeliveryFailure() {
        var d = LevelSettings.DEFAULT;
        var fresh = repository.settings(GUILD);
        assertEquals(0, fresh.revision());
        assertFalse(fresh.settings().enabled());
        assertEquals(LevelSettings.Destination.ORIGINAL, fresh.settings().notification().destination());
        var settings = new LevelSettings(true, d.zone(), d.formula(), new LevelSettings.Text(23, 23, 1, 3, 3_000, 0, false),
                d.voice(), d.excludedChannels(), d.excludedRoles(), d.rewardMode(), d.notification(), d.options());
        try (var service = new LevelingService(repository, CLOCK)) {
            service.text(GUILD, 1, 7, 0, Set.of(), 99, NOW, "disabled");
            service.saveSettings(GUILD, ADMIN, 0, settings);
            service.adjust(GUILD, ADMIN, 1, Adjustment.SET, 59, "seed");
            service.text(GUILD, 1, 7, 0, Set.of(), 100, NOW, "below threshold");
        }
        assertEquals(82, repository.rank(GUILD, 1).profile().totalXp());
        assertTrue(repository.recentNotices(GUILD).isEmpty());
        try (var service = new LevelingService(repository, CLOCK)) {
            service.text(GUILD, 1, 7, 0, Set.of(), 101, NOW.plusSeconds(2), "crosses level one");
            service.text(GUILD, 1, 7, 0, Set.of(), 101, NOW.plusSeconds(4), "duplicate event");
        }
        var notice = repository.pendingJobs(NOW.plusSeconds(2), 10).getFirst();
        assertEquals(1, repository.recentNotices(GUILD).size());
        assertEquals("notice:text:101", notice.key());
        assertEquals(7, notice.channelId());
        assertEquals(0, notice.oldLevel());
        assertEquals(1, notice.level());
        assertEquals(105, notice.xp());
        assertTrue(repository.notificationRewards(notice).isEmpty());
        var result = new LevelRepository.NoticeResult(GUILD, notice.key(), 1, 7, 0, 1, NOW.plusSeconds(5),
                NoticeStatus.FAILED, NoticeReason.MISSING_EMBED_PERMISSION);
        assertTrue(repository.finishJob(notice, null, result));
        assertFalse(repository.finishJob(notice, null, result));
        assertTrue(new LevelingSqliteRepository(database).pendingJobs(NOW.plusSeconds(60), 10).isEmpty());
        assertEquals(List.of(result), repository.recentNotices(GUILD));
        assertEquals(105, repository.rank(GUILD, 1).profile().totalXp());
    }

    @Test
    void anOldRoleAttemptCannotChangeAnEditedOrDisabledRule() {
        var version = repository.saveSettings(GUILD, ADMIN, 0, LevelSettings.DEFAULT.withEnabled(true), NOW);
        var reward = new LevelRepository.Reward(1, 8);
        repository.updateReward(GUILD, ADMIN, reward, true, NOW);
        repository.award(List.of(award(1, "role-revision", version.revision())));
        var previous = repository.rewardRules(GUILD).getFirst();
        var oldJob = repository.pendingJobs(NOW, 10).stream().filter(job -> job.kind() == LevelRepository.JobKind.ROLES)
                .findFirst().orElseThrow();
        assertTrue(repository.updateRewardState(GUILD, version.revision(), previous, LevelRepository.RewardState.ACTIVE, null, NOW));
        assertTrue(repository.beginRoleGrant(oldJob, version.revision(), repository.rewardRules(GUILD).getFirst()));

        repository.updateReward(GUILD, ADMIN, new LevelRepository.Reward(2, reward.roleId()), true, NOW);
        assertFalse(repository.updateRewardState(GUILD, version.revision(), previous,
                LevelRepository.RewardState.INVALID, RoleAssignmentReason.MISSING, NOW));
        assertFalse(repository.finishRoles(oldJob, version.revision(), null, 0, Set.of(), Map.of(), NOW));
        assertNull(repository.recordRewardGrant(oldJob, reward.roleId(), version.revision()));
        var updated = repository.rewardRules(GUILD).getFirst();
        assertEquals(2, updated.reward().level());
        repository.setRewardEnabled(GUILD, ADMIN, version.revision(), updated, false, NOW);
        var disabled = repository.rewardRules(GUILD).getFirst();
        assertFalse(repository.updateRewardState(GUILD, version.revision(), disabled,
                LevelRepository.RewardState.ACTIVE, null, NOW));
        assertEquals(LevelRepository.RewardState.DISABLED, repository.rewardRules(GUILD).getFirst().state());
        assertThrows(ConcurrentModificationException.class,
                () -> repository.setRewardEnabled(GUILD, ADMIN, version.revision(), updated, true, NOW));
    }

    @Test
    void consecutiveLevelUpsKeepTheNewJobAndAttributeLateGrantsToTheOriginalNotice() {
        var notification = new LevelSettings.Notification(LevelSettings.Destination.ORIGINAL, 0, true,
                LevelSettings.NoticeWhen.REWARD, 1, 0x2b9d8f, "", false, "");
        var settings = LevelSettings.DEFAULT.withEnabled(true).withNotification(notification);
        var version = repository.saveSettings(GUILD, ADMIN, 0, settings, NOW);
        repository.updateReward(GUILD, ADMIN, new LevelRepository.Reward(1, 8), true, NOW);
        repository.updateReward(GUILD, ADMIN, new LevelRepository.Reward(2, 9), true, NOW);
        var rule = repository.rewardRules(GUILD).getFirst();
        assertTrue(repository.updateRewardState(GUILD, version.revision(), rule, LevelRepository.RewardState.ACTIVE, null, NOW));
        repository.award(List.of(award(1, "first-level", version.revision())));
        var firstJob = repository.pendingJobs(NOW, 10).getFirst();
        assertTrue(repository.beginRoleGrant(firstJob, version.revision(), rule));

        Instant later = NOW.plusSeconds(65);
        repository.award(List.of(new Award(GUILD, 1, 7, Source.TEXT, "second-level", later,
                LocalDate.ofInstant(later, ZoneOffset.UTC), 150, 3_000, 60, 0, null, version.revision())));
        assertFalse(repository.jobCurrent(firstJob));
        assertEquals("notice:first-level", repository.recordRewardGrant(firstJob, 8, version.revision()));
        var ready = repository.pendingJobs(later, 10);
        var next = ready.stream().filter(job -> job.kind() == LevelRepository.JobKind.ROLES).findFirst().orElseThrow();
        assertEquals(2, next.level());
        assertTrue(repository.jobCurrent(next));
        var firstNotice = ready.stream().filter(job -> job.kind() == LevelRepository.JobKind.NOTIFICATION).findFirst().orElseThrow();
        assertEquals("notice:first-level", firstNotice.key());
        assertEquals(Set.of(8L), repository.notificationRewards(firstNotice));
        assertEquals(300, repository.rank(GUILD, 1).profile().totalXp());
    }

    @Test
    void voiceLevelUpCombinesCrossedLevelsAndUsesVoiceSourceChannel() {
        var d = LevelSettings.DEFAULT;
        var voiceRules = new LevelSettings.Voice(420, 2, 3_000, true, false, false, false, true);
        var notice = new LevelSettings.Notification(LevelSettings.Destination.ORIGINAL, 0, true,
                LevelSettings.NoticeWhen.SPECIFIC, 1, 0x123456, "", false, "", "", false, false,
                false, false, true, 0, Set.of(1, 2));
        var settings = new LevelSettings(true, d.zone(), d.formula(), d.text(), voiceRules,
                d.excludedChannels(), d.excludedRoles(), d.rewardMode(), notice, d.options());
        try (var service = new LevelingService(repository, CLOCK)) {
            var version = service.saveSettings(GUILD, ADMIN, 0, settings);
            service.adjust(GUILD, ADMIN, 1, Adjustment.SET, 82, "seed");
            var voice = new VoiceXpService(service);
            Map<Long, Set<Long>> participants = Map.of(1L, Set.of(), 2L, Set.of());
            voice.observe(GUILD, 12, version, participants, NOW);
            voice.observe(GUILD, 12, version, participants, NOW.plusSeconds(60));
            voice.observe(GUILD, 12, version, participants, NOW.plusSeconds(60));
        }
        var notices = repository.pendingJobs(NOW.plusSeconds(60), 10).stream().filter(job -> job.userId() == 1).toList();
        assertEquals(1, notices.size());
        var noticeJob = notices.getFirst();
        assertEquals(12, noticeJob.channelId());
        assertEquals(0, noticeJob.oldLevel());
        assertEquals(3, noticeJob.level());
        assertEquals(502, noticeJob.xp());
        assertEquals(settings, repository.settings(GUILD).settings());
    }

    @Test
    void legacyMigrationPreservesStoredOffAndUsesNewDefaultWhenNoDeliverySettingsExist() throws Exception {
        repository.saveSettings(GUILD, ADMIN, 0, LevelSettings.DEFAULT.withEnabled(true), NOW);
        repository.saveSettings(GUILD + 1, ADMIN, 0, LevelSettings.DEFAULT.withEnabled(true), NOW);
        database.write("test", "fixture", com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority.CRITICAL, connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("ALTER TABLE level_delivery_settings RENAME TO delivery_with_new_columns");
                statement.execute("""
                        CREATE TABLE level_delivery_settings AS SELECT guild_id, reward_mode, destination, channel_id, embed,
                            notice_when, milestone, color, image, mention, template FROM delivery_with_new_columns
                        """);
                statement.execute("CREATE UNIQUE INDEX legacy_delivery_guild ON level_delivery_settings(guild_id)");
                statement.execute("UPDATE level_delivery_settings SET destination = 'OFF', template = '{user} {level}' WHERE guild_id = 42");
                statement.execute("DELETE FROM level_delivery_settings WHERE guild_id = 43");
            }
            return null;
        });
        var migrated = new LevelingSqliteRepository(database);
        var off = migrated.settings(GUILD).settings().notification();
        assertEquals(LevelSettings.Destination.OFF, off.destination());
        assertEquals("{user} {level}", off.template());
        assertTrue(off.showAvatar());
        assertTrue(off.showXp());
        assertTrue(off.showRank());
        assertTrue(off.showProgress());
        assertFalse(off.showRewards());
        assertEquals(LevelSettings.Notification.DEFAULT, migrated.settings(GUILD + 1).settings().notification());
        migrated.award(List.of(award(2, "legacy-off", 1)));
        assertEquals(150, migrated.rank(GUILD, 2).profile().totalXp());
        assertTrue(migrated.pendingJobs(NOW, 10).isEmpty());
        assertEquals(NoticeReason.DISABLED, migrated.recentNotices(GUILD).getFirst().reason());
        assertEquals(off, new LevelingSqliteRepository(database).settings(GUILD).settings().notification());
    }

    @Test
    void legacyDirectSettingsAndHistoryLoadWithoutOverwritingStoredPreferences() throws Exception {
        var defaults = LevelSettings.DEFAULT;
        var custom = new LevelSettings.Notification(LevelSettings.Destination.OFF, 0, false,
                LevelSettings.NoticeWhen.SPECIFIC, 1, 0x123456, "", true, "{user} {role}", "Custom title",
                false, false, false, false, true, 45, Set.of(2, 3));
        var settings = new LevelSettings(true, defaults.zone(), defaults.formula(), defaults.text(), defaults.voice(),
                defaults.excludedChannels(), defaults.excludedRoles(), defaults.rewardMode(), custom, defaults.options());
        repository.saveSettings(GUILD, ADMIN, 0, settings, NOW);
        repository.saveSettings(GUILD + 1, ADMIN, 0, defaults.withEnabled(true), NOW);
        database.write("test", "fixture", com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority.CRITICAL, connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("ALTER TABLE level_delivery_settings RENAME TO old_delivery");
                statement.execute("CREATE TABLE level_delivery_settings AS SELECT * FROM old_delivery");
                statement.execute("UPDATE level_delivery_settings SET destination = 'DIRECT' WHERE guild_id = 42");
                statement.execute("""
                        INSERT INTO level_notice_results (guild_id, event_id, user_id, channel_id, old_level, new_level, updated_at, status, reason)
                        VALUES (42, 'legacy-private', 1, 0, 0, 1, 0, 'FAILED', 'DM_CLOSED')
                        """);
            }
            return null;
        });
        var migrated = new LevelingSqliteRepository(database);
        assertEquals(new LevelRepository.SettingsVersion(settings, 1), migrated.settings(GUILD));
        var historicNotice = migrated.recentNotices(GUILD).getFirst();
        assertEquals(NoticeStatus.FAILED, historicNotice.status());
        assertEquals(NoticeReason.DISCORD_ERROR, historicNotice.reason());
        database.write("test", "fixture", com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority.CRITICAL, connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("DELETE FROM level_delivery_settings WHERE guild_id = 43");
                statement.execute("""
                        INSERT INTO level_delivery_settings (guild_id, reward_mode, channel_id, notice_when, milestone, color, image, template)
                        VALUES (43, 'STACK', 0, 'EVERY_LEVEL', 1, 0x2B9D8F, '', '')
                        """);
            }
            return null;
        });
        var restarted = new LevelingSqliteRepository(database);
        assertEquals(settings, restarted.settings(GUILD).settings());
        assertEquals(LevelSettings.Notification.DEFAULT, restarted.settings(GUILD + 1).settings().notification());
    }

    @Test
    void levelingCommandsCoexistWithActivityCommandsAndSerialize() {
        var commands = new DiscordCommandCatalog().buildCommands();
        assertEquals(commands.size(), commands.stream().map(command -> command.getName()).distinct().count());
        var names = commands.stream().map(command -> command.getName()).toList();
        assertTrue(names.containsAll(List.of("rank", "leaderboard", "level", "xp", "stats", "top")));
        commands.forEach(command -> assertNotNull(command.toData()));
    }

    @Test
    void highestMultiplierPerScopeAndCapApplyWithoutRetroactiveChannelBoost() {
        var defaults = LevelSettings.DEFAULT;
        var options = new LevelOptions(30, Set.of(3L), 5, List.of(
                new LevelOptions.Multiplier(LevelOptions.Scope.ROLE, 19, 2.0, null, null),
                new LevelOptions.Multiplier(LevelOptions.Scope.ROLE, 20, 1.5, null, null),
                new LevelOptions.Multiplier(LevelOptions.Scope.CHANNEL, 6, 3.0, null, null),
                new LevelOptions.Multiplier(LevelOptions.Scope.VOICE_CHANNEL, 4, 3.0, null, null)),
                new LevelOptions.RankStyle(0x111111, 0x19cc88, ""));
        var settings = new LevelSettings(true, defaults.zone(), defaults.formula(), defaults.text(), defaults.voice(),
                defaults.excludedChannels(), defaults.excludedRoles(), defaults.rewardMode(), defaults.notification(), options);
        assertEquals(100, options.applyMultiplier(20, 6, Set.of(19L, 20L), false, NOW, ZoneOffset.UTC));
        assertEquals(40, options.applyMultiplier(20, 5, Set.of(19L, 20L), false, NOW, ZoneOffset.UTC));
        try (var service = new LevelingService(repository, CLOCK)) {
            var active = service.saveSettings(GUILD, ADMIN, 0, settings);
            var voice = new VoiceXpService(service);
            Map<Long, Set<Long>> participants = Map.of(2L, Set.of(), 3L, Set.of());
            voice.observe(GUILD, 1, active, participants, NOW);
            voice.observe(GUILD, 1, active, Map.of(), NOW.plusSeconds(30));
            voice.observe(GUILD, 4, active, participants, NOW.plusSeconds(30));
            voice.observe(GUILD, 4, active, participants, NOW.plusSeconds(60));
        }
        assertEquals(settings, repository.settings(GUILD).settings());
        assertEquals(10, repository.rank(GUILD, 2).profile().voiceXp());
        assertEquals(10, repository.rank(GUILD, 3).profile().voiceXp());
        assertEquals(0, repository.rank(GUILD, 3).rank());
        var board = repository.leaderboard(GUILD, Ranking.VOICE, null, null, 1, 1, 2);
        assertEquals(1, board.targetRank());
        assertEquals(1, board.total());
    }

    private static Award award(long userId, String key, long revision) {
        return new Award(GUILD, userId, 7, Source.TEXT, key, NOW, LocalDate.ofInstant(NOW, ZoneOffset.UTC),
                150, 3_000, 60, 600, key, revision);
    }
}

package com.norule.musicbot.service.leveling;

import com.norule.musicbot.domain.leveling.LevelFormula;
import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelRepository.Award;
import com.norule.musicbot.domain.leveling.LevelRepository.SettingsVersion;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.domain.roles.RoleAssignmentReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.io.IOException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;

public final class LevelingService implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(LevelingService.class);
    private static final Pattern INVISIBLE = Pattern.compile("\\p{Cf}");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern DISCORD_DECORATION = Pattern.compile("<(?:(?:a?:[\\w]{2,32}:)|[@#][!&]?)\\d+>");
    private static final int BATCH_SIZE = 64;
    private static final int MAX_TEXT_COOLDOWNS = 32_768;
    private final LevelRepository repository;
    private final EventJournal journal;
    private final Clock clock;
    private final LongConsumer notificationDestinationChanged;
    private volatile LongConsumer rewardSettingsChanged = guildId -> {};
    private final ConcurrentHashMap<Long, SettingsVersion> enabled = new ConcurrentHashMap<>();
    private final Set<Long> configured = ConcurrentHashMap.newKeySet();
    private final ArrayBlockingQueue<Write> writes = new ArrayBlockingQueue<>(4_096);
    private final AtomicBoolean accepting = new AtomicBoolean(true);
    private final AtomicLong overflow = new AtomicLong();
    private final LinkedHashMap<Participant, TextCooldown> textCooldowns = new LinkedHashMap<>(16, 0.75f, true);
    private final VoiceXpService voiceTracker;
    private final Thread writer;
    private BiFunction<Long, LevelSettings, Consumer<Instant>> prepareVoiceRefresh;

    public LevelingService(LevelRepository repository, Clock clock) {
        this(repository, clock, guildId -> {});
    }

    public LevelingService(LevelRepository repository, Clock clock, LongConsumer notificationDestinationChanged) {
        this(repository, clock, notificationDestinationChanged, null);
    }

    public LevelingService(LevelRepository repository, Clock clock, LongConsumer notificationDestinationChanged,
                           EventJournal journal) {
        this.repository = repository;
        this.journal = journal;
        this.clock = clock;
        this.notificationDestinationChanged = notificationDestinationChanged;
        for (long guildId : repository.configuredGuilds()) {
            configured.add(guildId);
            SettingsVersion settings = repository.settings(guildId);
            if (settings.settings().enabled()) {
                enabled.put(guildId, settings);
            }
        }
        if (journal != null) {
            replayJournal(256);
            journal.report("DB_LEVELING_RECOVERY");
        }
        voiceTracker = new VoiceXpService(this);
        writer = Thread.ofPlatform().name("leveling-events-writer").daemon().start(this::writeLoop);
    }

    public SettingsVersion active(long guildId) {
        return enabled.get(guildId);
    }

    public Set<Long> activeGuilds() {
        return Set.copyOf(enabled.keySet());
    }

    public SettingsVersion settings(long guildId) {
        return repository.settings(guildId);
    }

    public VoiceXpService voiceTracker() {
        return voiceTracker;
    }

    public synchronized void onVoiceSettingsChanged(BiFunction<Long, LevelSettings, Consumer<Instant>> prepareRefresh) {
        prepareVoiceRefresh = prepareRefresh;
    }

    public synchronized SettingsVersion resetDeletedNotificationChannel(long guildId, long channelId) {
        if (!configured.contains(guildId)) return null;
        SettingsVersion current = active(guildId);
        if (current == null) current = settings(guildId);
        var notice = current.settings().notification();
        if (notice.destination() != LevelSettings.Destination.CHANNEL || notice.channelId() != channelId) return null;

        var proposed = current.settings().withNotification(notice.withDestination(LevelSettings.Destination.ORIGINAL, 0));
        SettingsVersion saved;
        try {
            saved = saveSettings(guildId, 0, current.revision(), proposed);
        } catch (ConcurrentModificationException changed) {
            cache(guildId, settings(guildId));
            return null;
        }
        notificationDestinationChanged.accept(guildId);
        return saved;
    }

    public synchronized SettingsVersion saveSettings(long guildId, long actorId, long revision, LevelSettings proposed) {
        Instant now = clock.instant();
        SettingsVersion previous = active(guildId);
        Consumer<Instant> refreshVoice = null;
        if (prepareVoiceRefresh != null && (previous == null
                || previous.revision() == revision && !previous.settings().equals(proposed))) {
            try {
                refreshVoice = prepareVoiceRefresh.apply(guildId, proposed);
            } catch (RuntimeException failure) {
                LOGGER.warn("Could not read voice eligibility for leveling settings in guild {}", guildId, failure);
            }
        }
        SettingsVersion result;
        if (previous != null && previous.revision() == revision && !previous.settings().equals(proposed)) {
            result = voiceTracker.changeSettings(guildId, previous, now, checkpoints -> saveAfterQueuedWrites(
                    guildId, actorId, revision, proposed, now, checkpoints));
        } else {
            result = repository.saveSettings(guildId, actorId, revision, proposed, now);
        }
        cache(guildId, result);
        if (result.revision() != revision && refreshVoice != null) {
            refreshVoice.accept(now);
        }
        return result;
    }

    private SettingsVersion saveAfterQueuedWrites(long guildId, long actorId, long revision, LevelSettings proposed,
                                                  Instant at, List<LevelRepository.VoiceCheckpoint> checkpoints) {
        // Earlier checkpoints must commit under the old revision before the cutover transaction.
        var completion = new CompletableFuture<SettingsVersion>();
        var work = new SettingsWrite(guildId, actorId, revision, proposed, at, checkpoints, completion);
        try {
            if (!accepting.get() || !writes.offer(work, 2, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Leveling writer is unavailable");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted before queuing leveling settings", interrupted);
        }
        try {
            return completion.join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException cause) throw cause;
            throw failure;
        }
    }

    private void cache(long guildId, SettingsVersion result) {
        if (result.revision() > 0) {
            configured.add(guildId);
        }
        if (result.settings().enabled()) {
            enabled.put(guildId, result);
        } else {
            enabled.remove(guildId);
        }
    }

    public LevelRepository.FormulaImpact previewFormula(long guildId, LevelFormula formula) {
        return repository.previewFormula(guildId, formula);
    }

    // Keep the settings snapshot and enqueue on the same side of the settings write barrier.
    public synchronized void text(long guildId, long userId, long channelId, long parentId, Set<Long> roles,
                                  long messageId, Instant occurredAt, String raw) {
        SettingsVersion version = active(guildId);
        if (version == null || version.settings().excludes(channelId, parentId, roles)) {
            return;
        }
        LevelSettings settings = version.settings();
        LevelSettings.Text rules = settings.text();
        if (onTextCooldown(guildId, userId, version, occurredAt)) return;
        String normalized = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        normalized = WHITESPACE.matcher(INVISIBLE.matcher(normalized).replaceAll("")).replaceAll(" ").strip();
        String content = DISCORD_DECORATION.matcher(normalized).replaceAll("").strip();
        String effective = rules.allowNonAlphanumeric() ? normalized : content;
        if (effective.codePointCount(0, effective.length()) < rules.minimumLength()
                || (!rules.allowNonAlphanumeric() && content.codePoints().noneMatch(Character::isLetterOrDigit))) {
            return;
        }
        String fingerprint = rules.duplicateSeconds() > 0 ? fingerprint(normalized) : null;
        int amount = ThreadLocalRandom.current().nextInt(rules.minimumXp(), rules.maximumXp() + 1);
        amount = settings.options().applyMultiplier(amount, channelId, roles, false, occurredAt, settings.zone());
        offer(new AwardWrite(new Award(guildId, userId, channelId, LevelRepository.Source.TEXT, "text:" + messageId,
                occurredAt, occurredAt.atZone(settings.zone()).toLocalDate(), amount, rules.dailyCap(),
                rules.cooldownSeconds(), rules.duplicateSeconds(), fingerprint, version.revision())));
    }

    List<LevelRepository.VoiceProgress> recentVoiceProgress(int limit) {
        return repository.recentVoiceProgress(clock.instant().minusSeconds(VoiceXpService.REMAINDER_TTL_SECONDS), limit);
    }

    void voice(LevelRepository.VoiceCheckpoint checkpoint) {
        offer(new VoiceWrite(checkpoint));
    }

    public void membership(long guildId, long userId, boolean present, Instant at) {
        if (configured.contains(guildId)) {
            offer(new MembershipWrite(guildId, userId, present, at));
        }
    }

    public LevelRepository.MemberRank rank(long guildId, long userId) {
        return repository.rank(guildId, userId);
    }

    public LevelRepository.RankSnapshot rankSnapshot(long guildId, long userId) {
        return repository.rankSnapshot(guildId, userId);
    }

    public LevelRepository.Profile adjust(long guildId, long actorId, long userId, LevelRepository.Adjustment operation,
                                          long amount, String key) {
        if (amount < 0 || amount > LevelRepository.MAX_XP || key == null || !key.matches("[a-zA-Z0-9_-]{1,100}")) {
            throw new IllegalArgumentException("Invalid XP adjustment");
        }
        if (!configured.contains(guildId)) {
            throw new IllegalArgumentException("Leveling must be configured before adjusting XP");
        }
        return repository.adjust(guildId, actorId, userId, operation, amount, key, clock.instant());
    }

    public synchronized void resetGuild(long guildId, long actorId, long revision, String key) {
        cache(guildId, repository.resetGuild(guildId, actorId, revision, key, clock.instant()));
    }

    public List<LevelRepository.Profile> profiles(long guildId, long afterId, int limit) {
        if (afterId < 0 || limit < 1 || limit > 1_000) throw new IllegalArgumentException("Invalid member page");
        return repository.profiles(guildId, afterId, limit);
    }

    public String exportCsv(long guildId, int maximumCharacters) {
        StringBuilder csv = new StringBuilder("user_id,text_xp,voice_xp,manual_xp,total_xp,level,present\r\n");
        long after = 0;
        List<LevelRepository.Profile> page;
        do {
            page = profiles(guildId, after, 1_000);
            for (var profile : page) {
                csv.append(profile.userId()).append(',').append(profile.textXp()).append(',').append(profile.voiceXp()).append(',')
                        .append(profile.manualXp()).append(',').append(profile.totalXp()).append(',').append(profile.level())
                        .append(',').append(profile.present()).append("\r\n");
            }
            if (csv.length() > maximumCharacters) throw new IllegalArgumentException("Leveling export is too large");
            if (!page.isEmpty()) after = page.getLast().userId();
        } while (page.size() == 1_000);
        return csv.toString();
    }

    public List<LevelRepository.Audit> audits(long guildId, long beforeId, int limit) {
        if (beforeId < 1 || limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid audit page");
        return repository.audits(guildId, beforeId, limit);
    }

    public List<LevelRepository.Reward> rewards(long guildId) {
        return repository.rewards(guildId);
    }

    public List<LevelRepository.RewardRule> rewardRules(long guildId) {
        return repository.rewardRules(guildId);
    }

    public List<Long> rewardGuilds(long afterId, int limit) {
        return repository.rewardGuilds(afterId, limit);
    }

    public void onRewardSettingsChanged(LongConsumer listener) {
        rewardSettingsChanged = listener;
    }

    public boolean updateRewardState(long guildId, long revision, LevelRepository.RewardRule expected,
                                     LevelRepository.RewardState state, RoleAssignmentReason reason) {
        boolean changed = repository.updateRewardState(guildId, revision, expected, state, reason, clock.instant());
        if (changed) notificationDestinationChanged.accept(guildId);
        return changed;
    }

    public void updateReward(long guildId, long actorId, LevelRepository.Reward reward, boolean add) {
        repository.updateReward(guildId, actorId, reward, add, clock.instant());
        rewardSettingsChanged.accept(guildId);
    }

    public void updateReward(long guildId, long actorId, long revision, List<LevelRepository.Reward> expected,
                             LevelRepository.Reward reward, boolean add) {
        repository.updateReward(guildId, actorId, revision, expected, reward, add, clock.instant());
        rewardSettingsChanged.accept(guildId);
    }

    public void syncRoles(long guildId, long userId) {
        repository.syncRoles(guildId, userId, clock.instant());
    }

    public void setRewardEnabled(long guildId, long actorId, long revision, LevelRepository.RewardRule expected,
                                 boolean enabled) {
        repository.setRewardEnabled(guildId, actorId, revision, expected, enabled, clock.instant());
        rewardSettingsChanged.accept(guildId);
        notificationDestinationChanged.accept(guildId);
    }

    public Set<Long> managedRoles(long guildId, long userId) {
        return repository.managedRoles(guildId, userId);
    }

    public void completeRoleChange(long guildId, long userId, long roleId, boolean added) {
        repository.roleGrant(guildId, userId, roleId, added);
    }

    public void observeRoleRemoval(long guildId, long userId, long roleId) {
        if (configured.contains(guildId)) offer(new RoleRemovalWrite(guildId, userId, roleId));
    }

    public List<LevelRepository.Job> pendingJobs() {
        return repository.pendingJobs(clock.instant(), 16);
    }

    public List<LevelRepository.Job> pendingJobs(LevelRepository.JobKind kind, Set<Long> busyGuilds, long afterGuildId, int limit) {
        return repository.pendingJobs(clock.instant(), limit, kind, busyGuilds, afterGuildId);
    }

    public LevelRepository.OutboxCounts outboxCounts() {
        return repository.outboxCounts();
    }

    public boolean jobCurrent(LevelRepository.Job job) {
        return repository.jobCurrent(job);
    }

    public void finishJob(LevelRepository.Job job, Instant retryAt) {
        repository.finishJob(job, retryAt, null);
    }

    public void finishNotice(LevelRepository.Job job, Instant retryAt, long channelId,
                             LevelRepository.NoticeStatus status, LevelRepository.NoticeReason reason) {
        repository.finishJob(job, retryAt, new LevelRepository.NoticeResult(job.guildId(), job.key(), job.userId(),
                channelId, job.oldLevel(), job.level(), clock.instant(), status, reason));
    }

    public List<LevelRepository.NoticeResult> recentNotices(long guildId) {
        return repository.recentNotices(guildId);
    }

    public Set<Long> notificationRewards(LevelRepository.Job job) {
        return repository.notificationRewards(job);
    }

    public LevelRepository.NoticeReason notificationRewardReason(LevelRepository.Job job) {
        return repository.notificationRewardReason(job);
    }

    public Set<Long> pendingRoleGrants(long guildId, long userId) {
        return repository.pendingRoleGrants(guildId, userId);
    }

    public boolean beginRoleGrant(LevelRepository.Job job, long revision, LevelRepository.RewardRule rule) {
        return repository.beginRoleGrant(job, revision, rule);
    }

    public void discardRoleIntent(long guildId, long userId, long roleId) {
        repository.discardRoleIntent(guildId, userId, roleId);
    }

    public void resumeRoles(long guildId, Long userId, int waitFlags) {
        repository.resumeRoles(guildId, userId, waitFlags, clock.instant());
    }

    public boolean finishRoles(LevelRepository.Job job, long revision, Instant retryAt, int waitFlags,
                               Set<Long> waitingRules, Map<Long, LevelRepository.NoticeReason> outcomes) {
        return repository.finishRoles(job, revision, retryAt, waitFlags, waitingRules, outcomes, clock.instant());
    }

    public String recordRewardGrant(LevelRepository.Job job, long roleId, long revision) {
        return repository.recordRewardGrant(job, roleId, revision);
    }

    public void recordRewardFailure(LevelRepository.Job job, long roleId, RoleAssignmentReason reason) {
        repository.recordRewardFailure(job, roleId, reason);
    }

    public Map<Long, RoleAssignmentReason> rewardFailures(long guildId) {
        return repository.rewardFailures(guildId);
    }

    public LevelRepository.Leaderboard leaderboard(long guildId, LevelRepository.Ranking ranking, Period period,
                                                   int page, int pageSize) {
        return leaderboard(guildId, ranking, period, page, pageSize, 0);
    }

    public LevelRepository.Leaderboard leaderboard(long guildId, LevelRepository.Ranking ranking, Period period,
                                                   int page, int pageSize, long targetUser) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new IllegalArgumentException("Invalid leaderboard page");
        }
        LocalDate today = today(guildId);
        LocalDate start = switch (period) {
            case ALL -> null;
            case DAY -> today;
            case WEEK -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case MONTH -> today.withDayOfMonth(1);
        };
        return repository.leaderboard(guildId, ranking, start, today, page, pageSize, targetUser);
    }

    public List<LevelRepository.DayStats> dailyStats(long guildId, int days) {
        if (days < 1 || days > 90) {
            throw new IllegalArgumentException("Invalid statistics period");
        }
        LocalDate today = today(guildId);
        return repository.dailyStats(guildId, today.minusDays(days - 1L), today);
    }

    public List<LevelRepository.LevelCount> levelDistribution(long guildId) {
        return repository.levelDistribution(guildId);
    }

    public LocalDate today(long guildId) {
        return clock.instant().atZone(settings(guildId).settings().zone()).toLocalDate();
    }

    private void offer(Write work) {
        synchronized (writes) {
            if (accepting.get() && !writes.offer(work)) {
                overflow.incrementAndGet();
            }
        }
    }

    private void writeLoop() {
        long nextReplay = System.nanoTime();
        try {
            while (accepting.get() || !writes.isEmpty()) {
                Write work = writes.poll(100, TimeUnit.MILLISECONDS);
                if (work instanceof AwardWrite first) {
                    List<Award> batch = new ArrayList<>(BATCH_SIZE);
                    batch.add(first.award());
                    while (batch.size() < BATCH_SIZE && writes.peek() instanceof AwardWrite) {
                        batch.add(((AwardWrite) writes.remove()).award());
                    }
                    if (journal == null) {
                        persist(() -> rememberTextAwards(repository.award(batch)));
                    } else {
                        appendUntilStored(batch, List.of());
                    }
                } else if (work instanceof VoiceWrite first) {
                    List<LevelRepository.VoiceCheckpoint> batch = new ArrayList<>(BATCH_SIZE);
                    batch.add(first.checkpoint());
                    while (batch.size() < BATCH_SIZE && writes.peek() instanceof VoiceWrite) {
                        batch.add(((VoiceWrite) writes.remove()).checkpoint());
                    }
                    if (journal == null) {
                        persist(() -> repository.checkpointVoice(batch, checkpointExpiry()));
                    } else {
                        appendUntilStored(List.of(), batch);
                    }
                } else if (work instanceof MembershipWrite membership) {
                    persist(() -> repository.membership(membership.guildId(), membership.userId(),
                            membership.present(), membership.at()));
                } else if (work instanceof RoleRemovalWrite role) {
                    persist(() -> repository.roleGrant(role.guildId(), role.userId(), role.roleId(), false));
                } else if (work instanceof SettingsWrite settings) {
                    try {
                        if (journal != null && journal.pending() != 0) {
                            replayJournal(64);
                            if (journal.pending() != 0) {
                                throw new IllegalStateException("Leveling settings are waiting for earlier durable XP updates");
                            }
                        }
                        settings.completion().complete(repository.saveSettings(settings.guildId(), settings.actorId(),
                                settings.revision(), settings.proposed(), settings.at(), settings.checkpoints()));
                    } catch (RuntimeException failure) {
                        settings.completion().completeExceptionally(failure);
                    }
                }
                if (journal != null && journal.pending() != 0 && System.nanoTime() - nextReplay >= 0) {
                    replayJournal(8);
                    long delay = journal.pending() == 0 ? 100 : 1_000;
                    nextReplay = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delay);
                }
                long dropped = overflow.getAndSet(0);
                if (dropped > 0) {
                    LOGGER.error("event=DB_LEVELING_ADMISSION_REJECTED DB_WRITE_QUEUE_REJECTED={} queueDepth={}",
                            dropped, writes.size());
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            for (Write remaining : writes) {
                if (remaining instanceof SettingsWrite settings) {
                    settings.completion().completeExceptionally(new IllegalStateException("Leveling writer stopped"));
                }
            }
            if (journal != null) {
                journal.report("DB_LEVELING_SHUTDOWN");
            }
        }
    }

    private Instant checkpointExpiry() {
        return clock.instant().minusSeconds(VoiceXpService.REMAINDER_TTL_SECONDS);
    }

    private void replayJournal(int limit) {
        journal.replay(repository, this::rememberTextAwards, checkpointExpiry(), limit);
    }

    private void appendUntilStored(List<Award> awards, List<LevelRepository.VoiceCheckpoint> checkpoints)
            throws InterruptedException {
        long nextReport = System.nanoTime();
        while (true) {
            try {
                journal.append(awards, checkpoints);
                return;
            } catch (IOException failure) {
                long now = System.nanoTime();
                if (now - nextReport >= 0) {
                    nextReport = now + TimeUnit.MINUTES.toNanos(1);
                    LOGGER.error("event=DB_LEVELING_JOURNAL_APPEND_FAILED inMemory={} queueDepth={} rootCause={}",
                            awards.size() + checkpoints.size(), writes.size(), failure.getClass().getSimpleName());
                }
                if (journal.pending() != 0) {
                    replayJournal(8);
                }
                TimeUnit.MILLISECONDS.sleep(500);
            }
        }
    }

    private boolean onTextCooldown(long guildId, long userId, SettingsVersion version, Instant at) {
        var key = new Participant(guildId, userId);
        synchronized (textCooldowns) {
            TextCooldown cooldown = textCooldowns.get(key);
            if (cooldown != null && cooldown.revision() == version.revision() && at.isBefore(cooldown.until())) {
                return true;
            }
            if (cooldown != null) textCooldowns.remove(key);
            return false;
        }
    }

    private void rememberTextAwards(List<Award> granted) {
        synchronized (textCooldowns) {
            for (Award award : granted) {
                if (award.source() != LevelRepository.Source.TEXT) continue;
                textCooldowns.put(new Participant(award.guildId(), award.userId()),
                        new TextCooldown(award.settingsRevision(), award.occurredAt().plusSeconds(award.cooldownSeconds())));
                if (textCooldowns.size() > MAX_TEXT_COOLDOWNS) textCooldowns.pollFirstEntry();
            }
        }
    }

    private static void persist(Runnable work) {
        try {
            work.run();
        } catch (IllegalStateException failure) {
            LOGGER.error("Leveling could not persist a queued update", failure);
        }
    }

    private static String fingerprint(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    @Override
    public void close() {
        synchronized (this) {
            synchronized (writes) {
                accepting.set(false);
            }
        }
        try {
            if (!writer.join(java.time.Duration.ofSeconds(7))) {
                LOGGER.error("Leveling shutdown reached its deadline with {} queued events", writes.size());
                writer.interrupt();
            }
        } catch (InterruptedException interrupted) {
            writer.interrupt();
            Thread.currentThread().interrupt();
        }
    }

    public enum Period { ALL, DAY, WEEK, MONTH }

    public interface EventJournal {
        void append(List<Award> awards, List<LevelRepository.VoiceCheckpoint> checkpoints) throws IOException;

        int replay(LevelRepository repository, Consumer<List<Award>> committed, Instant expireBefore, int limit);

        int pending();

        void report(String event);
    }

    private sealed interface Write permits AwardWrite, VoiceWrite, MembershipWrite, RoleRemovalWrite, SettingsWrite {}
    private record AwardWrite(Award award) implements Write {}
    private record VoiceWrite(LevelRepository.VoiceCheckpoint checkpoint) implements Write {}
    private record MembershipWrite(long guildId, long userId, boolean present, Instant at) implements Write {}
    private record RoleRemovalWrite(long guildId, long userId, long roleId) implements Write {}
    private record SettingsWrite(long guildId, long actorId, long revision, LevelSettings proposed, Instant at,
                                 List<LevelRepository.VoiceCheckpoint> checkpoints,
                                 CompletableFuture<SettingsVersion> completion) implements Write {}
    private record Participant(long guildId, long userId) {}
    private record TextCooldown(long revision, Instant until) {}
}

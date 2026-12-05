package com.norule.musicbot.service.leveling;

import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelRepository.Award;
import com.norule.musicbot.domain.leveling.LevelRepository.SettingsVersion;
import com.norule.musicbot.domain.leveling.LevelRepository.VoiceProgress;
import com.norule.musicbot.domain.leveling.LevelRepository.VoiceCheckpoint;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

public final class VoiceXpService {
    static final long REMAINDER_TTL_SECONDS = 300;
    private static final long MINUTE_MS = 60_000;
    private static final long MAX_OBSERVED_GAP_MS = 2 * MINUTE_MS;
    private static final long REMAINDER_TTL_MS = REMAINDER_TTL_SECONDS * 1_000L;
    private static final int MAX_REMAINDERS = 32_768;
    private final LevelingService leveling;
    private final String generation = UUID.randomUUID().toString();
    private final Map<Channel, Observation> observations = new HashMap<>();
    private final LinkedHashMap<Participant, Remainder> remainders = new LinkedHashMap<>(16, 0.75f, true);
    private long sequence;

    public VoiceXpService(LevelingService leveling) {
        this.leveling = leveling;
        var saved = leveling.recentVoiceProgress(MAX_REMAINDERS);
        for (VoiceProgress progress : saved.reversed()) {
            remainders.put(new Participant(progress.guildId(), progress.userId()), new Remainder(progress.day(),
                    progress.revision(), progress.at().toEpochMilli(), progress.millis(), progress.weightedXp()));
        }
    }

    public synchronized void observe(long guildId, long channelId, SettingsVersion settings, Map<Long, Set<Long>> eligible, Instant at) {
        Channel channel = new Channel(guildId, channelId);
        Observation previous = observations.get(channel);
        if (previous != null && at.isBefore(previous.at())) {
            return;
        }
        if (settings == null) {
            observations.remove(channel);
            return;
        }
        if (previous != null && previous.revision() == settings.revision()) {
            settle(channel, settings, previous, at, remainders, leveling::voice);
        }
        if (eligible.isEmpty()) {
            observations.remove(channel);
        } else {
            observations.put(channel, new Observation(at, settings.revision(), Map.copyOf(eligible)));
        }
    }

    synchronized SettingsVersion changeSettings(long guildId, SettingsVersion previous, Instant at,
                                                Function<List<VoiceCheckpoint>, SettingsVersion> save) {
        var pending = new LinkedHashMap<Participant, Remainder>();
        var checkpoints = new ArrayList<VoiceCheckpoint>();
        observations.forEach((channel, observation) -> {
            if (channel.guildId() == guildId && observation.revision() == previous.revision()) {
                settle(channel, previous, observation, at, pending, checkpoints::add);
            }
        });
        // Leave the observation and its progress intact if the settings transaction fails.
        SettingsVersion saved = save.apply(checkpoints);
        if (saved.revision() == previous.revision()) return saved;

        discontinue(guildId);
        if (previous.settings().preservesVoiceProgress(saved.settings())) {
            pending.forEach(this::remember);
            remainders.replaceAll((member, remainder) -> member.guildId() == guildId && remainder.revision() == previous.revision()
                    ? new Remainder(remainder.day(), saved.revision(), remainder.lastSeenMs(), remainder.milliseconds(), remainder.weightedXp())
                    : remainder);
        } else {
            remainders.keySet().removeIf(member -> member.guildId() == guildId);
        }
        return saved;
    }

    public synchronized void prune(Instant now, Set<Long> activeGuilds) {
        observations.keySet().removeIf(channel -> !activeGuilds.contains(channel.guildId));
        remainders.entrySet().removeIf(entry -> !activeGuilds.contains(entry.getKey().guildId)
                || now.toEpochMilli() - entry.getValue().lastSeenMs > REMAINDER_TTL_MS);
    }

    public synchronized void discontinue(Long guildId) {
        if (guildId == null) {
            observations.clear();
        } else {
            observations.keySet().removeIf(channel -> channel.guildId == guildId.longValue());
        }
    }

    private void settle(Channel channel, SettingsVersion settings, Observation previous, Instant at,
                        Map<Participant, Remainder> progress, Consumer<VoiceCheckpoint> checkpoint) {
        long start = previous.at().toEpochMilli();
        long end = at.toEpochMilli();
        if (end <= start || end - start > Math.max(MAX_OBSERVED_GAP_MS, settings.settings().options().voiceSettlementSeconds() * 2_000L)) {
            return;
        }
        ZoneId zone = settings.settings().zone();
        while (start < end) {
            LocalDate day = Instant.ofEpochMilli(start).atZone(zone).toLocalDate();
            long boundary = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
            long until = Math.min(end, boundary);
            for (var member : previous.eligible().entrySet()) {
                credit(channel, member.getKey(), member.getValue(), settings, day, start, until, progress, checkpoint);
            }
            start = until;
        }
    }

    private void credit(Channel channel, long userId, Set<Long> roles, SettingsVersion settings, LocalDate day, long start, long end,
                        Map<Participant, Remainder> progress, Consumer<VoiceCheckpoint> checkpoint) {
        Participant member = new Participant(channel.guildId, userId);
        Remainder prior = progress.get(member);
        if (prior == null && progress != remainders) prior = remainders.get(member);
        long milliseconds = 0;
        long weightedXp = 0;
        if (prior != null && prior.day().equals(day) && prior.revision() == settings.revision()
                && end - prior.lastSeenMs() <= REMAINDER_TTL_MS) {
            // A channel switch can be observed twice while JDA updates its cache.
            start = Math.max(start, prior.lastSeenMs());
            milliseconds = prior.milliseconds();
            weightedXp = prior.weightedXp();
        }
        if (end <= start) {
            return;
        }
        var rules = settings.settings().voice();
        int rate = settings.settings().options().applyMultiplier(rules.xpPerMinute(), channel.channelId, roles, true,
                Instant.ofEpochMilli(start), settings.settings().zone());
        long elapsed = end - start;
        int xp = 0;
        long firstMinute = MINUTE_MS - milliseconds;
        if (elapsed >= firstMinute) {
            weightedXp += firstMinute * rate;
            xp = (int) (weightedXp / MINUTE_MS);
            weightedXp %= MINUTE_MS;
            elapsed -= firstMinute;
            xp += (int) (elapsed / MINUTE_MS) * rate;
            milliseconds = 0;
            elapsed %= MINUTE_MS;
        }
        milliseconds += elapsed;
        weightedXp += elapsed * rate;
        Remainder remainder = new Remainder(day, settings.revision(), end, milliseconds, weightedXp);
        if (progress == remainders) remember(member, remainder);
        else progress.put(member, remainder);
        Instant observedAt = Instant.ofEpochMilli(end);
        Award award = xp == 0 ? null : new Award(channel.guildId, userId, channel.channelId, LevelRepository.Source.VOICE,
                "voice:" + generation + ":" + ++sequence, observedAt, day, xp, rules.dailyCap(), 0, 0, null, settings.revision());
        checkpoint.accept(new VoiceCheckpoint(new VoiceProgress(channel.guildId, userId, day, settings.revision(), observedAt,
                milliseconds, weightedXp), award));
    }

    private void remember(Participant member, Remainder remainder) {
        remainders.put(member, remainder);
        if (remainders.size() > MAX_REMAINDERS) remainders.pollFirstEntry();
    }

    private record Channel(long guildId, long channelId) {}
    private record Participant(long guildId, long userId) {}
    private record Observation(Instant at, long revision, Map<Long, Set<Long>> eligible) {}
    private record Remainder(LocalDate day, long revision, long lastSeenMs, long milliseconds, long weightedXp) {}
}

package com.norule.musicbot.domain.leveling;

import java.net.URI;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public record LevelOptions(int voiceSettlementSeconds, Set<Long> leaderboardExcludedMembers,
                           double multiplierCap, List<Multiplier> multipliers, RankStyle rankStyle) {
    public static final LevelOptions DEFAULT = new LevelOptions(60, Set.of(), 5.0, List.of(), new RankStyle(0x172629, 0x65daba, ""));

    public LevelOptions {
        LevelSettings.VoiceNumber.SETTLEMENT_SECONDS.validate(voiceSettlementSeconds);
        leaderboardExcludedMembers = Set.copyOf(leaderboardExcludedMembers);
        multipliers = List.copyOf(multipliers);
        Objects.requireNonNull(rankStyle);
        if (leaderboardExcludedMembers.size() > 250
                || leaderboardExcludedMembers.stream().anyMatch(id -> id < 1) || !Double.isFinite(multiplierCap)
                || multiplierCap < 1 || multiplierCap > 10 || multipliers.size() > 100) {
            throw new IllegalArgumentException("Invalid advanced leveling options");
        }
    }

    public int applyMultiplier(int xp, long channel, Set<Long> roles, boolean voice, Instant at, ZoneId zone) {
        if (multipliers.isEmpty()) return xp;
        var matched = new EnumMap<Scope, Double>(Scope.class);
        for (Multiplier multiplier : multipliers) {
            if (multiplier.matches(channel, roles, voice, at, zone)) {
                matched.merge(multiplier.scope(), multiplier.factor(), Math::max);
            }
        }
        double total = 1;
        for (double factor : matched.values()) total *= factor;
        return Math.toIntExact(Math.round(xp * Math.min(total, multiplierCap)));
    }

    public enum Scope { SERVER, ROLE, CHANNEL, VOICE_CHANNEL, WEEKEND, SCHEDULED }

    public record Multiplier(Scope scope, long target, double factor, Instant start, Instant end) {
        public Multiplier {
            Objects.requireNonNull(scope);
            boolean needsTarget = scope == Scope.CHANNEL || scope == Scope.VOICE_CHANNEL || scope == Scope.ROLE;
            if (!Double.isFinite(factor) || factor < 1 || factor > 10 || (needsTarget ? target <= 0 : target != 0)
                    || ((start == null) != (end == null)) || (scope == Scope.SCHEDULED && start == null)
                    || (start != null && (!start.isBefore(end) || start.isBefore(Instant.EPOCH)
                    || end.isAfter(Instant.parse("9999-12-31T00:00:00Z"))))) {
                throw new IllegalArgumentException("Invalid XP multiplier");
            }
        }

        private boolean matches(long channel, Set<Long> roles, boolean voice, Instant at, ZoneId zone) {
            if (start != null && (at.isBefore(start) || !at.isBefore(end))) return false;
            return switch (scope) {
                case SERVER, SCHEDULED -> true;
                case ROLE -> roles.contains(target);
                case CHANNEL -> !voice && channel == target;
                case VOICE_CHANNEL -> voice && channel == target;
                case WEEKEND -> at.atZone(zone).getDayOfWeek().compareTo(DayOfWeek.SATURDAY) >= 0;
            };
        }
    }

    public record RankStyle(int background, int accent, String image) {
        public RankStyle {
            Objects.requireNonNull(image);
            if (background < 0 || background > 0xffffff || accent < 0 || accent > 0xffffff || image.length() > 1_024) {
                throw new IllegalArgumentException("Invalid rank card style");
            }
            if (!image.isEmpty()) {
                URI url = URI.create(image);
                if (!"https".equalsIgnoreCase(url.getScheme()) || !"cdn.discordapp.com".equalsIgnoreCase(url.getHost())
                        || url.getUserInfo() != null || url.getPort() != -1 || url.getFragment() != null
                        || !url.getPath().matches("/attachments/[0-9]+/[0-9]+/[^/]+")) {
                    throw new IllegalArgumentException("Invalid rank card image URL");
                }
            }
        }
    }
}

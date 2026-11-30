package com.norule.musicbot.domain.leveling;

import java.time.ZoneId;
import java.net.URI;
import java.util.Objects;
import java.util.Set;

public record LevelSettings(boolean enabled, ZoneId zone, LevelFormula formula, Text text, Voice voice,
                            Set<Long> excludedChannels, Set<Long> excludedRoles, RewardMode rewardMode,
                            Notification notification, LevelOptions options) {
    public static final LevelSettings DEFAULT = new LevelSettings(false, ZoneId.of("UTC"), LevelFormula.DEFAULT,
            new Text(15, 25, 60, 3, 3_000, 600, false),
            new Voice(5, 2, 3_000, true, false, false, false, true), Set.of(), Set.of(), RewardMode.STACK,
            Notification.DEFAULT, LevelOptions.DEFAULT);

    public LevelSettings {
        Objects.requireNonNull(zone);
        Objects.requireNonNull(formula);
        Objects.requireNonNull(text);
        Objects.requireNonNull(voice);
        Objects.requireNonNull(rewardMode);
        Objects.requireNonNull(notification);
        Objects.requireNonNull(options);
        excludedChannels = Set.copyOf(excludedChannels);
        excludedRoles = Set.copyOf(excludedRoles);
        if (excludedChannels.size() > 250 || excludedRoles.size() > 250
                || excludedChannels.stream().anyMatch(id -> id <= 0)
                || excludedRoles.stream().anyMatch(id -> id <= 0)) {
            throw new IllegalArgumentException("Invalid XP exclusions");
        }
    }

    public LevelSettings withEnabled(boolean value) {
        return new LevelSettings(value, zone, formula, text, voice, excludedChannels, excludedRoles, rewardMode, notification, options);
    }

    public boolean excludes(long channel, long parent, Set<Long> memberRoles) {
        return excludedChannels.contains(channel) || excludedChannels.contains(parent)
                || memberRoles.stream().anyMatch(excludedRoles::contains);
    }

    public record Text(int minimumXp, int maximumXp, int cooldownSeconds, int minimumLength, int dailyCap,
                       int duplicateSeconds, boolean allowNonAlphanumeric) {
        public Text {
            if (minimumXp < 1 || maximumXp < minimumXp || maximumXp > 10_000
                    || cooldownSeconds < 1 || cooldownSeconds > 86_400 || minimumLength < 1 || minimumLength > 4_000
                    || dailyCap < 1 || dailyCap > 1_000_000 || duplicateSeconds < 0 || duplicateSeconds > 86_400) {
                throw new IllegalArgumentException("Invalid text XP settings");
            }
        }
    }

    public record Voice(int xpPerMinute, int minimumHumans, int dailyCap, boolean allowSelfMute,
                        boolean allowSelfDeafen, boolean allowServerDeafen, boolean allowStage,
                        boolean allowPrivateRooms) {
        public Voice {
            if (xpPerMinute < 1 || xpPerMinute > 10_000 || minimumHumans < 2 || minimumHumans > 99
                    || dailyCap < 1 || dailyCap > 1_000_000) {
                throw new IllegalArgumentException("Invalid voice XP settings");
            }
        }
    }

    public enum RewardMode { STACK, REPLACE }
    public enum Destination { OFF, ORIGINAL, CHANNEL, DIRECT }
    public enum NoticeWhen { EVERY_LEVEL, MILESTONE, SPECIFIC, REWARD }

    public record Notification(Destination destination, long channelId, boolean embed, NoticeWhen when,
                               int milestone, int color, String image, boolean mention, String template,
                               String title, boolean showAvatar, boolean showXp, boolean showRank,
                               boolean showProgress, boolean showRewards, int deleteAfterSeconds, Set<Integer> specificLevels) {
        public static final Notification DEFAULT = new Notification(Destination.ORIGINAL, 0, true,
                NoticeWhen.EVERY_LEVEL, 1, 0x2B9D8F, "", false, "");

        public Notification(Destination destination, long channelId, boolean embed, NoticeWhen when,
                            int milestone, int color, String image, boolean mention, String template) {
            this(destination, channelId, embed, when, milestone, color, image, mention, template,
                    "", false, false, false, false, true, 0, Set.of());
        }

        public Notification {
            Objects.requireNonNull(destination);
            Objects.requireNonNull(when);
            Objects.requireNonNull(image);
            Objects.requireNonNull(template);
            Objects.requireNonNull(title);
            specificLevels = Set.copyOf(specificLevels);
            if (channelId < 0 || (destination == Destination.CHANNEL && channelId == 0) || milestone < 1
                    || milestone > 1_000 || color < 0 || color > 0xffffff || template.length() > 1_500 || image.length() > 1_024
                    || title.length() > 256 || deleteAfterSeconds < 0 || deleteAfterSeconds > 86_400
                    || (when == NoticeWhen.SPECIFIC && specificLevels.isEmpty())
                    || specificLevels.stream().anyMatch(level -> level < 1 || level > 1_000)) {
                throw new IllegalArgumentException("Invalid notification settings");
            }
            if (!image.isEmpty()) {
                URI url = URI.create(image);
                if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null || url.getUserInfo() != null) {
                    throw new IllegalArgumentException("Invalid notification image URL");
                }
            }
        }

        public boolean matchesLevels(int oldLevel, int newLevel) {
            return switch (when) {
                case MILESTONE -> newLevel / milestone > oldLevel / milestone;
                case SPECIFIC -> specificLevels.stream().anyMatch(level -> oldLevel < level && level <= newLevel);
                case EVERY_LEVEL, REWARD -> true;
            };
        }
    }
}

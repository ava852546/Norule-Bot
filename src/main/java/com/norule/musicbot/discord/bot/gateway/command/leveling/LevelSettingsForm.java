package com.norule.musicbot.discord.bot.gateway.command.leveling;

import com.norule.musicbot.domain.leveling.LevelFormula;
import com.norule.musicbot.domain.leveling.LevelOptions;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.domain.leveling.LevelSettings.VoiceNumber;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.modals.Modal;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

enum LevelSettingsForm {
    GENERAL, TEXT, FILTER, VOICE, ELIGIBILITY, DESTINATION, TRIGGER, MESSAGE, NOTICE_DETAILS,
    REWARD_MODE, REWARD, MULTIPLIER_CAP, MULTIPLIER_ADD, MULTIPLIER_REMOVE,
    EXCLUDED_CHANNELS, EXCLUDED_ROLES, FORMULA;

    List<Field> fields(LevelSettings settings) {
        var text = settings.text();
        var voice = settings.voice();
        var notice = settings.notification();
        var formula = settings.formula();
        return switch (this) {
            case GENERAL -> List.of(toggle("enabled", settings.enabled()), input("zone", settings.zone().getId(), 100));
            case TEXT -> List.of(number("minimum_xp", text.minimumXp()), number("maximum_xp", text.maximumXp()),
                    number("cooldown", text.cooldownSeconds()), number("minimum_length", text.minimumLength()),
                    number("text_cap", text.dailyCap()));
            case FILTER -> List.of(number("duplicate_window", text.duplicateSeconds()), toggle("symbols", text.allowNonAlphanumeric()));
            case VOICE -> List.of(voiceNumber(VoiceNumber.XP_PER_MINUTE, voice.xpPerMinute()),
                    voiceNumber(VoiceNumber.MINIMUM_HUMANS, voice.minimumHumans()), voiceNumber(VoiceNumber.DAILY_CAP, voice.dailyCap()),
                    voiceNumber(VoiceNumber.SETTLEMENT_SECONDS, settings.options().voiceSettlementSeconds()));
            case ELIGIBILITY -> List.of(toggle("self_mute", voice.allowSelfMute()), toggle("self_deafen", voice.allowSelfDeafen()),
                    toggle("server_deafen", voice.allowServerDeafen()), toggle("stage", voice.allowStage()),
                    toggle("private_rooms", voice.allowPrivateRooms()));
            case DESTINATION -> List.of(choice("destination", notice.destination()), optional("channel_id", idOrEmpty(notice.channelId()), 20),
                    choice("format", notice.embed() ? Format.EMBED : Format.PLAIN), toggle("mention", notice.mention()));
            case TRIGGER -> List.of(choice("when", notice.when()), number("milestone", notice.milestone()),
                    optional("specific_levels", notice.specificLevels().stream().sorted().map(String::valueOf)
                            .collect(Collectors.joining(",")), 4_000));
            case MESSAGE -> List.of(optional("title", notice.title(), 256), optional("template", notice.template(), 1_500),
                    input("color", "#%06x".formatted(notice.color()), 7), optional("image", notice.image(), 1_024),
                    number("delete_after", notice.deleteAfterSeconds()));
            case NOTICE_DETAILS -> List.of(toggle("avatar", notice.showAvatar()), toggle("show_xp", notice.showXp()),
                    toggle("show_rank", notice.showRank()), toggle("show_progress", notice.showProgress()),
                    toggle("show_rewards", notice.showRewards()));
            case REWARD_MODE -> List.of(choice("reward_mode", settings.rewardMode()));
            case REWARD -> List.of(choice("operation", RewardOperation.ADD), input("role_id", "", 20), number("level", 1));
            case MULTIPLIER_CAP -> List.of(number("multiplier_cap", settings.options().multiplierCap()));
            case MULTIPLIER_ADD -> List.of(choice("scope", LevelOptions.Scope.SERVER), optional("target_id", "", 20),
                    number("factor", 1), optional("start", "", 30), optional("end", "", 30));
            case MULTIPLIER_REMOVE -> List.of(input("index", "", 3));
            case EXCLUDED_CHANNELS -> List.of(choice("operation", Operation.ADD), input("channel_id", "", 20));
            case EXCLUDED_ROLES -> List.of(choice("operation", Operation.ADD), input("role_id", "", 20));
            case FORMULA -> List.of(number("quadratic", formula.quadratic()), number("linear", formula.linear()),
                    number("base", formula.base()), number("maximum_level", formula.maximumLevel()));
        };
    }

    Modal modal(String id, LevelSettings settings, UnaryOperator<String> t) {
        var builder = Modal.create(id, LevelSettingsView.limit(t.apply(key()), 45));
        for (Field field : fields(settings)) {
            builder.addComponents(field.component(t));
        }
        return builder.build();
    }

    LevelSettings apply(LevelSettings settings, Values value) {
        var text = settings.text();
        var voice = settings.voice();
        var options = settings.options();
        var formula = settings.formula();
        var zone = settings.zone();
        var channels = settings.excludedChannels();
        var roles = settings.excludedRoles();
        var rewardMode = settings.rewardMode();
        boolean enabled = settings.enabled();
        switch (this) {
            case GENERAL -> {
                enabled = value.on("enabled");
                zone = ZoneId.of(value.trimmed("zone"));
            }
            case TEXT -> text = new LevelSettings.Text(value.integer("minimum_xp"), value.integer("maximum_xp"),
                    value.integer("cooldown"), value.integer("minimum_length"), value.integer("text_cap"),
                    text.duplicateSeconds(), text.allowNonAlphanumeric());
            case FILTER -> text = new LevelSettings.Text(text.minimumXp(), text.maximumXp(), text.cooldownSeconds(),
                    text.minimumLength(), text.dailyCap(), value.integer("duplicate_window"), value.on("symbols"));
            case VOICE -> {
                voice = new LevelSettings.Voice(value.voiceInteger(VoiceNumber.XP_PER_MINUTE), value.voiceInteger(VoiceNumber.MINIMUM_HUMANS),
                        value.voiceInteger(VoiceNumber.DAILY_CAP),
                        voice.allowSelfMute(), voice.allowSelfDeafen(), voice.allowServerDeafen(), voice.allowStage(), voice.allowPrivateRooms());
                options = new LevelOptions(value.voiceInteger(VoiceNumber.SETTLEMENT_SECONDS), options.leaderboardExcludedMembers(),
                        options.multiplierCap(), options.multipliers(), options.rankStyle());
            }
            case ELIGIBILITY -> voice = new LevelSettings.Voice(voice.xpPerMinute(), voice.minimumHumans(), voice.dailyCap(),
                    value.on("self_mute"), value.on("self_deafen"), value.on("server_deafen"), value.on("stage"), value.on("private_rooms"));
            case REWARD_MODE -> rewardMode = value.choice("reward_mode", LevelSettings.RewardMode.class);
            case EXCLUDED_CHANNELS -> channels = updateIds(channels, value.id("channel_id"), value.adding());
            case EXCLUDED_ROLES -> roles = updateIds(roles, value.id("role_id"), value.adding());
            case MULTIPLIER_CAP, MULTIPLIER_ADD, MULTIPLIER_REMOVE -> options = multipliers(options, value);
            case FORMULA -> formula = new LevelFormula(value.integer("quadratic"), value.integer("linear"),
                    value.integer("base"), value.integer("maximum_level"));
            case REWARD -> throw new IllegalArgumentException("Rewards use a separate repository operation");
            case DESTINATION, TRIGGER, MESSAGE, NOTICE_DETAILS -> { /* Applied to the notification record below. */ }
        }
        return new LevelSettings(enabled, zone, formula, text, voice, channels, roles, rewardMode,
                notification(settings.notification(), value), options);
    }

    private LevelSettings.Notification notification(LevelSettings.Notification n, Values value) {
        return switch (this) {
            case DESTINATION -> new LevelSettings.Notification(value.choice("destination", LevelSettings.Destination.class),
                    value.optionalId("channel_id"), value.choice("format", Format.class) == Format.EMBED, n.when(), n.milestone(),
                    n.color(), n.image(), value.on("mention"), n.template(), n.title(), n.showAvatar(), n.showXp(),
                    n.showRank(), n.showProgress(), n.showRewards(), n.deleteAfterSeconds(), n.specificLevels());
            case TRIGGER -> new LevelSettings.Notification(n.destination(), n.channelId(), n.embed(),
                    value.choice("when", LevelSettings.NoticeWhen.class), value.integer("milestone"), n.color(), n.image(),
                    n.mention(), n.template(), n.title(), n.showAvatar(), n.showXp(), n.showRank(), n.showProgress(),
                    n.showRewards(), n.deleteAfterSeconds(), value.levels());
            case MESSAGE -> new LevelSettings.Notification(n.destination(), n.channelId(), n.embed(), n.when(), n.milestone(),
                    value.color(), value.trimmed("image"), n.mention(), value.get("template"), value.trimmed("title"),
                    n.showAvatar(), n.showXp(), n.showRank(), n.showProgress(), n.showRewards(),
                    value.integer("delete_after"), n.specificLevels());
            case NOTICE_DETAILS -> new LevelSettings.Notification(n.destination(), n.channelId(), n.embed(), n.when(), n.milestone(),
                    n.color(), n.image(), n.mention(), n.template(), n.title(), value.on("avatar"), value.on("show_xp"),
                    value.on("show_rank"), value.on("show_progress"), value.on("show_rewards"), n.deleteAfterSeconds(), n.specificLevels());
            default -> n;
        };
    }

    private LevelOptions multipliers(LevelOptions options, Values value) {
        var multipliers = new ArrayList<>(options.multipliers());
        double cap = options.multiplierCap();
        switch (this) {
            case MULTIPLIER_CAP -> cap = value.decimal("multiplier_cap");
            case MULTIPLIER_ADD -> multipliers.add(new LevelOptions.Multiplier(value.choice("scope", LevelOptions.Scope.class),
                    value.optionalId("target_id"), value.decimal("factor"), value.instant("start"), value.instant("end")));
            case MULTIPLIER_REMOVE -> {
                int index = value.integer("index") - 1;
                if (index < 0 || index >= multipliers.size()) throw new IllegalArgumentException("Invalid multiplier index");
                multipliers.remove(index);
            }
            default -> throw new IllegalStateException("Unexpected multiplier form");
        }
        return new LevelOptions(options.voiceSettlementSeconds(), options.leaderboardExcludedMembers(), cap, multipliers, options.rankStyle());
    }

    private static Set<Long> updateIds(Set<Long> current, long id, boolean add) {
        var ids = new HashSet<>(current);
        if (add) ids.add(id);
        else ids.remove(id);
        return ids;
    }

    String key() {
        return "form_" + name().toLowerCase(Locale.ROOT);
    }

    private static Field number(String key, Number current) {
        return input(key, current.toString(), 12);
    }

    private static Field voiceNumber(VoiceNumber field, int current) {
        return new Field(voiceKey(field), Integer.toString(current), 32, true, List.of(), field);
    }

    static String voiceKey(VoiceNumber field) {
        return switch (field) {
            case XP_PER_MINUTE -> "voice_rate";
            case MINIMUM_HUMANS -> "minimum_humans";
            case DAILY_CAP -> "voice_cap";
            case SETTLEMENT_SECONDS -> "settlement";
        };
    }

    static String voiceRange(String template, VoiceNumber field) {
        return template.replace("{min}", Integer.toString(field.min())).replace("{max}", Integer.toString(field.max()));
    }

    private static Field input(String key, String current, int limit) {
        return new Field(key, current, limit, true, List.of(), null);
    }

    private static Field optional(String key, String current, int limit) {
        return new Field(key, current, limit, false, List.of(), null);
    }

    private static Field toggle(String key, boolean current) {
        return choice(key, current ? Toggle.ON : Toggle.OFF);
    }

    private static <E extends Enum<E>> Field choice(String key, E current) {
        return new Field(key, current.name(), 0, true,
                Arrays.stream(current.getDeclaringClass().getEnumConstants()).map(Enum::name).toList(), null);
    }

    private static String idOrEmpty(long id) {
        return id == 0 ? "" : Long.toString(id);
    }

    private enum Toggle { ON, OFF }
    private enum Format { EMBED, PLAIN }
    private enum Operation { ADD, REMOVE }
    enum RewardOperation { ADD, REMOVE, ENABLE, DISABLE }

    record Field(String key, String current, int limit, boolean required, List<String> choices, VoiceNumber voiceNumber) {
        Label component(UnaryOperator<String> t) {
            String label = LevelSettingsView.limit(t.apply(key), 45);
            if (!choices.isEmpty()) {
                var menu = StringSelectMenu.create(key).setRequired(true);
                choices.forEach(choice -> menu.addOption(LevelSettingsView.limit(t.apply(optionKey(choice)), 100), choice));
                return Label.of(label, menu.setDefaultValues(current).build());
            }
            var builder = TextInput.create(key, limit > 100 ? TextInputStyle.PARAGRAPH : TextInputStyle.SHORT)
                    .setMaxLength(limit).setRequired(required);
            if (!current.isEmpty()) builder.setValue(current);
            Label input = Label.of(label, builder.build());
            if (voiceNumber == null) return input;
            String hint = switch (voiceNumber) {
                case MINIMUM_HUMANS -> "voice_range_solo";
                case SETTLEMENT_SECONDS -> "voice_range_seconds";
                default -> "voice_range";
            };
            String description = t.apply(hint);
            if (!description.contains("{min}")) description = "{min}–{max}";
            return input.withDescription(LevelSettingsView.limit(voiceRange(description, voiceNumber), 100));
        }

        String display(UnaryOperator<String> t) {
            if (!choices.isEmpty()) return t.apply(optionKey(current));
            return current.isBlank() ? t.apply("none") : current;
        }

        private String optionKey(String option) {
            if (option.equals("ON") || option.equals("OFF") && choices.contains("ON")) {
                return "toggle_" + option.toLowerCase(Locale.ROOT);
            }
            return key + "_" + option.toLowerCase(Locale.ROOT);
        }
    }

    record Values(ModalInteractionEvent event) {
        String get(String key) {
            var value = event.getValue(key);
            return value == null ? "" : java.util.Objects.toString(value.getAsOptionalString(), "");
        }

        String trimmed(String key) { return get(key).strip(); }
        int integer(String key) { return Integer.parseInt(trimmed(key)); }
        int voiceInteger(VoiceNumber field) {
            try {
                return field.validate(integer(voiceKey(field)));
            } catch (NumberFormatException invalid) {
                throw field.invalidInteger();
            }
        }
        double decimal(String key) { return Double.parseDouble(trimmed(key)); }

        long id(String key) {
            long id = Long.parseLong(trimmed(key));
            if (id < 1) throw new IllegalArgumentException("Invalid Discord ID");
            return id;
        }

        long optionalId(String key) { return trimmed(key).isEmpty() ? 0 : id(key); }
        Instant instant(String key) { return trimmed(key).isEmpty() ? null : Instant.parse(trimmed(key)); }
        boolean on(String key) { return choice(key, Toggle.class) == Toggle.ON; }
        boolean adding() { return choice("operation", Operation.class) == Operation.ADD; }

        int color() {
            String color = trimmed("color");
            if (!color.matches("#?[0-9a-fA-F]{6}")) throw new IllegalArgumentException("Invalid RGB color");
            return Integer.parseInt(color.replace("#", ""), 16);
        }

        Set<Integer> levels() {
            String levels = trimmed("specific_levels");
            if (levels.isEmpty()) return Set.of();
            return Arrays.stream(levels.split("[,，\\s]+")).map(Integer::parseInt).collect(Collectors.toUnmodifiableSet());
        }

        <E extends Enum<E>> E choice(String key, Class<E> type) {
            var mapping = event.getValue(key);
            if (mapping == null || mapping.getAsStringList().size() != 1) throw new IllegalArgumentException("Missing choice");
            return Enum.valueOf(type, mapping.getAsStringList().getFirst());
        }
    }
}

package com.norule.musicbot.discord.bot.gateway.command.leveling;

import com.norule.musicbot.domain.leveling.LevelOptions;
import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelSettings;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.MessageEmbed;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

import static com.norule.musicbot.discord.bot.gateway.command.leveling.LevelSettingsForm.*;
import static com.norule.musicbot.discord.bot.gateway.component.ComponentIds.LEVEL_SETTINGS_PREFIX;

final class LevelSettingsView {
    static final int COLOR = 0x2B9D8F;
    private static final int ITEMS_PER_PAGE = 8;
    private final UnaryOperator<String> t;

    LevelSettingsView(UnaryOperator<String> t) {
        this.t = t;
    }

    enum Page {
        HOME(GENERAL), TEXT_XP(TEXT, FILTER), VOICE_XP(VOICE, ELIGIBILITY),
        NOTIFICATIONS(DESTINATION, TRIGGER, MESSAGE, NOTICE_DETAILS), REWARDS(REWARD_MODE, REWARD),
        MULTIPLIERS(MULTIPLIER_CAP, MULTIPLIER_ADD, MULTIPLIER_REMOVE),
        CHANNELS(EXCLUDED_CHANNELS), ROLES(EXCLUDED_ROLES), LEVELS(FORMULA);

        private final List<LevelSettingsForm> forms;

        Page(LevelSettingsForm... forms) {
            this.forms = List.of(forms);
        }

        String key() {
            return "page_" + name().toLowerCase(Locale.ROOT);
        }

        boolean allows(LevelSettingsForm form) {
            return forms.contains(form);
        }
    }

    record Panel(MessageEmbed embed, List<ActionRow> rows) {}

    Panel render(String token, Page page, int index, LevelRepository.SettingsVersion version,
                 List<LevelRepository.RewardRule> rewards, List<LevelRepository.NoticeResult> notices,
                 String dashboard, String status, String confirmation) {
        LevelSettings settings = version.settings();
        var embed = new EmbedBuilder().setColor(COLOR).setTitle(limit(t.apply("settings") + " · " + t.apply(page.key()), 256));
        String prefix = LEVEL_SETTINGS_PREFIX + token + ":";
        if (confirmation != null) {
            embed.setDescription(limit(confirmation, 4_096));
            return new Panel(embed.build(), List.of(ActionRow.of(
                    Button.danger(prefix + "confirm", label("confirm")), Button.secondary(prefix + "cancel", label("cancel")))));
        }
        if (!status.isBlank()) embed.setDescription(limit(status, 512));
        switch (page) {
            case HOME -> {
                fields(embed, GENERAL, settings);
                field(embed, "destination", notificationState(settings));
                field(embed, "maximum_level", Integer.toString(settings.formula().maximumLevel()));
            }
            case TEXT_XP -> {
                fields(embed, TEXT, settings);
                fields(embed, FILTER, settings);
            }
            case VOICE_XP -> {
                fields(embed, VOICE, settings);
                fields(embed, ELIGIBILITY, settings);
                field(embed, "afk", t.apply("afk_excluded"));
            }
            case NOTIFICATIONS -> {
                fields(embed, DESTINATION, settings);
                fields(embed, TRIGGER, settings);
                fields(embed, MESSAGE, settings);
                fields(embed, NOTICE_DETAILS, settings);
                field(embed, "placeholders", t.apply("placeholder_list"));
                List<String> recent = notices.stream().limit(3).map(notice -> "Lv. " + notice.oldLevel() + " → "
                        + notice.newLevel() + " · " + t.apply("notice_status_" + notice.status().name().toLowerCase(Locale.ROOT))
                        + " · " + t.apply("notice_reason_" + notice.reason().name().toLowerCase(Locale.ROOT))
                        + " · <t:" + notice.at().getEpochSecond() + ":R>").toList();
                field(embed, "recent_notices", recent.isEmpty() ? t.apply("none") : String.join("\n", recent));
            }
            case REWARDS -> fields(embed, REWARD_MODE, settings);
            case MULTIPLIERS -> fields(embed, MULTIPLIER_CAP, settings);
            case LEVELS -> {
                fields(embed, FORMULA, settings);
                field(embed, "formula_explanation", t.apply("formula_explanation_value"));
            }
            case CHANNELS, ROLES -> { /* The paginated exclusion list is shown below. */ }
        }
        List<String> items = items(page, settings, rewards);
        int pageSize = page == Page.REWARDS ? 5 : ITEMS_PER_PAGE;
        int last = Math.max(0, (items.size() - 1) / pageSize);
        int current = Math.clamp(index, 0, last);
        if (page == Page.REWARDS || page == Page.MULTIPLIERS || page == Page.CHANNELS || page == Page.ROLES) {
            List<String> subset = items.subList(Math.min(items.size(), current * pageSize),
                    Math.min(items.size(), (current + 1) * pageSize));
            field(embed, "entries", subset.isEmpty() ? t.apply("none") : String.join("\n", subset));
        }
        if (last > 0) embed.setFooter((current + 1) + " / " + (last + 1));
        var select = StringSelectMenu.create(prefix + "page").setPlaceholder(label("choose_category"));
        for (Page choice : Page.values()) select.addOption(label(choice.key()), choice.name());
        var rows = new ArrayList<ActionRow>();
        rows.add(ActionRow.of(select.setDefaultValues(page.name()).build()));
        List<Button> edits = page.forms.stream().map(form -> Button.primary(prefix + "form:" + form.name(), label(form.key()))).toList();
        rows.add(ActionRow.of(edits));
        if (last > 0) {
            rows.add(ActionRow.of(Button.secondary(prefix + "list:" + (current - 1), label("previous")).withDisabled(current == 0),
                    Button.secondary(prefix + "list:" + (current + 1), label("next")).withDisabled(current == last)));
        }
        var controls = new ArrayList<Button>();
        if (page != Page.HOME) controls.add(Button.secondary(prefix + "home", label("back")));
        controls.add(Button.secondary(prefix + "refresh", label("refresh")));
        if (page == Page.HOME) controls.add(Button.danger(prefix + "reset", label("defaults")));
        if (page == Page.NOTIFICATIONS) controls.add(Button.secondary(prefix + "test", label("test")));
        if (!dashboard.isBlank()) controls.add(Button.link(dashboard, label("dashboard")));
        rows.add(ActionRow.of(controls));
        return new Panel(embed.build(), List.copyOf(rows));
    }

    private String notificationState(LevelSettings settings) {
        return t.apply("destination_" + settings.notification().destination().name().toLowerCase(Locale.ROOT));
    }

    private void fields(EmbedBuilder embed, LevelSettingsForm form, LevelSettings settings) {
        for (var field : form.fields(settings)) {
            String display = field.display(t);
            if (field.key().equals("channel_id") && !field.current().isEmpty()) display = "<#" + field.current() + ">";
            if (field.key().equals("template") && field.current().isBlank()) display = t.apply("default_template");
            if (field.key().equals("specific_levels") && display.length() > 260) {
                display = limit(display, 240) + " (" + settings.notification().specificLevels().size() + ")";
            }
            field(embed, field.key(), limit(display, 750));
        }
    }

    private List<String> items(Page page, LevelSettings settings, List<LevelRepository.RewardRule> rewards) {
        return switch (page) {
            case REWARDS -> rewards.stream().map(this::rewardRule).toList();
            case CHANNELS -> settings.excludedChannels().stream().sorted().map(id -> "<#" + id + ">").toList();
            case ROLES -> settings.excludedRoles().stream().sorted().map(id -> "<@&" + id + ">").toList();
            case MULTIPLIERS -> {
                List<LevelOptions.Multiplier> values = settings.options().multipliers();
                yield IntStream.range(0, values.size()).mapToObj(i -> multiplier(i, values.get(i))).toList();
            }
            default -> List.of();
        };
    }

    private String rewardRule(LevelRepository.RewardRule rule) {
        String state = t.apply("reward_state_" + rule.state().name().toLowerCase(Locale.ROOT));
        String detail = rule.reason() == null ? "" : switch (rule.reason()) {
            case MISSING -> t.apply("reward_role_deleted");
            default -> t.apply("role_assignment." + rule.reason().name().toLowerCase(Locale.ROOT));
        };
        String reason = detail.isEmpty() ? "" : "\n" + detail;
        return limit(reward(rule.reward()) + " · " + state + reason, 195);
    }

    String multiplier(int index, LevelOptions.Multiplier multiplier) {
        String target = switch (multiplier.scope()) {
            case ROLE -> " <@&" + multiplier.target() + ">";
            case CHANNEL, VOICE_CHANNEL -> " <#" + multiplier.target() + ">";
            default -> "";
        };
        String time = multiplier.start() == null ? "" : " · <t:" + multiplier.start().getEpochSecond() + ":f> → <t:"
                + multiplier.end().getEpochSecond() + ":f>";
        return (index + 1) + ". " + limit(t.apply("scope_" + multiplier.scope().name().toLowerCase(Locale.ROOT)), 30)
                + target + " ×" + multiplier.factor() + time;
    }

    static String reward(LevelRepository.Reward reward) {
        return "Lv. " + reward.level() + " · <@&" + reward.roleId() + ">";
    }

    private void field(EmbedBuilder embed, String key, String value) {
        embed.addField(limit(t.apply(key), 100), limit(value, 1_024), false);
    }

    private String label(String key) {
        return limit(t.apply(key), 80);
    }

    static String limit(String value, int size) {
        if (value.length() <= size) return value;
        int end = size - 1;
        if (Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end) + "…";
    }
}

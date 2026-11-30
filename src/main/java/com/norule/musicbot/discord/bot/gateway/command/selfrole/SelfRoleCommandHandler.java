package com.norule.musicbot.discord.bot.gateway.command.selfrole;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.norule.musicbot.discord.bot.gateway.component.ComponentIds;
import com.norule.musicbot.discord.bot.ops.selfrole.SelfRoleOps;
import com.norule.musicbot.discord.bot.ops.selfrole.SelfRolePermissionValidator;
import com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine;
import com.norule.musicbot.i18n.I18nService;
import net.dv8tion.jda.api.entities.IMentionable;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.interactions.DiscordLocale;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.norule.musicbot.discord.bot.gateway.command.CommandNames.*;
import static com.norule.musicbot.discord.bot.gateway.command.CommandOptions.*;
import static com.norule.musicbot.domain.selfrole.SelfRoleConfig.require;

public final class SelfRoleCommandHandler {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Supplier<I18nService> i18n;
    private final SelfRoleInteractionHandler interactions;
    private final SelfRolePermissionValidator permissions = new SelfRolePermissionValidator();

    public SelfRoleCommandHandler(Supplier<SelfRoleOps> ops, Supplier<I18nService> i18n, ScheduledExecutorService scheduler) {
        this.i18n = i18n;
        this.interactions = new SelfRoleInteractionHandler(ops, this::text, scheduler);
    }

    public void slash(SlashCommandInteractionEvent event, String defaultLang, Supplier<String> guildLang, Runnable logUsage) {
        String lang = language(event.getUserLocale(), defaultLang);
        interactions.answer(event, lang, () -> {
            logUsage.run();
            return execute(event, lang, guildLang);
        });
    }

    public boolean button(ButtonInteractionEvent event, String guildLang) {
        String id = event.getComponentId();
        String prefix = id.startsWith(ComponentIds.SELF_ROLE_CLEAR_PREFIX)
                ? ComponentIds.SELF_ROLE_CLEAR_PREFIX : ComponentIds.SELF_ROLE_BUTTON_PREFIX;
        if (!id.startsWith(prefix)) return false;
        interactions.apply(event, List.of(), prefix, language(event.getUserLocale(), guildLang));
        return true;
    }

    public boolean select(StringSelectInteractionEvent event, String guildLang) {
        if (!event.getComponentId().startsWith(ComponentIds.SELF_ROLE_SELECT_PREFIX)) return false;
        interactions.apply(event, event.getValues(), ComponentIds.SELF_ROLE_SELECT_PREFIX, language(event.getUserLocale(), guildLang));
        return true;
    }

    private String execute(SlashCommandInteractionEvent event, String lang, Supplier<String> guildLang) {
        SelfRoleOps ops = interactions.operations();
        String group = event.getSubcommandGroup();
        String sub = event.getSubcommandName();
        require(sub != null, "invalid");
        if (group == null && ROLE_LIST.equals(sub)) {
            var roles = ops.view(event.getGuild()).panels().stream().filter(Panel::enabled)
                    .filter(panel -> !panel.messageId().isEmpty() && event.getGuild().getGuildChannelById(panel.channelId()) != null)
                    .filter(panel -> event.getGuild().getGuildChannelById(panel.channelId())
                            instanceof net.dv8tion.jda.api.entities.channel.attribute.IPermissionContainer channel
                            && event.getMember() != null
                            && event.getMember().hasPermission(channel, net.dv8tion.jda.api.Permission.VIEW_CHANNEL))
                    .flatMap(panel -> panel.roleIds().stream()).collect(Collectors.toSet());
            return roleList(event, roles, lang);
        }
        if (group == null && ROLE_STATUS.equals(sub)) return roleList(event, ops.status(event.getGuild(), event.getUser().getId()), lang);
        permissions.manager(event.getMember());
        if (group == null && ROLE_LOGS.equals(sub)) {
            long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(number(event, SINCE_DAYS, 90));
            var logs = ops.audit(event.getMember(), id(event, USER), id(event, ROLE), cutoff, 12);
            return list(lang, logs.stream().map(entry -> "<t:" + entry.at() / 1000 + ":R> <@" + entry.memberId() + "> "
                    + (entry.added() ? "+" : "−") + "<@&" + entry.roleId() + ">").toList());
        }
        if (ROLE_RULE.equals(group) && ROLE_CONFIGURE.equals(sub)) return settings(ops, event, lang);
        if (ROLE_ITEM.equals(group)) {
            String panel = value(event, PANEL, "");
            ops.edit(event.getMember(), panel, 0, old -> editItem(event, old, sub));
            return text(lang, "saved_refresh");
        }
        require(ROLE_PANEL.equals(group), "invalid");
        return panel(ops, event, sub, lang, guildLang);
    }

    private String panel(SelfRoleOps ops, SlashCommandInteractionEvent event, String sub, String lang, Supplier<String> guildLang) {
        var member = event.getMember();
        String panel = value(event, PANEL, "");
        return switch (sub) {
            case ROLE_CREATE -> {
                ops.create(member, Panel.draft(panel, value(event, NAME, panel),
                        Layout.valueOf(value(event, LAYOUT, "BUTTONS")), Mode.valueOf(value(event, MODE, "TOGGLE"))));
                yield text(lang, "saved");
            }
            case ROLE_EDIT -> {
                ops.edit(member, panel, 0, old -> editPanel(event, old));
                yield text(lang, "saved_refresh");
            }
            case ROLE_DELETE -> {
                ops.delete(member, panel);
                yield text(lang, "deleted");
            }
            case ROLE_LIST -> list(lang, ops.view(event.getGuild()).panels().stream().map(item ->
                    "`" + item.id() + "` " + item.name() + " · "
                            + text(lang, !item.enabled() ? "disabled" : item.messageId().isEmpty()
                            || event.getGuild().getGuildChannelById(item.channelId()) == null ? "draft" : "published")).toList());
            case ROLE_PUBLISH, ROLE_REFRESH -> {
                var saved = ops.publish(member, panel, id(event, CHANNEL), key -> text(guildLang.get(), key));
                yield text(lang, "published") + " https://discord.com/channels/"
                        + event.getGuild().getId() + "/" + saved.channelId() + "/" + saved.messageId();
            }
            case ROLE_ENABLE, ROLE_DISABLE -> {
                var saved = ops.toggle(member, panel, ROLE_ENABLE.equals(sub));
                if (!saved.messageId().isEmpty() && saved.enabled()) {
                    ops.publish(member, panel, "", key -> text(guildLang.get(), key));
                }
                yield text(lang, saved.enabled() ? "saved" : "disabled");
            }
            case ROLE_CLONE -> {
                ops.clone(member, panel, value(event, NEW_ID, ""), value(event, NAME, ""));
                yield text(lang, "saved");
            }
            default -> throw new Rejected("invalid");
        };
    }

    private String settings(SelfRoleOps ops, SlashCommandInteractionEvent event, String lang) {
        String json = value(event, CONFIG, "");
        if (json.isBlank()) {
            try {
                String serialized = JSON.writeValueAsString(ops.view(event.getGuild()).settings());
                return serialized.length() <= 1800 ? "```json\n" + serialized + "\n```" : text(lang, "open_dashboard");
            } catch (JsonProcessingException failure) {
                throw new IllegalStateException(failure);
            }
        }
        try {
            Settings settings = JSON.readValue(json, Settings.class);
            require(settings != null, "invalid");
            ops.configure(event.getMember(), old -> settings);
            return text(lang, "saved");
        } catch (JsonProcessingException failure) {
            throw new Rejected("invalid");
        }
    }

    private static Panel editPanel(SlashCommandInteractionEvent event, Panel old) {
        Mode mode = Mode.valueOf(value(event, MODE, old.mode().name()));
        String channel = id(event, CHANNEL);
        int max = number(event, MAX, mode == Mode.SINGLE ? 1 : old.max());
        return new Panel(old.id(), old.version(), value(event, NAME, old.name()), value(event, TITLE, old.title()),
                value(event, DESCRIPTION, old.description()), value(event, COLOR, old.color()), value(event, IMAGE, old.image()),
                value(event, THUMBNAIL, old.thumbnail()), value(event, FOOTER, old.footer()),
                value(event, PLACEHOLDER, old.placeholder()), Layout.valueOf(value(event, LAYOUT, old.layout().name())),
                mode, old.enabled(), number(event, MIN, old.min()), max, channel.isEmpty() ? old.channelId() : channel,
                old.messageId(), old.items());
    }

    private static Panel editItem(SlashCommandInteractionEvent event, Panel panel, String sub) {
        String role = id(event, ROLE);
        var items = new ArrayList<>(panel.items());
        Item existing = items.stream().filter(item -> item.roleId().equals(role)).findFirst().orElse(null);
        if (ROLE_ADD.equals(sub)) require(existing == null, "exists");
        else require(existing != null, "not_found");
        int oldIndex = existing == null ? items.size() : items.indexOf(existing);
        if (existing != null) items.remove(existing);
        if (!ROLE_REMOVE.equals(sub)) {
            Item base = existing == null ? new Item(role, "", Style.SECONDARY, "", true, 0) : existing;
            Item item = new Item(role, value(event, LABEL, base.label()), Style.valueOf(value(event, STYLE, base.style().name())),
                    value(event, EMOJI, base.emoji()), event.getOption(ENABLED, base.enabled(), OptionMapping::getAsBoolean),
                    number(event, CAPACITY, base.capacity()));
            items.add(Math.min(number(event, POSITION, oldIndex + 1) - 1, items.size()), item);
        }
        return panel.configured(panel.id(), panel.name(), panel.enabled(), items);
    }

    private String roleList(SlashCommandInteractionEvent event, Set<String> roles, String lang) {
        return list(lang, roles.stream().sorted().filter(id -> event.getGuild().getRoleById(id) != null)
                .map(id -> "<@&" + id + ">").toList());
    }

    private String list(String lang, List<String> entries) {
        if (entries.isEmpty()) return text(lang, "empty");
        var output = new StringBuilder();
        for (String entry : entries) {
            if (output.length() + entry.length() + 1 > 1800) {
                output.append(text(lang, "truncated"));
                break;
            }
            output.append(entry).append('\n');
        }
        return output.toString();
    }

    private String text(String lang, String key) {
        String fullKey = "self_role." + key;
        String translated = i18n.get().t(lang, fullKey);
        return translated.equals(fullKey) || translated.isBlank() ? i18n.get().t(lang, "self_role.failed") : translated;
    }

    private static String language(DiscordLocale locale, String guildLang) {
        return switch (locale) {
            case CHINESE_TAIWAN -> "zh-TW";
            case CHINESE_CHINA -> "zh-CN";
            case ENGLISH_US, ENGLISH_UK -> "en";
            default -> guildLang;
        };
    }

    private static String value(SlashCommandInteractionEvent e, String key, String fallback) {
        return e.getOption(key, fallback, OptionMapping::getAsString);
    }

    private static int number(SlashCommandInteractionEvent e, String key, int fallback) {
        return e.getOption(key, fallback, OptionMapping::getAsInt);
    }

    private static String id(SlashCommandInteractionEvent event, String key) {
        OptionMapping option = event.getOption(key);
        if (option == null) return "";
        if (CHANNEL.equals(key)) return option.getAsChannel().getId();
        IMentionable entity = option.getAsMentionable();
        return entity.getId();
    }
}

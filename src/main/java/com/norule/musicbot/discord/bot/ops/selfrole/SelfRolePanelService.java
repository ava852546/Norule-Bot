package com.norule.musicbot.discord.bot.ops.selfrole;

import com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;
import com.norule.musicbot.discord.bot.gateway.component.ComponentIds;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.buttons.ButtonStyle;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageEditData;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.norule.musicbot.domain.selfrole.SelfRoleConfig.require;

final class SelfRolePanelService {
    Message publish(Guild guild, Member actor, Panel panel, Function<String, String> text) {
        GuildMessageChannel channel = channel(guild, actor, panel.channelId());
        require(!panel.enabled() || !panel.roleIds().isEmpty(), "empty");
        require(!panel.enabled() || panel.roleIds().size() >= panel.min(), "panel_limit");
        try (var data = render(guild, panel, text)) {
            if (!panel.messageId().isEmpty()) {
                try {
                    Message previous = channel.retrieveMessageById(panel.messageId()).timeout(7, TimeUnit.SECONDS).complete();
                    require(previous.getAuthor().getIdLong() == guild.getJDA().getSelfUser().getIdLong(), "stale");
                    return previous.editMessage(MessageEditData.fromCreateData(data)).timeout(7, TimeUnit.SECONDS).complete();
                } catch (ErrorResponseException failure) {
                    if (failure.getErrorResponse() != ErrorResponse.UNKNOWN_MESSAGE) throw failure;
                }
            }
            return channel.sendMessage(data).timeout(7, TimeUnit.SECONDS).complete();
        }
    }

    void retire(Guild guild, Panel panel) {
        if (panel.messageId().isEmpty()) return;
        var channel = guild.getGuildChannelById(panel.channelId());
        if (!(channel instanceof GuildMessageChannel messages)) return;
        try {
            Message message = messages.retrieveMessageById(panel.messageId()).timeout(5, TimeUnit.SECONDS).complete();
            if (message.getAuthor().getIdLong() == guild.getJDA().getSelfUser().getIdLong()) {
                message.editMessageComponents(List.of()).timeout(5, TimeUnit.SECONDS).complete();
            }
        } catch (RuntimeException failure) {
            // The binding was invalidated first, so any remaining components already reject interactions.
            org.slf4j.LoggerFactory.getLogger(SelfRolePanelService.class).debug(
                    "Self-role panel retirement skipped guild={} panel={} reason={}",
                    guild.getId(), panel.id(), failure.getClass().getSimpleName());
        }
    }

    GuildMessageChannel channel(Guild guild, Member actor, String channelId) {
        var channel = channelId.isEmpty() ? null : guild.getGuildChannelById(channelId);
        require(channel instanceof GuildMessageChannel
                && (channel.getType() == ChannelType.TEXT || channel.getType() == ChannelType.NEWS), "channel");
        var messages = (GuildMessageChannel) channel;
        require(messages.canTalk(actor) && messages.canTalk()
                && guild.getSelfMember().hasPermission(messages, Permission.MESSAGE_EMBED_LINKS, Permission.MESSAGE_HISTORY),
                "channel");
        return messages;
    }

    static void validateEmoji(Item item) {
        if (item.emoji().isBlank()) return;
        try {
            Emoji.fromFormatted(item.emoji());
        } catch (IllegalArgumentException failure) {
            throw new Rejected("invalid");
        }
    }

    net.dv8tion.jda.api.utils.messages.MessageCreateData render(Guild guild, Panel panel,
                                                              Function<String, String> text) {
        var embed = new EmbedBuilder().setTitle(panel.title().isBlank() ? panel.name() : panel.title())
                .setColor(Integer.parseInt(panel.color().substring(1), 16));
        if (!panel.description().isBlank()) embed.setDescription(panel.description());
        if (!panel.image().isBlank()) embed.setImage(panel.image());
        if (!panel.thumbnail().isBlank()) embed.setThumbnail(panel.thumbnail());
        if (!panel.footer().isBlank()) embed.setFooter(panel.footer());
        var message = new MessageCreateBuilder().setEmbeds(embed.build()).setAllowedMentions(List.of());
        if (!panel.enabled()) return message.build();
        String binding = panel.id() + ":" + panel.version();
        var items = panel.items().stream().filter(Item::enabled).toList();
        if (panel.layout() == Layout.BUTTONS) {
            var buttons = items.stream().map(item -> {
                Button button = Button.of(ButtonStyle.valueOf(item.style().name()),
                        ComponentIds.SELF_ROLE_BUTTON_PREFIX + binding + ":" + item.roleId(), label(guild, item));
                return item.emoji().isBlank() ? button : button.withEmoji(Emoji.fromFormatted(item.emoji()));
            }).toList();
            message.setComponents(ActionRow.partitionOf(buttons));
        } else {
            boolean replace = panel.mode() == Mode.SINGLE || panel.mode() == Mode.MULTIPLE;
            int min = replace ? panel.min() : 1;
            int max = Math.min(items.size(), panel.max());
            var menu = StringSelectMenu.create(ComponentIds.SELF_ROLE_SELECT_PREFIX + binding)
                    .setPlaceholder(panel.placeholder().isBlank() ? text.apply("placeholder") : panel.placeholder())
                    .setRequiredRange(min, max);
            for (Item item : items) {
                var option = net.dv8tion.jda.api.components.selections.SelectOption.of(label(guild, item), item.roleId());
                if (!item.emoji().isBlank()) option = option.withEmoji(Emoji.fromFormatted(item.emoji()));
                menu.addOptions(option);
            }
            ActionRow select = ActionRow.of(menu.build());
            if (replace && panel.min() == 0) {
                Button clear = Button.secondary(ComponentIds.SELF_ROLE_CLEAR_PREFIX + binding, text.apply("clear"));
                message.setComponents(select, ActionRow.of(clear));
            } else {
                message.setComponents(select);
            }
        }
        return message.build();
    }

    private static String label(Guild guild, Item item) {
        String name = item.label().isBlank() ? guild.getRoleById(item.roleId()).getName() : item.label();
        int end = Math.min(80, name.length());
        if (end > 0 && Character.isHighSurrogate(name.charAt(end - 1))) end--;
        return name.substring(0, end);
    }
}

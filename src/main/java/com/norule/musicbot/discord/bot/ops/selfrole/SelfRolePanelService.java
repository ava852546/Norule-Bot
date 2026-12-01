package com.norule.musicbot.discord.bot.ops.selfrole;

import com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;
import com.norule.musicbot.discord.bot.gateway.DiscordRateLimitInterceptor;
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
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageEditData;
import net.dv8tion.jda.internal.requests.RestActionImpl;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.norule.musicbot.domain.selfrole.SelfRoleConfig.require;

final class SelfRolePanelService {
    static final String FEATURE = "SELF_ROLE_PANEL";

    Message send(Guild guild, Member actor, Panel panel, Function<String, String> text) {
        GuildMessageChannel channel = channel(guild, actor, panel.channelId());
        try (var data = render(guild, panel, text)) {
            return channel.sendMessage(data).timeout(7, TimeUnit.SECONDS).complete();
        }
    }

    boolean edit(Guild guild, Panel panel, Function<String, String> text) {
        try (var data = render(guild, panel, text)) {
            var channel = guild.getGuildChannelById(panel.channelId());
            if (channel == null) verifyChannel(guild, panel.channelId(), false);
            require(channel instanceof GuildMessageChannel, "channel");
            Message previous = ((GuildMessageChannel) channel).retrieveMessageById(panel.messageId())
                    .timeout(7, TimeUnit.SECONDS).complete();
            require(owned(guild, previous), "stale");
            previous.editMessage(MessageEditData.fromCreateData(data)).timeout(7, TimeUnit.SECONDS).complete();
            return true;
        } catch (ErrorResponseException failure) {
            if (gone(failure)) return false;
            throw failure;
        }
    }

    String delete(Guild guild, String channelId, String messageId) {
        try {
            var channel = guild.getGuildChannelById(channelId);
            String path = messagePath(channelId, messageId);
            if (channel instanceof GuildMessageChannel messages) {
                var message = DiscordRateLimitInterceptor.track(messages.retrieveMessageById(messageId), FEATURE,
                        true, false, "GET", path).timeout(7, TimeUnit.SECONDS).complete();
                require(owned(guild, message), "delete_ownership");
                deleteOwned(message);
            } else {
                verifyChannel(guild, channelId, true);
                // On a cache miss, verify guild and authorship using the same JDA requester.
                var get = new RestActionImpl<DataObject>(guild.getJDA(), Route.Messages.GET_MESSAGE.compile(channelId, messageId),
                        (response, request) -> response.getObject());
                var message = DiscordRateLimitInterceptor.track(get, FEATURE, true, false, "GET", path)
                        .timeout(7, TimeUnit.SECONDS).complete();
                require(messageId.equals(message.getString("id", "")) && channelId.equals(message.getString("channel_id", ""))
                        && guild.getJDA().getSelfUser().getId().equals(message.getObject("author").getString("id", "")),
                        "delete_ownership");
                var remove = new RestActionImpl<Void>(guild.getJDA(), Route.Messages.DELETE_MESSAGE.compile(channelId, messageId));
                DiscordRateLimitInterceptor.track(remove, FEATURE, true, false, "DELETE", path)
                        .timeout(7, TimeUnit.SECONDS).complete();
            }
            return "deleted";
        } catch (ErrorResponseException failure) {
            if (gone(failure)) return failure.getErrorResponse().name();
            throw failure;
        }
    }

    void deleteOwned(Message message) {
        DiscordRateLimitInterceptor.track(message.delete(), FEATURE, true, false, "DELETE",
                messagePath(message.getChannelId(), message.getId())).timeout(7, TimeUnit.SECONDS).complete();
    }

    static boolean owned(Guild guild, Message message) {
        return guild.getJDA().getSelfUser().getIdLong() == message.getAuthor().getIdLong();
    }

    static boolean gone(ErrorResponseException failure) {
        return failure.getErrorResponse() == ErrorResponse.UNKNOWN_MESSAGE || failure.getErrorResponse() == ErrorResponse.UNKNOWN_CHANNEL;
    }

    private static void verifyChannel(Guild guild, String channelId, boolean background) {
        var get = new RestActionImpl<DataObject>(guild.getJDA(), Route.Channels.GET_CHANNEL.compile(channelId),
                (response, request) -> response.getObject());
        var channel = DiscordRateLimitInterceptor.track(get, FEATURE, background, false, "GET", "/channels/" + channelId)
                .timeout(7, TimeUnit.SECONDS).complete();
        int type = channel.getInt("type", -1);
        require(channelId.equals(channel.getString("id", "")) && guild.getId().equals(channel.getString("guild_id", ""))
                && (type == ChannelType.TEXT.getId() || type == ChannelType.NEWS.getId()),
                background ? "delete_ownership" : "channel");
    }

    private static String messagePath(String channelId, String messageId) {
        return "/channels/" + channelId + "/messages/" + messageId;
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
        var items = panel.items().stream().filter(Item::enabled).toList();
        if (!panel.enabled() || items.isEmpty() || items.size() < panel.min()) return message.build();
        String binding = panel.id() + ":" + panel.version();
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

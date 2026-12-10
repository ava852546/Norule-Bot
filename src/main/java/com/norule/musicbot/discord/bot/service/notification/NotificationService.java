package com.norule.musicbot.discord.bot.service.notification;

import com.norule.musicbot.config.*;
import com.norule.musicbot.domain.discord.DiscordEmbedSanitizer;
import com.norule.musicbot.i18n.*;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.guild.member.GuildMemberJoinEvent;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRemoveEvent;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.Permission;

import java.awt.Color;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

public class NotificationService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(NotificationService.class);
    private static final String DEFAULT_MEMBER_JOIN_TEMPLATE = "{user} joined the server. Account created: {createdAt} ({accountAgeDays} days ago). ID: {id}";
    private static final String DEFAULT_MEMBER_LEAVE_TEMPLATE = "{user} left the server. Account created: {createdAt} ({accountAgeDays} days ago). ID: {id}";
    private static final String DEFAULT_VOICE_JOIN_TEMPLATE = "{user} joined voice channel {channel}.";
    private static final String DEFAULT_VOICE_LEAVE_TEMPLATE = "{user} left voice channel {channel}.";
    private static final String DEFAULT_VOICE_MOVE_TEMPLATE = "{user} moved voice channel from {from} to {to}.";

    private final GuildSettingsService guildSettingsService;
    private final I18nService i18n;

    public NotificationService(GuildSettingsService guildSettingsService, I18nService i18n) {
        this.guildSettingsService = guildSettingsService;
        this.i18n = i18n;
    }
    public void onGuildMemberJoin(GuildMemberJoinEvent event) {
        var config = guildSettingsService.getNotifications(event.getGuild().getIdLong());
        if (event.getUser().isBot()) {
            return;
        }
        String lang = guildSettingsService.getLanguage(event.getGuild().getIdLong());
        if (config.isEnabled() && config.isMemberJoinEnabled()) {
            sendMemberMessage(
                    event.getGuild(),
                    formatUserTemplate(resolveMemberTemplate(lang, config.getMemberJoinMessage(), true), event.getUser(), event.getGuild()),
                    config.getMemberJoinColor(),
                    event.getUser(),
                    true
            );
        }
        sendWelcomeMessage(event.getGuild(), event.getUser(), lang);
    }
    public void onGuildMemberRemove(GuildMemberRemoveEvent event) {
        var config = guildSettingsService.getNotifications(event.getGuild().getIdLong());
        User user = event.getUser();
        if (!config.isEnabled() || !config.isMemberLeaveEnabled() || user.isBot()) {
            return;
        }
        String lang = guildSettingsService.getLanguage(event.getGuild().getIdLong());

        sendMemberMessage(
                event.getGuild(),
                formatUserTemplate(resolveMemberTemplate(lang, config.getMemberLeaveMessage(), false), user, event.getGuild()),
                config.getMemberLeaveColor(),
                user,
                false
        );
    }
    public void onGuildVoiceUpdate(GuildVoiceUpdateEvent event) {
        var config = guildSettingsService.getNotifications(event.getGuild().getIdLong());
        if (!config.isEnabled() || !config.isVoiceLogEnabled() || event.getEntity().getUser().isBot()) {
            return;
        }
        String lang = guildSettingsService.getLanguage(event.getGuild().getIdLong());
        String userText = mentionWithId(event.getEntity().getAsMention(), event.getEntity().getId());
        String fromId = event.getChannelLeft() == null ? null : event.getChannelLeft().getId();
        String toId = event.getChannelJoined() == null ? null : event.getChannelJoined().getId();
        String fromText = event.getChannelLeft() == null
                ? null
                : event.getChannelLeft().getAsMention();
        String toText = event.getChannelJoined() == null
                ? null
                : event.getChannelJoined().getAsMention();
        if (event.getChannelLeft() == null && event.getChannelJoined() != null) {
            String message = formatVoiceTemplate(
                    resolveVoiceTemplate(lang, config.getVoiceJoinMessage(), "join"),
                    userText,
                    null,
                    toText,
                    null,
                    toId
            );
            sendVoiceMessage(event.getGuild(), lang, i18n.t(lang, "notifications.embed.voice_join_title"), message, config.getVoiceJoinColor());
        } else if (event.getChannelLeft() != null && event.getChannelJoined() == null) {
            String message = formatVoiceTemplate(
                    resolveVoiceTemplate(lang, config.getVoiceLeaveMessage(), "leave"),
                    userText,
                    fromText,
                    null,
                    fromId,
                    null
            );
            sendVoiceMessage(event.getGuild(), lang, i18n.t(lang, "notifications.embed.voice_leave_title"), message, config.getVoiceLeaveColor());
        } else if (event.getChannelLeft() != null && event.getChannelJoined() != null) {
            String message = formatVoiceTemplate(
                    resolveVoiceTemplate(lang, config.getVoiceMoveMessage(), "move"),
                    userText,
                    fromText,
                    toText,
                    fromId,
                    toId
            );
            sendVoiceMessage(event.getGuild(), lang, i18n.t(lang, "notifications.embed.voice_move_title"), message, config.getVoiceMoveColor());
        }
    }

    private void sendMemberMessage(Guild guild, String message, int color, User user, boolean joinEvent) {
        var config = guildSettingsService.getNotifications(guild.getIdLong());
        Long channelId = resolveMemberChannelId(config.getMemberJoinChannelId(), config.getMemberLeaveChannelId(), config.getMemberChannelId(), joinEvent);
        if (channelId == null) {
            channelId = guildSettingsService.getMessageLogs(guild.getIdLong()).getChannelId();
        }
        if (channelId == null || message == null || message.isBlank()) {
            return;
        }

        String lang = guildSettingsService.getLanguage(guild.getIdLong());
        Instant createdAt = user.getTimeCreated().toInstant();
        Instant now = Instant.now();

        TextChannel channel = guild.getTextChannelById(channelId);
        if (channel != null) {
            String title = joinEvent
                    ? (config.getMemberJoinTitle() == null || config.getMemberJoinTitle().isBlank()
                        ? i18n.t(lang, "notifications.embed.member_join_title")
                        : formatUserTemplate(config.getMemberJoinTitle(), user, guild))
                    : i18n.t(lang, "notifications.embed.member_leave_title");
            EmbedBuilder eb = new EmbedBuilder()
                    .setColor(new Color(color & 0xFFFFFF))
                    .setTitle(DiscordEmbedSanitizer.sanitizeTitle(title))
                    .setDescription(DiscordEmbedSanitizer.sanitizeDescription(message))
                    .addField(
                            DiscordEmbedSanitizer.sanitizeFieldName(i18n.t(lang, "notifications.embed.user_field")),
                            DiscordEmbedSanitizer.sanitizeFieldValue(user.getAsMention() + " (`" + user.getAsTag() + "`)"),
                            false
                    )
                    .addField("ID", DiscordEmbedSanitizer.sanitizeFieldValue(user.getId()), true)
                    .addField(
                            DiscordEmbedSanitizer.sanitizeFieldName(i18n.t(lang, "notifications.embed.account_created_field")),
                            DiscordEmbedSanitizer.sanitizeFieldValue(discordCreatedAt(createdAt)),
                            true
                    )
                    .addField(DiscordEmbedSanitizer.sanitizeFieldName(i18n.t(lang, joinEvent
                                    ? "notifications.embed.join_notify_time_field"
                                    : "notifications.embed.leave_notify_time_field")),
                            DiscordEmbedSanitizer.sanitizeFieldValue(discordTimestamp(now)),
                            false
                    );
            if (joinEvent) {
                String thumbnailUrl = sanitizeExternalUrl(config.getMemberJoinThumbnailUrl());
                String imageUrl = sanitizeExternalUrl(config.getMemberJoinImageUrl());
                eb.setThumbnail(thumbnailUrl != null ? thumbnailUrl : user.getEffectiveAvatarUrl());
                if (imageUrl != null) {
                    eb.setImage(imageUrl);
                }
            } else {
                eb.setThumbnail(user.getEffectiveAvatarUrl());
            }
            channel.sendMessageEmbeds(eb.build()).queue();
        }
    }

    private void sendWelcomeMessage(Guild guild, User user, String lang) {
        var welcome = guildSettingsService.getWelcome(guild.getIdLong());
        if (welcome == null || !welcome.isEnabled() || welcome.getChannelId() == null) {
            return;
        }
        TextChannel channel = guild.getTextChannelById(welcome.getChannelId());
        if (channel == null) {
            return;
        }
        if (!guild.getSelfMember().hasPermission(channel,
                Permission.VIEW_CHANNEL,
                Permission.MESSAGE_SEND,
                Permission.MESSAGE_EMBED_LINKS)) {
            return;
        }
        String title = formatUserTemplate(resolveWelcomeTitle(welcome.getTitle(), lang), user, guild);
        String message = formatUserTemplate(resolveWelcomeMessage(welcome.getMessage(), lang), user, guild);
        if (message.isBlank()) {
            return;
        }
        String thumbnailUrl = sanitizeExternalUrl(welcome.getThumbnailUrl());
        String imageUrl = sanitizeExternalUrl(welcome.getImageUrl());
        EmbedBuilder eb = buildWelcomeEmbed(guild, user, title, message, thumbnailUrl, imageUrl);
        channel.sendMessageEmbeds(eb.build()).queue(
                null,
                error -> {
                    LOG.warn("[NoRule] Failed to send welcome embed in guild {}", guild.getId(), error);
                    EmbedBuilder fallback = buildWelcomeEmbed(guild, user, title, message, null, null);
                    channel.sendMessageEmbeds(fallback.build()).queue(
                            null,
                            retryError -> LOG.error("[NoRule] Welcome fallback send failed in guild {}", guild.getId(), retryError)
                    );
                }
        );
    }

    private EmbedBuilder buildWelcomeEmbed(Guild guild, User user, String title, String message, String thumbnailUrl, String imageUrl) {
        EmbedBuilder eb = new EmbedBuilder()
                .setColor(new Color(0x2ECC71))
                .setTitle(DiscordEmbedSanitizer.sanitizeTitle(title))
                .setDescription(DiscordEmbedSanitizer.sanitizeDescription(message))
                .setTimestamp(Instant.now())
                .setFooter(DiscordEmbedSanitizer.sanitizeFooter(guild.getName()), guild.getIconUrl());
        eb.setThumbnail(thumbnailUrl != null ? thumbnailUrl : user.getEffectiveAvatarUrl());
        if (imageUrl != null) {
            eb.setImage(imageUrl);
        }
        return eb;
    }

    private Long resolveMemberChannelId(Long memberJoinChannelId, Long memberLeaveChannelId, Long memberChannelId, boolean joinEvent) {
        if (joinEvent && memberJoinChannelId != null) {
            return memberJoinChannelId;
        }
        if (!joinEvent && memberLeaveChannelId != null) {
            return memberLeaveChannelId;
        }
        return memberChannelId;
    }

    private void sendVoiceMessage(
            Guild guild,
            String lang,
            String title,
            String message,
            int color
    ) {
        var config = guildSettingsService.getNotifications(guild.getIdLong());
        Long channelId = config.getVoiceChannelId();
        if (channelId == null) {
            channelId = guildSettingsService.getMessageLogs(guild.getIdLong()).getChannelId();
        }
        if (channelId == null || message == null || message.isBlank()) {
            return;
        }

        TextChannel channel = guild.getTextChannelById(channelId);
        if (channel == null) {
            return;
        }
        if (!guild.getSelfMember().hasPermission(channel,
                Permission.VIEW_CHANNEL,
                Permission.MESSAGE_SEND,
                Permission.MESSAGE_EMBED_LINKS)) {
            return;
        }
        EmbedBuilder eb = new EmbedBuilder()
                .setColor(new Color(color & 0xFFFFFF))
                .setTitle(DiscordEmbedSanitizer.sanitizeTitle(
                        title == null || title.isBlank()
                                ? i18n.t(lang, "notifications.embed.voice_move_title")
                                : title
                ))
                .setDescription(DiscordEmbedSanitizer.sanitizeDescription(message));
        channel.sendMessageEmbeds(eb.build()).queue();
    }

    private String formatUserTemplate(String template, User user, Guild guild) {
        Instant createdAt = user.getTimeCreated().toInstant();
        long accountAgeDays = ChronoUnit.DAYS.between(createdAt, Instant.now());
        return template
                .replace("{user}", user.getAsMention())
                .replace("{\u7528\u6236}", user.getAsMention())
                .replace("{username}", user.getName())
                .replace("{\u7528\u6236\u540d\u7a31}", user.getName())
                .replace("{guild}", guild.getName())
                .replace("{\u4f3a\u670d\u5668}", guild.getName())
                .replace("{\u516c\u6703}", guild.getName())
                .replace("{id}", user.getId())
                .replace("{tag}", user.getAsTag())
                .replace("{isBot}", String.valueOf(user.isBot()))
                .replace("{createdAt}", discordCreatedAt(createdAt))
                .replace("{accountAgeDays}", String.valueOf(Math.max(0L, accountAgeDays)));
    }

    private String resolveWelcomeTitle(String title, String lang) {
        if (title == null || title.isBlank()) {
            return i18n.t(lang, "welcome.default_title");
        }
        return title;
    }

    private String resolveWelcomeMessage(String message, String lang) {
        if (message == null || message.isBlank()) {
            return i18n.t(lang, "welcome.default_message");
        }
        return message;
    }

    private String sanitizeExternalUrl(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isBlank()) {
            return null;
        }
        return text.startsWith("http://") || text.startsWith("https://") ? text : null;
    }

    private String formatVoiceTemplate(String template,
                                       String userMention,
                                       String fromChannel,
                                       String toChannel,
                                       String fromChannelId,
                                       String toChannelId) {
        String result = template.replace("{user}", userMention);
        result = result.replace("{channel}", toChannel != null ? toChannel : fromChannel != null ? fromChannel : "");
        result = result.replace("{channelID}", toChannelId != null ? toChannelId : fromChannelId != null ? fromChannelId : "");
        result = result.replace("{from}", fromChannel != null ? fromChannel : "");
        result = result.replace("{fromID}", fromChannelId != null ? fromChannelId : "");
        result = result.replace("{to}", toChannel != null ? toChannel : "");
        result = result.replace("{toID}", toChannelId != null ? toChannelId : "");
        return result;
    }

    private String mentionWithId(String mention, String id) {
        if (mention == null || mention.isBlank()) {
            return id == null ? "" : "ID: " + id;
        }
        if (id == null || id.isBlank()) {
            return mention;
        }
        return mention + " (ID: " + id + ")";
    }

    private String resolveVoiceTemplate(String lang, String template, String type) {
        if (!isZhTw(lang)) {
            return template;
        }
        return switch (type) {
            case "join" -> template.equals(DEFAULT_VOICE_JOIN_TEMPLATE)
                    ? i18n.t(lang, "notifications.template.default.voice_join")
                    : template;
            case "leave" -> template.equals(DEFAULT_VOICE_LEAVE_TEMPLATE)
                    ? i18n.t(lang, "notifications.template.default.voice_leave")
                    : template;
            case "move" -> template.equals(DEFAULT_VOICE_MOVE_TEMPLATE)
                    ? i18n.t(lang, "notifications.template.default.voice_move")
                    : template;
            default -> template;
        };
    }

    private String resolveMemberTemplate(String lang, String template, boolean join) {
        if (!isZhTw(lang)) {
            return template;
        }
        if (join) {
            if (template.equals(DEFAULT_MEMBER_JOIN_TEMPLATE)) {
                return i18n.t(lang, "notifications.template.default.member_join");
            }
            return template;
        }
        if (template.equals(DEFAULT_MEMBER_LEAVE_TEMPLATE)) {
            return i18n.t(lang, "notifications.template.default.member_leave");
        }
        return template;
    }

    private boolean isZhTw(String lang) {
        return lang != null && lang.equalsIgnoreCase("zh-TW");
    }

    private String discordTimestamp(Instant instant) {
        return "<t:" + instant.getEpochSecond() + ">";
    }

    private String discordCreatedAt(Instant instant) {
        long sec = instant.getEpochSecond();
        return "<t:" + sec + ":S> (<t:" + sec + ":R>)";
    }
}










package com.norule.musicbot.discord.bot.service.leveling;

import com.norule.musicbot.discord.bot.gateway.DiscordRateLimitInterceptor;
import com.norule.musicbot.domain.leveling.LevelFormula;
import com.norule.musicbot.domain.leveling.LevelRepository.NoticeReason;
import com.norule.musicbot.domain.leveling.LevelSettings.Notification;
import com.norule.musicbot.i18n.I18nService;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.api.utils.MarkdownSanitizer;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import net.dv8tion.jda.internal.requests.RestActionImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class DiscordLevelNotification {
    private static final Logger LOGGER = LoggerFactory.getLogger(DiscordLevelNotification.class);
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-z_]+)}");

    private DiscordLevelNotification() {}

    public static MessageCreateData sample(Notification notice, Member member, LevelFormula formula,
                                           I18nService i18n, String lang) {
        int level = Math.min(3, formula.maximumLevel());
        long xp = formula.threshold(level);
        if (level < formula.maximumLevel()) xp += (formula.threshold(level + 1) - xp) / 3;
        return render(notice, member, level - 1, level, xp, 3, formula,
                localized(i18n, lang, "notification_sample_role", "Sample reward"), i18n, lang, true);
    }

    static MessageCreateData render(Notification notice, Member member, int oldLevel, int newLevel, long xp, long rank,
                                    LevelFormula formula, String rewards, I18nService i18n, String lang, boolean sample) {
        boolean embed = notice.embed();
        String displayName = MarkdownSanitizer.escape(member.getEffectiveName());
        String visibleRewards = notice.showRewards() ? rewards : "";
        Map<String, String> values = Map.of("user", displayName,
                "username", MarkdownSanitizer.escape(member.getUser().getName()), "old_level", Integer.toString(oldLevel),
                "level", Integer.toString(newLevel), "xp", Long.toString(xp), "rank", rank > 0 ? Long.toString(rank) : "—",
                "server", MarkdownSanitizer.escape(member.getGuild().getName()), "role", visibleRewards);
        String title = expand(notice.title(), values).strip();
        String body = expand(notice.template().isBlank() ? localized(i18n, lang, "notification",
                "{user} reached Lv. {level}.") : notice.template(), values).strip();
        List<NoticeField> fields = new ArrayList<>();
        if (notice.showXp()) fields.add(new NoticeField(localized(i18n, lang, "notification_xp", "Total XP"), values.get("xp")));
        if (notice.showRank()) fields.add(new NoticeField(localized(i18n, lang, "notification_rank", "Server rank"),
                rank > 0 ? "#" + rank : "—"));
        if (notice.showProgress() && formula.levelFor(xp) < formula.maximumLevel()) {
            fields.add(new NoticeField(localized(i18n, lang, "notification_progress", "Next level"), progress(formula, xp)));
        }
        if (!visibleRewards.isBlank()) {
            fields.add(new NoticeField(localized(i18n, lang, "notification_reward", "Role rewards"), visibleRewards));
        }
        String content = sample ? localized(i18n, lang, "notification_test", "Test notification") : "";
        var message = new MessageCreateBuilder().setAllowedMentions(List.of());
        if (notice.mention()) {
            message.mentionUsers(member.getId());
            // Keep the ping within the content limit and independent of the template or embed.
            content = lines(content, member.getAsMention());
        }
        if (embed) {
            var card = new EmbedBuilder().setTitle(truncate(title.isEmpty()
                            ? localized(i18n, lang, "level_up", "Level up") : title, 256))
                    .setDescription(truncate(body, 4_000)).setColor(notice.color());
            if (notice.showAvatar()) card.setThumbnail(member.getEffectiveAvatarUrl());
            if (!notice.image().isEmpty()) card.setImage(notice.image());
            fields.forEach(field -> card.addField(field.name(), truncate(field.value(), 1_024), false));
            message.setEmbeds(card.build()).setContent(content);
        } else {
            // Reserve space for optional details even when a custom template expands beyond Discord's limit.
            String details = String.join("\n", fields.stream()
                    .map(field -> field.name() + " · " + truncate(field.value(), 300)).toList());
            String header = lines(content, truncate(title, 256));
            int available = 2_000 - header.length() - details.length() - 2;
            String text = lines(lines(header, truncate(body, available)), details);
            if (text.isBlank()) {
                text = expand(localized(i18n, lang, "notification", "{user} reached Lv. {level}."), values);
            }
            message.setContent(text);
        }
        return message.build();
    }

    public static GuildMessageChannel guildChannel(Guild guild, long channelId) {
        if (channelId <= 0) throw new DeliveryFailure(NoticeReason.CHANNEL_MISSING);
        var found = guild.getGuildChannelById(channelId);
        if (found == null) found = guild.getThreadChannelById(channelId);
        if (found == null) throw new DeliveryFailure(NoticeReason.CHANNEL_MISSING);
        if (!(found instanceof GuildMessageChannel channel)) throw new DeliveryFailure(NoticeReason.UNSUPPORTED_CHANNEL);
        return channel;
    }

    public static void checkChannel(GuildMessageChannel channel, boolean embed) {
        // JDA applies the relevant view/send permissions for the concrete channel type.
        if (!channel.canTalk() || (channel instanceof ThreadChannel thread && (thread.isArchived() || thread.isLocked()))) {
            throw new DeliveryFailure(NoticeReason.CANNOT_SEND);
        }
        if (embed && !channel.getGuild().getSelfMember().hasPermission(channel, Permission.MESSAGE_EMBED_LINKS)) {
            throw new DeliveryFailure(NoticeReason.MISSING_EMBED_PERMISSION);
        }
    }

    static void verifyChannelExists(Guild guild, long channelId) {
        // A cache miss can also mean a thread is archived or the bot lost access.
        String id = Long.toUnsignedString(channelId);
        var get = new RestActionImpl<Void>(guild.getJDA(), Route.Channels.GET_CHANNEL.compile(id));
        DiscordRateLimitInterceptor.track(get, "LEVEL_NOTIFICATION_CHANNEL_VERIFY", true, false, "GET", "/channels/" + id)
                .timeout(5, TimeUnit.SECONDS).complete();
    }

    public static CompletableFuture<Message> send(Guild guild, Notification notice, long target,
                                                   MessageCreateData message, String eventId, BooleanSupplier current) {
        return send(guildChannel(guild, target), notice, message, eventId, current);
    }

    static CompletableFuture<Message> send(GuildMessageChannel channel, Notification notice,
                                           MessageCreateData message, String eventId, BooleanSupplier current) {
        checkChannel(channel, notice.embed());
        String nonce = UUID.nameUUIDFromBytes(eventId.getBytes(StandardCharsets.UTF_8))
                .toString().replace("-", "").substring(0, 24);
        return channel.sendMessage(message).setNonce(nonce).setCheck(current).timeout(5, TimeUnit.SECONDS).submit();
    }

    public static void deleteLater(Message message, Notification notice, String eventId) {
        if (notice.deleteAfterSeconds() == 0) return;
        try {
            message.delete().queueAfter(notice.deleteAfterSeconds(), TimeUnit.SECONDS,
                    ignored -> {}, failure -> {
                        if (!(failure instanceof ErrorResponseException discord
                                && discord.getErrorResponse() == ErrorResponse.UNKNOWN_MESSAGE)) {
                            logDeleteFailure(message, eventId, failure);
                        }
                    });
        } catch (RuntimeException failure) {
            logDeleteFailure(message, eventId, failure);
        }
    }

    private static void logDeleteFailure(Message message, String eventId, Throwable failure) {
        LOGGER.warn("LEVEL_NOTIFICATION_DELETE_FAILED channelId={} messageId={} eventId={} reason={}",
                message.getChannel().getIdLong(), message.getIdLong(), eventId, failureReason(failure));
    }

    public static NoticeReason failureReason(Throwable failure) {
        failure = unwrap(failure);
        if (failure instanceof DeliveryFailure delivery) return delivery.reason();
        if (failure instanceof InsufficientPermissionException permission) {
            return permission.getPermission() == Permission.MESSAGE_EMBED_LINKS
                    ? NoticeReason.MISSING_EMBED_PERMISSION : NoticeReason.DISCORD_PERMISSION;
        }
        if (failure instanceof TimeoutException) return NoticeReason.TIMEOUT;
        if (failure instanceof ErrorResponseException discord) {
            return switch (discord.getErrorResponse()) {
                case UNKNOWN_CHANNEL -> NoticeReason.CHANNEL_MISSING;
                case UNKNOWN_MEMBER, UNKNOWN_USER -> NoticeReason.MEMBER_MISSING;
                case MISSING_PERMISSIONS, MISSING_ACCESS -> NoticeReason.DISCORD_PERMISSION;
                default -> NoticeReason.DISCORD_ERROR;
            };
        }
        return NoticeReason.DISCORD_ERROR;
    }

    static boolean isUnknownChannel(Throwable failure) {
        return unwrap(failure) instanceof ErrorResponseException discord
                && discord.getErrorResponse() == ErrorResponse.UNKNOWN_CHANNEL;
    }

    private static Throwable unwrap(Throwable failure) {
        while (failure instanceof CompletionException || failure instanceof ExecutionException) {
            failure = failure.getCause();
        }
        return failure;
    }

    private static String expand(String template, Map<String, String> values) {
        return PLACEHOLDER.matcher(template).replaceAll(match ->
                Matcher.quoteReplacement(values.getOrDefault(match.group(1), match.group())));
    }

    private static String localized(I18nService i18n, String lang, String key, String fallback) {
        String fullKey = "leveling." + key;
        String value = i18n.t(lang, fullKey);
        return fullKey.equals(value) ? fallback : value;
    }

    private static String progress(LevelFormula formula, long xp) {
        int level = formula.levelFor(xp);
        long start = formula.threshold(level);
        long range = formula.threshold(level + 1) - start;
        int percent = (int) ((xp - start) * 100 / range);
        return "█".repeat(percent / 10) + "░".repeat(10 - percent / 10) + " " + percent + "%";
    }

    private static String lines(String first, String second) {
        if (first.isBlank()) return second;
        if (second.isBlank()) return first;
        return first + "\n" + second;
    }

    private static String truncate(String value, int limit) {
        if (value.length() <= limit) return value;
        return value.substring(0, Character.isHighSurrogate(value.charAt(limit - 1)) ? limit - 1 : limit);
    }

    private record NoticeField(String name, String value) {}

    public static final class DeliveryFailure extends RuntimeException {
        private final NoticeReason reason;

        public DeliveryFailure(NoticeReason reason) {
            super(reason.name());
            this.reason = reason;
        }

        public NoticeReason reason() { return reason; }
    }
}

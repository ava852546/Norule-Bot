package com.norule.musicbot.discord.bot.service.logs;

import com.norule.musicbot.discord.bot.service.cache.*;

import com.norule.musicbot.config.GuildSettingsService;
import com.norule.musicbot.domain.discord.DiscordEmbedSanitizer;
import com.norule.musicbot.i18n.I18nService;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.message.MessageDeleteEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.message.MessageUpdateEvent;

import java.awt.Color;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MessageLogService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(MessageLogService.class);
    private static final long CACHE_RETENTION_MILLIS = Duration.ofDays(7).toMillis();
    private static final int EMBED_FIELD_LIMIT = DiscordEmbedSanitizer.FIELD_VALUE_MAX_LENGTH;
    private static final String EMPTY_TEXT = "(empty)";

    private final GuildSettingsService settingsService;
    private final I18nService i18n;
    private final MessageLogCacheRepository cacheRepository;
    private final ThreadPoolExecutor events = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4_096), Thread.ofPlatform().daemon().name("message-log-events").factory());
    private final AtomicLong nextRejectionLog = new AtomicLong();
    private long nextPrune;
    private long nextFailureLog;

    public MessageLogService(GuildSettingsService settingsService, I18nService i18n, MessageLogCacheRepository cacheRepository) {
        this.settingsService = settingsService;
        this.i18n = i18n;
        this.cacheRepository = cacheRepository;
        pruneExpired(System.currentTimeMillis());
    }

    public void onMessageReceived(MessageReceivedEvent event) {
        if (!event.isFromGuild() || event.getAuthor().isBot()) {
            return;
        }
        long guildId = event.getGuild().getIdLong();
        var entry = snapshot(event.getMessage(), event.getMember());
        dispatch(() -> cacheMessage(guildId, entry));
    }

    private void cacheMessage(long guildId, MessageLogCacheEntry entry) {
        var cfg = settingsService.getMessageLogs(guildId);
        pruneExpired(entry.getCachedAtMillis());
        if (shouldIgnoreMessage(
                cfg.getIgnoredChannelIds(),
                cfg.getIgnoredMemberIds(),
                cfg.getIgnoredRoleIds(),
                cfg.getIgnoredPrefixes(),
                entry.getChannelId(),
                entry.getAuthorId(),
                entry.getAuthorRoleIds(),
                entry.getContent())) {
            removeCacheEntry(entry.getMessageId());
            return;
        }
        upsertCacheEntry(entry);
    }

    public void onMessageUpdate(MessageUpdateEvent event) {
        if (!event.isFromGuild() || event.getAuthor().isBot()) {
            return;
        }
        JDA jda = event.getJDA();
        long guildId = event.getGuild().getIdLong();
        var entry = snapshot(event.getMessage(), event.getMember());
        dispatch(() -> logEdit(jda, guildId, entry));
    }

    private void logEdit(JDA jda, long guildId, MessageLogCacheEntry entry) {
        String lang = settingsService.getLanguage(guildId);
        var cfg = settingsService.getMessageLogs(guildId);
        if (!cfg.isEnabled()) {
            return;
        }

        pruneExpired(entry.getCachedAtMillis());
        MessageLogCacheEntry old = findCacheEntry(entry.getMessageId());
        String afterRawContent = entry.getContent();
        String afterRawAttachments = entry.getAttachments();
        if (shouldIgnoreMessage(
                cfg.getIgnoredChannelIds(),
                cfg.getIgnoredMemberIds(),
                cfg.getIgnoredRoleIds(),
                cfg.getIgnoredPrefixes(),
                entry.getChannelId(),
                entry.getAuthorId(),
                entry.getAuthorRoleIds(),
                afterRawContent)) {
            removeCacheEntry(entry.getMessageId());
            return;
        }

        upsertCacheEntry(entry);

        if (old == null) {
            return;
        }

        if (sameMeaningfulContent(old.getContent(), afterRawContent)
                && sameMeaningfulContent(old.getAttachments(), afterRawAttachments)) {
            return;
        }

        String before = formatRawForEmbed(old.getContent());
        String beforeAttachments = trimForField(old.getAttachments());
        String after = formatRawForEmbed(afterRawContent);
        String afterAttachments = trimForField(afterRawAttachments);

        sendLog(jda.getGuildById(guildId), resolveMessageLogChannelId(cfg.getMessageLogChannelId(), cfg.getChannelId()), new EmbedBuilder()
                .setColor(new Color(241, 196, 15))
                .setTitle(i18n.t(lang, "message_logs.edit.title"))
                .addField(i18n.t(lang, "message_logs.edit.user"), "<@" + entry.getAuthorId() + "> (`" + entry.getAuthorTag() + "`)", false)
                .addField(i18n.t(lang, "message_logs.edit.channel"), "<#" + Long.toUnsignedString(entry.getChannelId()) + ">", true)
                .addField(i18n.t(lang, "message_logs.edit.message_id"), Long.toUnsignedString(entry.getMessageId()), true)
                .addField(i18n.t(lang, "message_logs.edit.before"), before, false)
                .addField(i18n.t(lang, "message_logs.edit.before_attachments"), beforeAttachments, false)
                .addField(i18n.t(lang, "message_logs.edit.after"), after, false)
                .addField(i18n.t(lang, "message_logs.edit.after_attachments"), afterAttachments, false)
                .setTimestamp(Instant.now())
        );
    }

    public void onMessageDelete(MessageDeleteEvent event) {
        if (!event.isFromGuild()) {
            return;
        }
        JDA jda = event.getJDA();
        long guildId = event.getGuild().getIdLong();
        long messageId = event.getMessageIdLong();
        dispatch(() -> logDeletion(jda, guildId, messageId));
    }

    private void logDeletion(JDA jda, long guildId, long messageId) {
        String lang = settingsService.getLanguage(guildId);
        var cfg = settingsService.getMessageLogs(guildId);
        if (!cfg.isEnabled()) {
            return;
        }

        MessageLogCacheEntry old = removeCacheEntry(messageId);
        if (old == null) {
            return;
        }
        if (old.isAuthorIsBot() || jda.getSelfUser().getId().equals(old.getAuthorId())) {
            return;
        }
        if (shouldIgnoreMessage(
                cfg.getIgnoredChannelIds(),
                cfg.getIgnoredMemberIds(),
                cfg.getIgnoredRoleIds(),
                cfg.getIgnoredPrefixes(),
                old.getChannelId(),
                old.getAuthorId(),
                old.getAuthorRoleIds(),
                old.getContent())) {
            return;
        }
        String author = "<@" + old.getAuthorId() + "> (`" + old.getAuthorTag() + "`, `" + old.getAuthorId() + "`)";
        String content = formatRawForEmbed(old.getContent());
        String attachments = trimForField(old.getAttachments());
        long channelId = old.getChannelId();

        sendLog(jda.getGuildById(guildId), resolveMessageLogChannelId(cfg.getMessageLogChannelId(), cfg.getChannelId()), new EmbedBuilder()
                .setColor(new Color(231, 76, 60))
                .setTitle(i18n.t(lang, "message_logs.delete.title"))
                .addField(i18n.t(lang, "message_logs.delete.author"), author, false)
                .addField(i18n.t(lang, "message_logs.delete.channel"), "<#" + channelId + ">", true)
                .addField(i18n.t(lang, "message_logs.delete.message_id"), Long.toUnsignedString(messageId), true)
                .addField(i18n.t(lang, "message_logs.delete.content"), content, false)
                .addField(i18n.t(lang, "message_logs.delete.attachments"), attachments, false)
                .setTimestamp(Instant.now())
        );
    }

    private void pruneExpired(long nowMillis) {
        if (nowMillis < nextPrune) {
            return;
        }
        nextPrune = nowMillis + TimeUnit.MINUTES.toMillis(1);
        long cutoff = nowMillis - CACHE_RETENTION_MILLIS;
        try {
            cacheRepository.pruneExpired(cutoff);
        } catch (RuntimeException failure) {
            logStorageFailure("prune", failure);
        }
    }

    private void upsertCacheEntry(MessageLogCacheEntry entry) {
        try {
            cacheRepository.upsert(entry);
        } catch (RuntimeException failure) {
            logStorageFailure("upsert", failure);
        }
    }

    private MessageLogCacheEntry findCacheEntry(long messageId) {
        try {
            return cacheRepository.find(messageId);
        } catch (RuntimeException failure) {
            logStorageFailure("find", failure);
            return null;
        }
    }

    private MessageLogCacheEntry removeCacheEntry(long messageId) {
        try {
            return cacheRepository.remove(messageId);
        } catch (RuntimeException failure) {
            logStorageFailure("remove", failure);
            return null;
        }
    }

    private MessageLogCacheEntry snapshot(Message message, Member member) {
        return new MessageLogCacheEntry(message.getIdLong(), message.getChannel().getIdLong(),
                message.getAuthor().getAsTag(), message.getAuthor().getId(), message.getAuthor().isBot(),
                List.copyOf(resolveRoleIds(member)), message.getContentRaw(), formatAttachments(message), System.currentTimeMillis());
    }

    private void dispatch(Runnable task) {
        try {
            events.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException failure) {
                    logStorageFailure("event", failure);
                }
            });
        } catch (RejectedExecutionException rejected) {
            long now = System.currentTimeMillis();
            long next = nextRejectionLog.get();
            if (!events.isShutdown() && now >= next
                    && nextRejectionLog.compareAndSet(next, now + TimeUnit.MINUTES.toMillis(1))) {
                LOG.warn("event=MESSAGE_LOG_QUEUE_FULL queueDepth={}", events.getQueue().size());
            }
        }
    }

    private void logStorageFailure(String operation, RuntimeException failure) {
        long now = System.currentTimeMillis();
        if (now >= nextFailureLog) {
            nextFailureLog = now + TimeUnit.MINUTES.toMillis(1);
            LOG.warn("event=MESSAGE_LOG_STORAGE_FAILED operation={} rootCause={}", operation, failure.getClass().getSimpleName());
        }
    }

    @Override
    public void close() {
        events.shutdown();
        try {
            if (!events.awaitTermination(3, TimeUnit.SECONDS)) {
                LOG.warn("event=MESSAGE_LOG_SHUTDOWN_TIMEOUT inMemoryPending={}", events.shutdownNow().size());
            }
        } catch (InterruptedException interrupted) {
            events.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private String formatAttachments(Message message) {
        if (message.getAttachments().isEmpty()) {
            return "(none)";
        }
        StringBuilder sb = new StringBuilder();
        int max = Math.min(5, message.getAttachments().size());
        for (int i = 0; i < max; i++) {
            Message.Attachment attachment = message.getAttachments().get(i);
            String type = attachment.getContentType();
            if (type == null || type.isBlank()) {
                type = fileExtension(attachment.getFileName());
            }
            if (type == null || type.isBlank()) {
                type = "unknown";
            }
            long kb = Math.max(1L, attachment.getSize() / 1024L);
            sb.append(i + 1)
                    .append(". ")
                    .append(attachment.getFileName())
                    .append(" (")
                    .append(type)
                    .append(", ")
                    .append(kb)
                    .append(" KB)")
                    .append('\n')
                    .append("   ")
                    .append(attachment.getUrl())
                    .append('\n');
        }
        if (message.getAttachments().size() > max) {
            sb.append("...");
        }
        return sb.toString().trim();
    }

    private String fileExtension(String fileName) {
        if (fileName == null) {
            return "";
        }
        int idx = fileName.lastIndexOf('.');
        if (idx < 0 || idx == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(idx + 1).toLowerCase();
    }

    private String formatRawForEmbed(String text) {
        String safe = text == null ? "" : text.replace("```", "'''");
        if (safe.isBlank()) {
            safe = EMPTY_TEXT;
        }
        String prefix = "```text\n";
        String suffix = "\n```";
        int maxRawLength = EMBED_FIELD_LIMIT - prefix.length() - suffix.length();
        if (safe.length() > maxRawLength) {
            safe = DiscordEmbedSanitizer.truncate(safe, maxRawLength);
        }
        return prefix + safe + suffix;
    }

    private void sendLog(Guild guild, Long channelId, EmbedBuilder eb) {
        if (guild == null || channelId == null) {
            return;
        }
        TextChannel channel = guild.getTextChannelById(channelId);
        if (channel != null) {
            channel.sendMessageEmbeds(eb.build()).queue();
        }
    }

    private boolean shouldIgnoreMessage(List<Long> ignoredChannelIds,
                                        List<Long> ignoredMemberIds,
                                        List<Long> ignoredRoleIds,
                                        List<String> ignoredPrefixes,
                                        long channelId,
                                        String authorId,
                                        List<Long> authorRoleIds,
                                        String content) {
        if (ignoredChannelIds.contains(channelId)) {
            return true;
        }
        Long authorIdLong = parseLong(authorId);
        if (authorIdLong != null && ignoredMemberIds.contains(authorIdLong)) {
            return true;
        }
        if (authorRoleIds != null && !authorRoleIds.isEmpty()) {
            for (Long roleId : authorRoleIds) {
                if (roleId != null && ignoredRoleIds.contains(roleId)) {
                    return true;
                }
            }
        }
        String raw = content == null ? "" : content;
        for (String prefix : ignoredPrefixes) {
            if (prefix != null && !prefix.isBlank() && raw.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private List<Long> resolveRoleIds(Member member) {
        if (member == null || member.getRoles().isEmpty()) {
            return List.of();
        }
        return member.getRoles().stream()
                .map(role -> role == null ? null : role.getIdLong())
                .filter(roleId -> roleId != null && roleId > 0L)
                .distinct()
                .toList();
    }

    private Long parseLong(String value) {
        try {
            return value == null ? null : Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private String trimForField(String text) {
        if (text == null || text.isBlank()) {
            return EMPTY_TEXT;
        }
        if (text.length() > EMBED_FIELD_LIMIT) {
            return DiscordEmbedSanitizer.truncate(text, EMBED_FIELD_LIMIT);
        }
        return text;
    }

    private boolean sameMeaningfulContent(String left, String right) {
        String a = left == null ? "" : left.trim();
        String b = right == null ? "" : right.trim();
        return a.equals(b);
    }

    private Long resolveMessageLogChannelId(Long messageLogChannelId, Long fallbackChannelId) {
        Long channelId = messageLogChannelId;
        if (channelId != null) {
            return channelId;
        }
        return fallbackChannelId;
    }
}

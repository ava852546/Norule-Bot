package com.norule.musicbot.discord.bot.service.honeypot;

import com.norule.musicbot.i18n.I18nService;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository.Notice;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

public final class WebHoneypotDiscord {
    private final JDA jda;
    private final Supplier<I18nService> i18n;
    private final Supplier<String> language;
    private volatile Owner owner = new Owner("", 0);

    private record Owner(String id, long until) { }

    public WebHoneypotDiscord(JDA jda, Supplier<I18nService> i18n, Supplier<String> language) {
        this.jda = jda;
        this.i18n = i18n;
        this.language = language;
    }

    public boolean isOwner(String id) {
        Owner current = owner;
        return current.until() > Instant.now().getEpochSecond() && current.id().equals(id);
    }

    public boolean ready(String channel) {
        return !channel.isEmpty() && jda.getChannelById(MessageChannel.class, channel) != null;
    }

    public void refreshOwner() {
        jda.retrieveApplicationInfo().timeout(8, TimeUnit.SECONDS).queue(info -> {
            String id = info.getTeam() != null ? info.getTeam().getOwnerId()
                    : info.getOwner() == null ? "" : info.getOwner().getId();
            owner = new Owner(id, Instant.now().plusSeconds(900).getEpochSecond());
        }, failure -> {
            // The last Discord-confirmed owner is usable only until its short lease expires.
        });
    }

    public CompletableFuture<?> send(String channelId, Notice notice, String mode) {
        MessageChannel channel = channelId.isEmpty() ? null : jda.getChannelById(MessageChannel.class, channelId);
        if (channel == null) return CompletableFuture.failedFuture(new IllegalStateException("CHANNEL_UNAVAILABLE"));
        String kind = text("event_" + notice.kind(), notice.kind());
        EmbedBuilder message = new EmbedBuilder()
                .setTitle(text("title", "Norule Bot security alert"))
                .addField(text("result", "Result"), kind, false);
        if (!notice.ip().isEmpty()) message.addField(text("ip", "Source IP"), notice.ip(), true);
        if (!notice.rule().isEmpty()) {
            message.addField(text("rule", "Rule"), text("rule_" + notice.rule(), notice.rule()), true);
        }
        if (!notice.path().isEmpty()) message.addField(text("path", "Path"), notice.path(), false);
        if (notice.score() > 0) message.addField(text("score", "Risk score"), String.valueOf(notice.score()), true);
        if (!notice.scope().isEmpty()) {
            if ("mode-changed".equals(notice.kind()) || "error".equals(notice.kind())) {
                message.addField(text("detail", "Details"), text("detail_" + notice.scope(), notice.scope()), false);
            } else {
                message.addField(text("scope", "Dashboard scope"), notice.scope(), false);
            }
        }
        if (notice.expires() > 0) message.addField(text("expires", "Expires"), "<t:" + notice.expires() + ":F>", true);
        message.addField(text("mode", "Effective mode"), text("detail_" + mode, mode), true);
        return channel.sendMessageEmbeds(message.build()).setAllowedMentions(List.of())
                .timeout(10, TimeUnit.SECONDS).submit();
    }

    private String text(String key, String fallback) {
        String fullKey = "web_honeypot." + key;
        I18nService current = i18n.get();
        String value = current == null ? fullKey : current.t(language.get(), fullKey, Map.of());
        return fullKey.equals(value) ? fallback : value;
    }
}

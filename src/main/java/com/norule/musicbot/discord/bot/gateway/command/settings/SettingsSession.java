package com.norule.musicbot.discord.bot.gateway.command.settings;

import com.norule.musicbot.config.GuildSettingsService.GuildSettings;

import java.time.Instant;

final class SettingsSession {
    enum Admission { ACCEPTED, EXPIRED, WRONG_ACTOR, STALE, BUSY, DUPLICATE }

    record Screen(int revision, SettingsPage page, int index, SettingsForm form, String confirmation,
                  GuildSettings version) {}

    record ModalTicket(int number, SettingsForm form, GuildSettings version) {}

    final String token;
    final long guildId;
    final long userId;
    final Instant createdAt;
    final Instant expiresAt;
    long messageId;
    long lastInteraction;
    Screen screen = new Screen(0, SettingsPage.OVERVIEW, 0, null, null, null);
    ModalTicket modal;
    int nextModal;
    boolean busy;

    SettingsSession(String token, long guildId, long userId, Instant now) {
        this.token = token;
        this.guildId = guildId;
        this.userId = userId;
        this.createdAt = now;
        this.expiresAt = now.plusSeconds(600);
    }

    boolean expired(Instant now) {
        return !now.isBefore(expiresAt);
    }

    synchronized Admission claim(Instant now, long guildId, long userId, long messageId,
                                 String revision, long interactionId, boolean acknowledged) {
        if (expired(now)) return Admission.EXPIRED;
        if (this.guildId != guildId || this.userId != userId) return Admission.WRONG_ACTOR;
        if (acknowledged || lastInteraction == interactionId) return Admission.DUPLICATE;
        if (messageId == 0 || this.messageId != messageId || !revision.equals(Integer.toString(screen.revision()))) {
            return Admission.STALE;
        }
        if (busy) return Admission.BUSY;
        busy = true;
        lastInteraction = interactionId;
        return Admission.ACCEPTED;
    }
}

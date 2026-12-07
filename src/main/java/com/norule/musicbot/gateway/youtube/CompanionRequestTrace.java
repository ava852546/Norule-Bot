package com.norule.musicbot.gateway.youtube;

import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Request;

record CompanionRequestTrace(long guildId, String requestId, String batchId, String source, Request observation) {
    CompanionRequestTrace(long guildId, String requestId, String batchId, String source) {
        this(guildId, requestId, batchId, source, null);
    }
    static final ThreadLocal<CompanionRequestTrace> CURRENT = new ThreadLocal<>();
    static CompanionRequestTrace current(long guildId) {
        var trace = CURRENT.get();
        return trace == null ? new CompanionRequestTrace(guildId, java.util.UUID.randomUUID().toString(), "-", "UNKNOWN") : trace;
    }
}

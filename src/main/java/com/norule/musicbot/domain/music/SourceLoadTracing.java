package com.norule.musicbot.domain.music;

/** Carries request identity through LavaPlayer's asynchronous metadata loader. */
public interface SourceLoadTracing {
    String traceLoad(String identifier, long guildId, String requestId, String source);

    default String traceLoad(String identifier, long guildId, String requestId, String source,
                             MusicPlaybackMetrics.Request observation) {
        return traceLoad(identifier, guildId, requestId, source);
    }
    default boolean sourceAvailable() { return true; }

    void cancelGuildLoads(long guildId);
    void closeLoads();
}

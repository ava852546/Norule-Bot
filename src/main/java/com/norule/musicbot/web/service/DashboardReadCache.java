package com.norule.musicbot.web.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

public final class DashboardReadCache {
    private static final Logger LOGGER = LoggerFactory.getLogger(DashboardReadCache.class);
    private static final int CAPACITY = 256;
    private final Map<Key<?>, Entry> entries = new LinkedHashMap<>(32, 0.75f, true);
    private final Map<String, Counters> totals = new LinkedHashMap<>();
    private final Set<Long> writingGuilds = new HashSet<>();

    public record Key<T>(long guildId, String apiType, Object query) {}

    private static final class Entry {
        private final CompletableFuture<Object> result = new CompletableFuture<>();
        private long expires = Long.MAX_VALUE;
    }

    private static final class Counters {
        private long hits;
        private long misses;
        private long coalesced;
    }

    public <T> T read(Key<T> key, int ttlSeconds, Supplier<T> loader) {
        return read(key, ignored -> ttlSeconds, loader);
    }

    @SuppressWarnings("unchecked")
    public <T> T read(Key<T> key, ToIntFunction<T> ttl, Supplier<T> loader) {
        Entry entry;
        boolean leader;
        synchronized (this) {
            long now = System.nanoTime();
            boolean cacheable = !writingGuilds.contains(key.guildId()) || "authorization".equals(key.apiType());
            entry = cacheable ? entries.get(key) : null;
            if (entry != null && entry.expires <= now) {
                entries.remove(key);
                entry = null;
            }
            Counters counters = totals.computeIfAbsent(key.apiType(), ignored -> new Counters());
            leader = entry == null;
            if (leader) {
                counters.misses++;
                if (cacheable && entries.size() >= CAPACITY) {
                    var victim = entries.entrySet().stream()
                            .filter(item -> item.getValue().result.isDone()).findFirst();
                    victim.ifPresent(item -> entries.remove(item.getKey()));
                }
                entry = new Entry();
                if (cacheable && entries.size() < CAPACITY) entries.put(key, entry);
            } else if (entry.result.isDone()) {
                counters.hits++;
            } else {
                counters.coalesced++;
            }
        }
        if (!leader) {
            try {
                return (T) entry.result.join();
            } catch (CompletionException error) {
                if (error.getCause() instanceof RuntimeException cause) throw cause;
                if (error.getCause() instanceof Error cause) throw cause;
                throw error;
            }
        }
        try {
            T value = loader.get();
            int ttlSeconds = value == null ? 0 : ttl.applyAsInt(value);
            synchronized (this) {
                entry.expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(ttlSeconds);
                if (ttlSeconds == 0 || value == null) entries.remove(key, entry);
                entry.result.complete(value);
            }
            return value;
        } catch (RuntimeException | Error error) {
            synchronized (this) {
                entries.remove(key, entry);
                entry.result.completeExceptionally(error);
            }
            throw error;
        }
    }

    public synchronized void beginGuildWrite(long guildId) {
        writingGuilds.add(guildId);
        invalidateGuild(guildId);
    }

    public synchronized void invalidateGuild(long guildId) {
        entries.keySet().removeIf(key -> key.guildId() == guildId && !"authorization".equals(key.apiType()));
    }

    public synchronized void endGuildWrite(long guildId) {
        writingGuilds.remove(guildId);
    }

    public synchronized void cleanupAndReport() {
        long now = System.nanoTime();
        entries.values().removeIf(entry -> entry.expires <= now);
        totals.forEach((type, count) -> LOGGER.debug(
                "apiType={} DASHBOARD_CACHE_HIT={} DASHBOARD_CACHE_MISS={} DASHBOARD_REQUEST_COALESCED={}",
                type, count.hits, count.misses, count.coalesced));
        totals.clear();
    }
}

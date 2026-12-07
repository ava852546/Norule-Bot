package com.norule.musicbot.gateway.bilibili;

import com.norule.musicbot.config.domain.MusicConfig;
import com.norule.musicbot.domain.music.bilibili.BilibiliCircuitBreaker;
import com.norule.musicbot.domain.music.bilibili.BilibiliFailureCategory;
import com.norule.musicbot.domain.music.bilibili.BilibiliFailureStage;
import com.norule.musicbot.domain.music.bilibili.BilibiliRequestException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/** Shared by all DASH tracks in one source. The metadata/API breaker remains independent. */
final class BilibiliCdnRequests {
    private static final Logger LOGGER = LoggerFactory.getLogger(BilibiliCdnRequests.class);
    private static final int MAX_CONNECTION_ATTEMPTS_IN_FLIGHT = 4;
    private final BilibiliCircuitBreaker breaker;
    private final Clock clock;
    private long generation;
    private long retryAt;
    private int active;
    private int consecutiveFailures;

    BilibiliCdnRequests(MusicConfig.Bilibili.CircuitBreaker config, Clock clock) {
        this.clock = clock;
        breaker = new BilibiliCircuitBreaker(config.isEnabled(), config.getFailureThreshold(),
                Duration.ofSeconds(config.getWindowSeconds()), Duration.ofSeconds(config.getCooldownSeconds()), clock);
    }

    synchronized void update(MusicConfig.Bilibili.CircuitBreaker config) {
        breaker.updateConfig(config.isEnabled(), config.getFailureThreshold(),
                Duration.ofSeconds(config.getWindowSeconds()), Duration.ofSeconds(config.getCooldownSeconds()));
        if (!config.isEnabled()) {
            generation++;
            consecutiveFailures = 0;
        }
    }

    synchronized Attempt acquire(String videoId, String correlationId) {
        checkAvailable(videoId, correlationId);
        if (!breaker.tryAcquirePermission()) throw rejected(videoId, correlationId, "CDN_PROBE_IN_FLIGHT");
        active++;
        return new Attempt(generation, breaker.state(), correlationId);
    }

    synchronized void checkAvailable(String videoId, String correlationId) {
        if (retryDelay() > 0) throw rejected(videoId, correlationId, "CDN_RETRY_AFTER");
        if (breaker.state() == BilibiliCircuitBreaker.State.OPEN) throw rejected(videoId, correlationId, "CDN_CIRCUIT_OPEN");
        if (active >= MAX_CONNECTION_ATTEMPTS_IN_FLIGHT) throw rejected(videoId, correlationId, "CDN_CAPACITY");
    }

    private BilibiliRequestException rejected(String videoId, String correlationId, String reason) {
        var state = breaker.state();
        long delay = retryDelay();
        log(state, state, breaker.lastFailureStatus(), reason, delay, correlationId);
        return new BilibiliRequestException(BilibiliFailureCategory.BILIBILI_CDN_UNAVAILABLE,
                BilibiliFailureStage.CDN, breaker.lastFailureStatus(),
                "Bilibili CDN temporarily unavailable", false, videoId, null);
    }

    synchronized boolean mayRetry(Attempt attempt) {
        return attempt.generation() == generation && retryDelay() == 0;
    }

    synchronized void finish(Attempt attempt, boolean success, int status, boolean systemic, long retryAfterMs) {
        active--;
        if (retryAfterMs > 0) {
            long now = clock.millis();
            retryAt = Math.max(retryAt, now + Math.min(Long.MAX_VALUE - now, retryAfterMs));
        }
        if (attempt.generation() != generation) return;
        var previous = attempt.state();
        var transition = BilibiliCircuitBreaker.Transition.NONE;
        if (success) {
            consecutiveFailures = 0;
            transition = breaker.recordSuccess();
        } else if (systemic) {
            consecutiveFailures++;
            transition = breaker.recordFailure(status);
        } else if (previous == BilibiliCircuitBreaker.State.HALF_OPEN) {
            breaker.releaseHalfOpenProbe();
        }
        if (transition != BilibiliCircuitBreaker.Transition.NONE) generation++;
        if (systemic || status >= 400 || transition != BilibiliCircuitBreaker.Transition.NONE) {
            String category = success ? "RECOVERED" : status == 403 ? "VIDEO_ACCESS_DENIED"
                    : status == 429 ? "RATE_LIMITED" : systemic ? "CDN_TRANSIENT" : "CDN_RESPONSE";
            log(previous, breaker.state(), status, category, retryAfterMs, attempt.correlationId());
        }
    }

    synchronized long retryDelay() {
        return Math.max(0L, retryAt - clock.millis());
    }

    synchronized BilibiliCircuitBreaker.State state() {
        return breaker.state();
    }

    static long backoffMillis(int retry) {
        long base = 250L << retry;
        return base + ThreadLocalRandom.current().nextLong(base / 2 + 1);
    }

    private void log(BilibiliCircuitBreaker.State previous, BilibiliCircuitBreaker.State current,
                     int status, String category, long retryAfterMs, String correlationId) {
        LOGGER.debug("[Bilibili] source=bilibili failureStage=CDN httpStatus={} failureCategory={} breakerScope=CDN "
                        + "previousState={} currentState={} consecutiveFailures={} retryAfterMs={} correlationId={}",
                status, category, previous, current, consecutiveFailures, retryAfterMs, correlationId);
        if (previous != current) {
            LOGGER.info("[Bilibili] source=bilibili failureStage=CDN httpStatus={} failureCategory={} breakerScope=CDN "
                            + "previousState={} currentState={} consecutiveFailures={} retryAfterMs={} correlationId={}",
                    status, category, previous, current, consecutiveFailures, retryAfterMs, correlationId);
        }
    }

    record Attempt(long generation, BilibiliCircuitBreaker.State state, String correlationId) {}
}

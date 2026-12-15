package com.norule.musicbot.gateway.youtube;

import com.norule.musicbot.config.domain.MusicConfig;
import com.norule.musicbot.domain.music.*;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import dev.lavalink.youtube.cipher.CipherManager;
import dev.lavalink.youtube.track.format.StreamFormat;
import org.apache.http.entity.ContentType;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PolicyCipherManagerTest {
    @Test
    void streamClientsAreFilteredPerScopeAndReloadWithoutMutatingMetadataClients() {
        var policy = new CipherPolicy(false);
        var scripted = new dev.lavalink.youtube.clients.WebWithThumbnail();
        var direct = new dev.lavalink.youtube.clients.WebWithThumbnail() {
            @Override public boolean requirePlayerScript() { return false; }
        };
        var source = new BackendYoutubeAudioSourceManager(YouTubePlaybackTrackFactory.youtubeSource(), scripted, direct);
        source.setCipherManager(new PolicyCipherManager(policy, () -> { throw new AssertionError("Cipher must remain disabled"); }));
        try {
            assertEquals(2, source.getClients().length);
            try (var scope = PolicyCipherManager.streamScope()) {
                assertEquals(1, source.getClients().length);
                assertSame(direct, ((ObservedYoutubeClient) source.getClients()[0]).delegate);
                policy.update(true);
                assertEquals(2, source.getClients().length);
                policy.update(false);
                assertEquals(1, source.getClients().length);
            }
            assertEquals(2, source.getClients().length);
        } finally { source.shutdown(); }
    }

    @Test
    void incompatibleSourceFailsBeforeClientOrNetworkWork() {
        var source = new BackendYoutubeAudioSourceManager(YouTubePlaybackTrackFactory.youtubeSource(),
                new dev.lavalink.youtube.clients.WebWithThumbnail());
        source.setCipherManager(new PolicyCipherManager(new CipherPolicy(false), () -> { throw new AssertionError("delegate"); }));
        try (var scope = PolicyCipherManager.streamScope()) {
            assertThrows(CipherDisabledException.class, source::getClients);
        } finally { source.shutdown(); }
    }
    @Test
    void sourcePreflightUsesCapabilityPreservesOtherClientsAndLogsMetadataDenialOnce() {
        AtomicInteger deniedCalls = new AtomicInteger(), alternativeCalls = new AtomicInteger();
        var policy = new CipherPolicy(false);
        var denied = new dev.lavalink.youtube.clients.WebWithThumbnail() {
            @Override public com.sedmelluq.discord.lavaplayer.track.AudioItem loadVideo(
                    dev.lavalink.youtube.YoutubeAudioSourceManager source, HttpInterface http, String id) {
                deniedCalls.incrementAndGet();
                throw new AssertionError("Preflight must run before the client does any I/O");
            }
        };
        var alternative = new dev.lavalink.youtube.clients.WebWithThumbnail() {
            // Deliberately the SAME client name: routing must use capability, not name.
            @Override public boolean requirePlayerScript() { return false; }
            @Override public com.sedmelluq.discord.lavaplayer.track.AudioItem loadVideo(
                    dev.lavalink.youtube.YoutubeAudioSourceManager source, HttpInterface http, String id) {
                alternativeCalls.incrementAndGet();
                throw new IllegalStateException("This video requires login");
            }
        };
        var source = new BackendYoutubeAudioSourceManager(YouTubePlaybackTrackFactory.youtubeSource(), denied, denied, alternative);
        source.setCipherManager(new PolicyCipherManager(policy, () -> { throw new AssertionError("delegate"); }));
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(PolicyCipherManager.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var failure = assertThrows(RuntimeException.class, () -> source.loadItem(null,
                    new com.sedmelluq.discord.lavaplayer.track.AudioReference("https://www.youtube.com/watch?v=xfuIlmywvXI", null)));
            var report = new YoutubeFailureClassifier().classify(failure);
            assertEquals(3, report.clientFailures().size());
            assertEquals(0, deniedCalls.get());
            assertEquals(1, alternativeCalls.get());
            assertEquals(YoutubeFailureCategory.LOGIN_REQUIRED, report.clientFailures().get(2).category());
            assertEquals(1, appender.list.size());
            assertTrue(appender.list.getFirst().getFormattedMessage().contains("stage=METADATA_DISCOVERY"));
            assertThrows(CipherDisabledException.class, () -> source.getCipherManager().getCachedPlayerScript(null));
            assertTrue(appender.list.getLast().getFormattedMessage().contains("stage=STREAM_EXTRACTION"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            source.shutdown();
        }
    }

    @Test
    void disabledNeverConstructsOrCallsDelegateAndAllowsPlainUrl() throws Exception {
        AtomicInteger constructed = new AtomicInteger();
        var guard = new PolicyCipherManager(new CipherPolicy(false), () -> {
            constructed.incrementAndGet();
            throw new AssertionError("Must remain lazy");
        });
        assertEquals(URI.create("https://fixture.googlevideo.com/audio"), guard.resolveFormatUrl(null, null, format(null, null)));
        assertThrows(CipherDisabledException.class, () -> guard.resolveFormatUrl(null, null, format("signature", null)));
        assertThrows(CipherDisabledException.class, () -> guard.resolveFormatUrl(null, null, format(null, "n")));
        assertThrows(CipherDisabledException.class, () -> guard.getCachedPlayerScript(null));
        assertThrows(CipherDisabledException.class, () -> guard.getPlayerScript(null));
        assertThrows(CipherDisabledException.class, () -> guard.getTimestamp(null, null));
        assertEquals(0, constructed.get());
    }

    @Test
    void enabledDelegatesAndReloadDisabledBlocksExistingDelegate() throws Exception {
        AtomicInteger constructed = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        CipherPolicy policy = new CipherPolicy(true);
        var guard = new PolicyCipherManager(policy, () -> {
            constructed.incrementAndGet();
            return new CipherManager() {
                public URI resolveFormatUrl(HttpInterface http, String script, StreamFormat format) {
                    calls.incrementAndGet();
                    return format.getUrl();
                }
                public CachedPlayerScript getCachedPlayerScript(HttpInterface http) { calls.incrementAndGet(); return null; }
                public String getTimestamp(HttpInterface http, String script) { calls.incrementAndGet(); return "123"; }
            };
        });
        guard.resolveFormatUrl(null, null, format("signature", "n"));
        assertEquals("123", guard.getTimestamp(null, null));
        policy.update(false);
        assertThrows(CipherDisabledException.class, () -> guard.resolveFormatUrl(null, null, format("signature", "n")));
        assertThrows(CipherDisabledException.class, () -> guard.getTimestamp(null, null));
        assertEquals(1, constructed.get());
        assertEquals(2, calls.get());
        var failure = new YoutubeFailureClassifier().classify(new CipherDisabledException());
        assertEquals("CIPHER_REQUIRED_BUT_DISABLED", failure.errorKey());
        assertFalse(failure.allowsPlaybackRecovery(MusicConfig.Youtube.AuthMode.NONE));
    }

    @Test
    void productionSourceInstallsGuardAndNoRemoteCipherWhileDisabled() {
        var source = YouTubePlaybackRuntimeFactory.createSource(
                new MusicConfig.Cipher(false, "http://127.0.0.1:1", "", "test"), new CipherPolicy(false),
                MusicConfig.Youtube.AuthMode.NONE, YouTubePlaybackTrackFactory.youtubeSource());
        try {
            assertInstanceOf(PolicyCipherManager.class, source.getCipherManager());
            assertNull(source.getRemoteCipherManager());
            assertThrows(CipherDisabledException.class, () -> source.getCipherManager().getTimestamp(null, null));
        } finally {
            source.shutdown();
        }
    }

    @Test
    void concurrentScriptFailureIsBoundedAndNextProbeRecovers() throws Exception {
        var calls = new AtomicInteger();
        var now = new java.util.concurrent.atomic.AtomicLong();
        var clock = new java.time.Clock() {
            @Override public java.time.Instant instant() { return java.time.Instant.ofEpochMilli(now.get()); }
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
        };
        var guard = new PolicyCipherManager(new CipherPolicy(true), () -> new CipherManager() {
            public URI resolveFormatUrl(HttpInterface http, String script, StreamFormat format) { return format.getUrl(); }
            public CachedPlayerScript getCachedPlayerScript(HttpInterface http) {
                if (calls.incrementAndGet() == 1) throw new IllegalStateException("player script unavailable");
                return new CachedPlayerScript("/s/player/new/base.js", "123") {};
            }
            public String getTimestamp(HttpInterface http, String script) throws java.io.IOException {
                if ("limited".equals(script)) throw new org.apache.http.client.HttpResponseException(429, "limited");
                if ("timeout".equals(script)) throw new java.net.SocketTimeoutException();
                if ("offline".equals(script)) throw new java.net.ConnectException();
                return "";
            }
        }, null, null, clock);
        var classifier = new YoutubeFailureClassifier();
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var attempts = java.util.stream.IntStream.range(0, 32).mapToObj(i -> workers.submit(() ->
                    classifier.classify(assertThrows(RuntimeException.class,
                            () -> guard.getCachedPlayerScript(null))).category())).toList();
            for (var attempt : attempts) assertEquals(YoutubeFailureCategory.CIPHER_PLAYER_SCRIPT_FAILED, attempt.get());
        }
        assertEquals(1, calls.get());
        assertFalse(guard.scriptAvailable());
        assertEquals(format(null, null).getUrl(), guard.resolveFormatUrl(null, null, format(null, null)));
        now.set(60_000);
        assertEquals("123", guard.getPlayerScript(null).signatureTimestamp);
        assertTrue(guard.scriptAvailable());
        assertEquals(2, calls.get());
        var limited = classifier.classify(assertThrows(java.io.IOException.class,
                () -> guard.getTimestamp(null, "limited")));
        assertEquals(YoutubeFailureCategory.HTTP_RATE_LIMITED, limited.category());
        assertEquals(429, limited.httpStatus());
        var cached = classifier.classify(assertThrows(RuntimeException.class,
                () -> guard.getTimestamp(null, "limited")));
        assertEquals(YoutubeFailureCategory.SOURCE_COOLDOWN, cached.category());
        assertNull(cached.httpStatus());
        assertEquals(YoutubeFailureCategory.CIPHER_TIMEOUT, classifier.classify(assertThrows(java.io.IOException.class,
                () -> guard.getTimestamp(null, "timeout"))).category());
        assertEquals(YoutubeFailureCategory.CIPHER_UNAVAILABLE, classifier.classify(assertThrows(java.io.IOException.class,
                () -> guard.getTimestamp(null, "offline"))).category());
        assertEquals(YoutubeFailureCategory.CIPHER_INVALID_RESPONSE, classifier.classify(assertThrows(RuntimeException.class,
                () -> guard.getTimestamp(null, "other"))).category());
    }

    private static StreamFormat format(String signature, String n) {
        return new StreamFormat(ContentType.parse("audio/webm; codecs=opus"), 251, 1000, 1000, 2,
                "https://fixture.googlevideo.com/audio", n, signature, "sig", true, false);
    }
}

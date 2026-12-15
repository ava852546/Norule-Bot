package com.norule.musicbot.gateway.youtube;

import com.norule.musicbot.domain.music.CipherPolicy;
import com.norule.musicbot.domain.music.YouTubePlaybackBackend;
import com.norule.musicbot.domain.music.YouTubePlaybackException;
import com.norule.musicbot.domain.music.YoutubeFailureCategory;
import com.norule.musicbot.domain.music.YoutubeFailureClassifier;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import dev.lavalink.youtube.cipher.CipherManager;
import dev.lavalink.youtube.track.format.StreamFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.Supplier;

/** Lazy boundary guard: disabled mode never constructs or invokes a real cipher delegate. */
final class PolicyCipherManager implements CipherManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(PolicyCipherManager.class);
    private final CipherPolicy policy;
    private final Supplier<CipherManager> factory;
    private final CipherDiagnosticTrace diagnostic;
    private final MusicPlaybackMetrics metrics;
    private CipherManager delegate;
    private final java.time.Clock clock;
    private record Block(long until, YoutubeFailureCategory category, Integer status) { }
    // Keep only negative results here. youtube-source owns the script version and expiry.
    private final java.util.LinkedHashMap<String, Block> blocked = new java.util.LinkedHashMap<>();
    private volatile Block discoveryFailure;
    private static final String DISCOVERY = "player";
    private static final ThreadLocal<Scope> CURRENT_SCOPE = new ThreadLocal<>();

    static Scope metadataScope() {
        return scope("METADATA_DISCOVERY");
    }

    static Scope streamScope() {
        return scope("STREAM_EXTRACTION");
    }

    static boolean isStreamScope() {
        Scope current = CURRENT_SCOPE.get();
        return current != null && "STREAM_EXTRACTION".equals(current.stage);
    }

    boolean isAllowed() {
        return policy.isAllowed();
    }

    private static Scope scope(String stage) {
        Scope scope = new Scope(CURRENT_SCOPE.get(), stage);
        CURRENT_SCOPE.set(scope);
        return scope;
    }

    static final class Scope implements AutoCloseable {
        private final Scope previous;
        private final String stage;
        private boolean blocked;

        private Scope(Scope previous, String stage) {
            this.previous = previous;
            this.stage = stage;
        }

        @Override
        public void close() {
            if (previous == null) CURRENT_SCOPE.remove();
            else CURRENT_SCOPE.set(previous);
        }
    }

    PolicyCipherManager(CipherPolicy policy, Supplier<CipherManager> factory) {
        this(policy, factory, null);
    }

    PolicyCipherManager(CipherPolicy policy, Supplier<CipherManager> factory, CipherDiagnosticTrace diagnostic) {
        this(policy, factory, diagnostic, null);
    }

    PolicyCipherManager(CipherPolicy policy, Supplier<CipherManager> factory, CipherDiagnosticTrace diagnostic,
                        MusicPlaybackMetrics metrics) {
        this(policy, factory, diagnostic, metrics, java.time.Clock.systemUTC());
    }

    PolicyCipherManager(CipherPolicy policy, Supplier<CipherManager> factory, CipherDiagnosticTrace diagnostic,
                        MusicPlaybackMetrics metrics, java.time.Clock clock) {
        this.clock = clock;
        this.policy = Objects.requireNonNull(policy);
        this.factory = Objects.requireNonNull(factory);
        this.diagnostic = diagnostic;
        this.metrics = metrics;
    }

    void requirePlayerScriptAllowed() {
        Scope scope = CURRENT_SCOPE.get();
        if (!policy.isAllowed() && (scope == null || !scope.blocked)) {
            LOGGER.warn("[NoRule] Cipher request blocked: reason=CIPHER_DISABLED backend=YOUTUBE_SOURCE "
                    + "stage={} cipherAllowed=false cipherAttempted=false cipherBlocked=true",
                    scope == null ? "STREAM_EXTRACTION" : scope.stage);
            if (scope != null) scope.blocked = true;
        }
        policy.requireAllowed();
    }

    boolean scriptAvailable() {
        Block failure = discoveryFailure;
        return policy.isAllowed() && (failure == null || failure.until() <= clock.millis());
    }

    private void check(String key) {
        Block failure = blocked.get(key);
        if (failure == null) return;
        if (failure.until() > clock.millis()) {
            if (failure.category() == YoutubeFailureCategory.HTTP_RATE_LIMITED)
                throw classified(new Block(failure.until(), YoutubeFailureCategory.SOURCE_COOLDOWN, null), null);
            throw classified(failure, null);
        }
        blocked.remove(key);
    }

    private IllegalStateException classified(Block failure, Throwable cause) {
        return new IllegalStateException(new YouTubePlaybackException(failure.category(),
                "YouTube cipher " + failure.category(), failure.status(), cause, YouTubePlaybackBackend.YOUTUBE_SOURCE));
    }

    private IllegalStateException failed(String key, Throwable error, YoutubeFailureCategory fallback) {
        var report = new YoutubeFailureClassifier().classify(error);
        var category = switch (report.category()) {
            case HTTP_RATE_LIMITED -> YoutubeFailureCategory.HTTP_RATE_LIMITED;
            case NETWORK_TIMEOUT -> YoutubeFailureCategory.CIPHER_TIMEOUT;
            case SIGNATURE_FAILURE, CIPHER_FAILURE -> YoutubeFailureCategory.CIPHER_SCRIPT_PARSE_FAILED;
            default -> fallback;
        };
        int depth = 0;
        for (Throwable cause = error; cause != null && depth++ < 32; cause = cause.getCause()) {
            if (cause instanceof java.net.ConnectException || cause instanceof java.net.UnknownHostException) {
                category = YoutubeFailureCategory.CIPHER_UNAVAILABLE;
                break;
            }
            if (cause instanceof com.fasterxml.jackson.core.JsonProcessingException
                    || cause instanceof IllegalArgumentException || cause.getMessage() != null
                    && (cause.getMessage().contains("did not return a resolved URL")
                    || cause.getMessage().contains("empty successful response"))) {
                category = YoutubeFailureCategory.CIPHER_INVALID_RESPONSE;
                break;
            }
        }
        var failure = new Block(clock.millis() + 60_000, category, report.httpStatus());
        if (blocked.size() >= 32) blocked.pollFirstEntry();
        blocked.put(key, failure);
        if (DISCOVERY.equals(key)) discoveryFailure = failure;
        observeCipher(category.name());
        return classified(failure, error);
    }

    private CipherManager delegate() {
        requirePlayerScriptAllowed();
        if (delegate == null) {
            delegate = factory.get();
        }
        return delegate;
    }

    @Override
    public URI resolveFormatUrl(HttpInterface http, String script, StreamFormat format) throws IOException {
        synchronized (policy) {
            format = withUrlNParameter(format);
            // A direct URL without signature/n transformation needs no cipher work.
            if (empty(format.getSignature()) && empty(format.getNParameter())) {
                if (diagnostic != null) diagnostic.notRequired();
                return format.getUrl();
            }
            CipherManager active = delegate();
            String key = "resolve:" + script;
            check(key);
            if (diagnostic != null) diagnostic.resolving(format);
            try {
                URI result = active.resolveFormatUrl(http, script, format);
                if (result == null || result.getHost() == null) throw new IllegalArgumentException("Invalid cipher URL");
                if (diagnostic != null) diagnostic.resolved(format, result);
                observeCipher(null);
                return result;
            } catch (IOException | RuntimeException failure) {
                if (diagnostic != null) diagnostic.resolveFailed();
                var classified = failed(key, failure, YoutubeFailureCategory.CIPHER_FAILURE);
                if (failure instanceof IOException) throw new IOException(classified.getCause());
                throw classified;
            }
        }
    }

    private void observeCipher(String category) {
        if (metrics != null) metrics.observe(MusicPlaybackMetrics.Backend.EJS_CIPHER,
                MusicPlaybackMetrics.Stage.CIPHER, category, 0);
    }

    @Override
    public CachedPlayerScript getCachedPlayerScript(HttpInterface http) {
        synchronized (policy) {
            CipherManager active = delegate();
            check(DISCOVERY);
            if (diagnostic != null) diagnostic.scriptRequested();
            try {
                CachedPlayerScript result = active.getCachedPlayerScript(http);
                if (result == null || empty(result.url) || empty(result.signatureTimestamp))
                    throw new IllegalArgumentException("Invalid player script metadata");
                if (diagnostic != null) diagnostic.scriptMetadata(result);
                discoveryFailure = null;
                observeCipher(null);
                return result;
            } catch (RuntimeException failure) {
                if (diagnostic != null) diagnostic.scriptFailed();
                throw failed(DISCOVERY, failure, YoutubeFailureCategory.CIPHER_PLAYER_SCRIPT_FAILED);
            }
        }
    }

    @Override
    public CachedPlayerScript getPlayerScript(HttpInterface http) {
        return getCachedPlayerScript(http);
    }

    @Override
    public String getTimestamp(HttpInterface http, String script) throws IOException {
        synchronized (policy) {
            CipherManager active = delegate();
            String key = "timestamp:" + script;
            check(key);
            if (diagnostic != null) diagnostic.scriptRequested();
            try {
                String result = active.getTimestamp(http, script);
                if (empty(result)) throw new IllegalArgumentException("Invalid cipher timestamp");
                if (diagnostic != null) diagnostic.timestamp(result);
                return result;
            } catch (IOException | RuntimeException failure) {
                if (diagnostic != null) diagnostic.scriptFailed();
                var classified = failed(key, failure, YoutubeFailureCategory.CIPHER_SCRIPT_PARSE_FAILED);
                if (failure instanceof IOException) throw new IOException(classified.getCause());
                throw classified;
            }
        }
    }

    private static boolean empty(String value) {
        return value == null || value.isEmpty();
    }

    private static StreamFormat withUrlNParameter(StreamFormat format) {
        if (!empty(format.getNParameter())) return format;
        // 1.18.2 parses a whole URL as form data and can miss n when it is the first query item.
        String n = queryParameter(format.getUrl(), "n");
        if (empty(n)) return format;
        return new StreamFormat(format.getType(), format.getItag(), format.getBitrate(), format.getContentLength(),
                format.getAudioChannels(), format.getUrl().toString(), n, format.getSignature(),
                format.getSignatureKey(), format.isDefaultAudioTrack(), format.isDrc());
    }

    static String queryParameter(URI uri, String name) {
        if (uri == null || name == null) return null;
        return org.apache.http.client.utils.URLEncodedUtils.parse(uri, StandardCharsets.UTF_8).stream()
                .filter(pair -> name.equals(pair.getName())).map(pair -> pair.getValue())
                .filter(Objects::nonNull).findFirst().orElse(null);
    }
}

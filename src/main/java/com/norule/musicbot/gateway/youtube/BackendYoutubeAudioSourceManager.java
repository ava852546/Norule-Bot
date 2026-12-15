package com.norule.musicbot.gateway.youtube;

import com.norule.musicbot.domain.music.YouTubePlaybackBackend;
import com.norule.musicbot.domain.music.YouTubePlaybackTrackFactory;
import com.norule.musicbot.domain.music.TrackLoadContext;
import com.norule.musicbot.domain.music.YoutubeFailureClassifier;
import com.norule.musicbot.domain.music.YoutubeFailureCategory;
import com.norule.musicbot.domain.music.YoutubeFailureReport;
import com.norule.musicbot.domain.music.YouTubePlaybackException;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import com.sedmelluq.discord.lavaplayer.track.AudioItem;
import com.sedmelluq.discord.lavaplayer.track.AudioReference;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.track.InternalAudioTrack;
import com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor;
import dev.lavalink.youtube.YoutubeAudioSourceManager;
import dev.lavalink.youtube.AllClientsFailedException;
import dev.lavalink.youtube.ClientException;
import dev.lavalink.youtube.clients.skeleton.Client;
import dev.lavalink.youtube.track.YoutubeAudioTrack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/** Search/list metadata use youtube-source; direct Companion videos use its player API.
 * Every resulting track routes playback here,
 * including tracks resolved lazily inside LavaSrc's Spotify mirroring resolver. */
final class BackendYoutubeAudioSourceManager extends YoutubeAudioSourceManager implements com.norule.musicbot.domain.music.SourceLoadTracing {
    private static final Logger LOGGER = LoggerFactory.getLogger(BackendYoutubeAudioSourceManager.class);
    private static final java.util.regex.Pattern SPOTIFY_TRACK = java.util.regex.Pattern.compile(
            "open\\.spotify\\.com/(?:intl-[a-z]{2}/)?track/([A-Za-z0-9]+)");
    private final YouTubePlaybackTrackFactory trackFactory;
    private final java.util.concurrent.atomic.AtomicLong sourceCooldownUntil = new java.util.concurrent.atomic.AtomicLong();

    @Override public boolean sourceAvailable() {
        if (sourceCooldownUntil.get() > System.currentTimeMillis()) return false;
        boolean scriptAvailable = !(getCipherManager() instanceof PolicyCipherManager guard) || guard.scriptAvailable();
        return java.util.Arrays.stream(super.getClients())
                .anyMatch(client -> client.supportsFormatLoading() && (scriptAvailable || !client.requirePlayerScript()));
    }

    private void requireSourceReady() {
        if (sourceCooldownUntil.get() > System.currentTimeMillis()) {
            throw new FriendlyException("YouTube source is cooling down.", FriendlyException.Severity.COMMON,
                    new YouTubePlaybackException(YoutubeFailureCategory.SOURCE_COOLDOWN, "SOURCE_COOLDOWN",
                            null, null, YouTubePlaybackBackend.YOUTUBE_SOURCE));
        }
    }

    private void observeSourceFailure(YoutubeFailureReport report) {
        if (restricted(report.category()) || report.clientFailures().stream().anyMatch(c -> restricted(c.category()))) {
            sourceCooldownUntil.accumulateAndGet(System.currentTimeMillis() + CompanionRequestScheduler.COOLDOWN_MS,
                    Math::max);
        }
    }

    private static boolean restricted(YoutubeFailureCategory category) {
        return category == YoutubeFailureCategory.HTTP_RATE_LIMITED || category == YoutubeFailureCategory.BOT_DETECTED;
    }
    private final java.util.Map<String, TracedLoad> tracedLoads = new java.util.concurrent.ConcurrentHashMap<>();
    private record TracedLoad(String identifier, CompanionRequestTrace trace, long expires) { }

    @Override public String traceLoad(String identifier, long guildId, String requestId, String source) {
        return traceLoad(identifier, guildId, requestId, source, null);
    }

    @Override public synchronized String traceLoad(String identifier, long guildId, String requestId, String source,
            com.norule.musicbot.domain.music.MusicPlaybackMetrics.Request observation) {
        if (trackFactory.backend() != YouTubePlaybackBackend.COMPANION) return identifier;
        if (identifier == null || !(identifier.startsWith("ytsearch:") || identifier.startsWith("ytmsearch:")
                || identifier.matches("[A-Za-z0-9_-]{11}")
                || identifier.matches("(?i)https?://(?:www\\.)?(?:youtube\\.com|youtu\\.be)/.*"))) return identifier;
        long now = System.currentTimeMillis();
        tracedLoads.entrySet().removeIf(entry -> entry.getValue().expires < now);
        if (tracedLoads.size() >= 4096) throw new java.util.concurrent.RejectedExecutionException("YouTube load tracing capacity reached");
        String token = "norule-youtube-load:" + java.util.UUID.randomUUID();
        var batch = java.util.regex.Pattern.compile("(?:^| )batchId=([^ ]+)").matcher(source);
        var request = java.util.regex.Pattern.compile("(?:^| )requestId=([^ ]+)").matcher(source);
        tracedLoads.put(token, new TracedLoad(identifier, new CompanionRequestTrace(guildId, request.find() ? request.group(1) : requestId,
                batch.find() ? batch.group(1) : "-", source.split(" ", 2)[0], observation), now + 30_000));
        return token;
    }

    @Override public void cancelGuildLoads(long guildId) {
        tracedLoads.entrySet().removeIf(entry -> entry.getValue().trace.guildId() == guildId);
        if (trackFactory instanceof CompanionYouTubePlaybackTrackFactory companion) companion.cancelGuild(guildId);
    }

    @Override public void closeLoads() {
        tracedLoads.clear();
        if (trackFactory instanceof CompanionYouTubePlaybackTrackFactory companion) companion.close();
    }

    @Override public void shutdown() {
        closeLoads();
        super.shutdown();
    }

    BackendYoutubeAudioSourceManager(YouTubePlaybackTrackFactory trackFactory, Client... clients) {
        super(java.util.Arrays.stream(clients).map(ObservedYoutubeClient::new).toArray(Client[]::new));
        this.trackFactory = Objects.requireNonNull(trackFactory);
    }

    @Override
    public AudioItem loadItem(AudioPlayerManager manager, AudioReference reference) {
        if (reference.identifier != null && reference.identifier.startsWith("norule-youtube-load:")) {
            TracedLoad load = tracedLoads.remove(reference.identifier);
            if (load == null || load.expires < System.currentTimeMillis())
                throw new FriendlyException("YouTube load was cancelled or expired.", FriendlyException.Severity.COMMON, null);
            CompanionRequestTrace previous = CompanionRequestTrace.CURRENT.get();
            CompanionRequestTrace.CURRENT.set(load.trace);
            try { return loadItem(manager, new AudioReference(load.identifier, reference.title)); }
            finally {
                if (previous == null) CompanionRequestTrace.CURRENT.remove();
                else CompanionRequestTrace.CURRENT.set(previous);
            }
        }
        String identifier = reference.identifier;
        String search = identifier != null && (identifier.startsWith("ytsearch:") || identifier.startsWith("ytmsearch:"))
                ? identifier.replace('\r', ' ').replace('\n', ' ') : "-";
        LOGGER.debug("[NoRule] YouTube candidate discovery: stage=METADATA_DISCOVERY configuredBackend={} searchLength={}",
                trackFactory.backend(), search.length());
        var trace = CompanionRequestTrace.CURRENT.get();
        var diagnostics = new YoutubeClientDiagnostics(super.getClients(), "METADATA_DISCOVERY", trace == null ? "-" : trace.requestId());
        try (diagnostics) {
            try (var scope = PolicyCipherManager.metadataScope()) {
                if (!"-".equals(search)) requireSourceReady();
                return super.loadItem(manager, reference);
            } catch (RuntimeException failure) {
                diagnostics.failed(failure);
                throw failure;
            }
        } catch (RuntimeException failure) {
            var classifier = new YoutubeFailureClassifier();
            var report = classifier.classify(failure);
            if ("YOUTUBE_SOURCE".equals(classifier.provider(failure))) observeSourceFailure(report);
            var log = report.recoveryClass() == com.norule.musicbot.domain.music.YoutubeRecoveryClass.PERMANENT
                    ? LOGGER.atInfo() : LOGGER.atWarn();
            log.log("[NoRule] YouTube candidate discovery failed: configuredBackend={} provider={} "
                    + "stage=METADATA_DISCOVERY category={} httpStatus={} clients={} failureType={} {}",
                    trackFactory.backend(), classifier.provider(failure), report.category(), report.httpStatus(),
                    diagnostics.clientFailuresSummary(report), failure.getClass().getSimpleName(), diagnostics.summary());
            if ((CompanionRequestScheduler.sourceFailure(report.category()) || report.allClientsFailed()
                    || report.recoveryClass() == com.norule.musicbot.domain.music.YoutubeRecoveryClass.PERMANENT)
                    && isExpectedFailure(failure, classifier,
                        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()))) {
                // AllClientsFailedException is always SUSPICIOUS and embeds stack traces
                // in its message. Keep it as the cause for classification, not console text.
                if (failure instanceof FriendlyException friendly
                        && !report.allClientsFailed()
                        && friendly.severity == FriendlyException.Severity.COMMON) {
                    throw friendly;
                }
                String message = failure instanceof FriendlyException && !report.allClientsFailed()
                        ? failure.getMessage() : "YouTube metadata is unavailable.";
                throw new FriendlyException(message, FriendlyException.Severity.COMMON, failure);
            }
            throw failure;
        }
    }

    private static boolean isExpectedFailure(Throwable failure, YoutubeFailureClassifier classifier,
                                             java.util.Set<Throwable> visited) {
        if (!visited.add(failure)) return false;
        for (Throwable suppressed : failure.getSuppressed()) {
            if (!isExpectedFailure(suppressed, classifier, visited)) return false;
        }
        if (failure instanceof AllClientsFailedException aggregate) {
            return !aggregate.getClientExceptions().isEmpty()
                    && aggregate.getClientExceptions().stream()
                        .allMatch(client -> isExpectedFailure(client, classifier, visited));
        }
        // Only unwrap known transport wrappers. A BUG must not become COMMON just
        // because its message (or another client's failure) mentions a private video.
        if (failure instanceof FriendlyException || failure instanceof ClientException
                || failure instanceof YouTubePlaybackException || failure.getClass() == RuntimeException.class) {
            if (failure.getCause() != null) {
                return isExpectedFailure(failure.getCause(), classifier, visited);
            }
            return !(failure.getClass() == RuntimeException.class)
                    && classifier.classify(failure).category()
                        != com.norule.musicbot.domain.music.YoutubeFailureCategory.UNKNOWN;
        }
        return failure instanceof java.io.IOException
                && classifier.classify(failure).category()
                    != com.norule.musicbot.domain.music.YoutubeFailureCategory.UNKNOWN;
    }

    @Override
    protected Router routeFromVideoId(com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface http,
                                      String videoId, dev.lavalink.youtube.UrlTools.UrlInfo url) {
        // Leave playlist/mix selection to the upstream router. Search and list metadata
        // do not need a player script; each selected track still uses the selected backend.
        if (trackFactory instanceof CompanionYouTubePlaybackTrackFactory companion
                && videoId != null && videoId.matches("[A-Za-z0-9_-]{11}")
                && isSingleVideo(url)) {
            var trace = CompanionRequestTrace.CURRENT.get();
            var observation = trace == null ? null : trace.observation();
            try {
                // Resolve once, before upstream's per-client loop. A Companion failure
                // must not retry this same request for every youtube-source client.
                AudioTrack track = buildAudioTrack(companion.loadMetadata(videoId));
                if (observation != null) observation.metadata(com.norule.musicbot.domain.music.MusicPlaybackMetrics.Backend.COMPANION, true);
                return ignored -> track;
            } catch (com.norule.musicbot.domain.music.YouTubePlaybackException failure) {
                if (!companion.allowsSourceFallback(videoId, failure)) {
                    throw new com.sedmelluq.discord.lavaplayer.tools.FriendlyException(
                        "YouTube metadata is unavailable.",
                        CompanionRequestScheduler.sourceFailure(failure.category())
                                || new com.norule.musicbot.domain.music.YoutubeFailureClassifier().classify(failure).recoveryClass()
                                == com.norule.musicbot.domain.music.YoutubeRecoveryClass.PERMANENT
                                ? com.sedmelluq.discord.lavaplayer.tools.FriendlyException.Severity.COMMON
                                : com.sedmelluq.discord.lavaplayer.tools.FriendlyException.Severity.SUSPICIOUS, failure);
                }
                if (observation != null) {
                    observation.error(com.norule.musicbot.domain.music.MusicPlaybackMetrics.Backend.COMPANION,
                            com.norule.musicbot.domain.music.MusicPlaybackMetrics.Stage.METADATA, failure.category().name(),
                            failure.category() != com.norule.musicbot.domain.music.YoutubeFailureCategory.VIDEO_UNAVAILABLE, videoId);
                    observation.fallback();
                }
                LOGGER.info("event=YOUTUBE_METADATA_FALLBACK videoId={} primaryFailure={} httpStatus={} actualBackend=YOUTUBE_SOURCE correlationId={}",
                        videoId, failure.category(), failure.httpStatus(), trace == null ? "-" : trace.requestId());
            }
        }
        // A queued load can outlive its preflight. Only guard the source client path.
        requireSourceReady();
        Router route = super.routeFromVideoId(http, videoId, url);
        if (route == Router.none || !isSingleVideo(url)) {
            return route;
        }
        return client -> {
            // Capability, not a hardcoded client name: this upstream video path calls
            // getCachedPlayerScript before requesting metadata when this flag is true.
            if (client.requirePlayerScript() && getCipherManager() instanceof PolicyCipherManager guard) {
                if (!guard.isAllowed()) YoutubeClientDiagnostics.skipped(client);
                guard.requirePlayerScriptAllowed();
            }
            return route.route(client);
        };
    }

    private static boolean isSingleVideo(dev.lavalink.youtube.UrlTools.UrlInfo url) {
        if (url == null || !url.parameters.containsKey("list")) return true;
        String list = url.parameters.get("list");
        // youtube-source 1.18.2 treats these personal-list URLs as a single video.
        return list.startsWith("LL") || list.startsWith("WL") || list.startsWith("LM");
    }

    @Override
    public YoutubeAudioTrack buildAudioTrack(AudioTrackInfo info) {
        return new BackendTrack(super.buildAudioTrack(info));
    }

    @Override
    public <T extends Client> T getClient(Class<T> type) {
        // Preserve youtube-source's concrete-class lookup contract despite observation.
        for (Client client : super.getClients()) {
            Client original = client instanceof ObservedYoutubeClient observed ? observed.delegate : client;
            if (type.isInstance(original)) return type.cast(original);
        }
        return null;
    }

    @Override
    public Client[] getClients() {
        Client[] configured = super.getClients();
        if (!PolicyCipherManager.isStreamScope()
                || !(getCipherManager() instanceof PolicyCipherManager guard) || guard.isAllowed()) {
            return configured;
        }
        Client[] capable = java.util.Arrays.stream(configured)
                .filter(client -> {
                    boolean eligible = client.supportsFormatLoading() && !client.requirePlayerScript();
                    if (!eligible) YoutubeClientDiagnostics.skipped(client);
                    return eligible;
                })
                .toArray(Client[]::new);
        if (capable.length == 0) {
            throw new com.norule.musicbot.domain.music.CipherDisabledException();
        }
        return capable;
    }

    @Override
    public AudioTrack decodeTrack(AudioTrackInfo info, java.io.DataInput input) {
        return buildAudioTrack(info);
    }

    final class BackendTrack extends YoutubeAudioTrack implements com.norule.musicbot.domain.music.PlaybackPreparation {
        private final YoutubeAudioTrack sourceTrack;
        private AudioTrack prepared;

        @Override public java.util.concurrent.CompletableFuture<Void> preparePlayback(long guildId) {
            if (trackFactory.backend() == YouTubePlaybackBackend.YOUTUBE_SOURCE
                    && sourceCooldownUntil.get() > System.currentTimeMillis()) {
                return java.util.concurrent.CompletableFuture.failedFuture(new YouTubePlaybackException(
                        YoutubeFailureCategory.SOURCE_COOLDOWN, "SOURCE_COOLDOWN", null, null,
                        YouTubePlaybackBackend.YOUTUBE_SOURCE));
            }
            prepared = trackFactory.prepare(trackInfo.identifier, sourceTrack);
            prepared.setUserData(getUserData());
            return prepared instanceof com.norule.musicbot.domain.music.PlaybackPreparation async
                    ? async.preparePlayback(guildId) : java.util.concurrent.CompletableFuture.completedFuture(null);
        }

        @Override public void cancelPreparation() {
            if (prepared instanceof com.norule.musicbot.domain.music.PlaybackPreparation async) async.cancelPreparation();
        }

        BackendTrack(YoutubeAudioTrack sourceTrack) {
            super(sourceTrack.getInfo(), BackendYoutubeAudioSourceManager.this);
            this.sourceTrack = sourceTrack;
        }

        @Override
        public void process(LocalAudioTrackExecutor executor) throws Exception {
            AudioTrack selected = prepared == null ? trackFactory.prepare(trackInfo.identifier, sourceTrack) : prepared;
            YouTubePlaybackBackend actual = selected instanceof CompanionAudioTrack
                    ? YouTubePlaybackBackend.COMPANION : YouTubePlaybackBackend.YOUTUBE_SOURCE;
            TrackLoadContext context = getUserData() instanceof TrackLoadContext value ? value : null;
            String source = context == null ? "youtube" : context.sourceName();
            String sourceTrackId = "-";
            if (context != null) {
                var matcher = SPOTIFY_TRACK.matcher(context.resolvedIdentifier());
                if (matcher.find()) {
                    sourceTrackId = matcher.group(1);
                }
            }
            LOGGER.debug("[NoRule] YouTube playback routing: source={} sourceTrackId={} resolvedYoutubeVideoId={} "
                            + "configuredBackend={} actualBackend={} stage=PLAYBACK_EXTRACTION",
                    source, sourceTrackId, trackInfo.identifier, trackFactory.backend(), actual);
            if (actual != trackFactory.backend()) {
                LOGGER.error("[NoRule] Playback backend violation: configured={} attempted={} videoId={}",
                        trackFactory.backend(), actual, trackInfo.identifier);
                throw new IllegalStateException("Playback backend violation");
            }
            selected.setUserData(getUserData());
            try (var diagnostics = new YoutubeClientDiagnostics(BackendYoutubeAudioSourceManager.super.getClients(),
                    "STREAM_EXTRACTION", context == null ? "-" : context.correlationId())) {
                try (var scope = PolicyCipherManager.streamScope()) {
                    processDelegate((InternalAudioTrack) selected, executor);
                } catch (Exception failure) {
                    diagnostics.failed(failure);
                    throw failure;
                }
            } catch (Exception failure) {
                var classifier = new YoutubeFailureClassifier();
                if ("YOUTUBE_SOURCE".equals(classifier.provider(failure))) observeSourceFailure(classifier.classify(failure));
                LOGGER.debug("[NoRule] YouTube playback attempt ended: source={} sourceTrackId={} videoId={} "
                                + "configuredBackend={} failureType={}",
                        source, sourceTrackId, trackInfo.identifier, trackFactory.backend(), failure.getClass().getSimpleName());
                throw failure;
            }
        }

        @Override
        protected AudioTrack makeShallowClone() {
            return buildAudioTrack(trackInfo);
        }
    }
}

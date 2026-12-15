package com.norule.musicbot.gateway.youtube;

import com.norule.musicbot.domain.music.ResolvedYouTubePlayback;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Backend;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Request;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Stage;
import com.norule.musicbot.domain.music.TrackLoadContext;
import com.norule.musicbot.domain.music.YouTubePlaybackException;
import com.norule.musicbot.domain.music.YouTubePlaybackResolver;
import com.norule.musicbot.domain.music.YoutubeFailureCategory;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.source.AudioSourceManager;
import com.sedmelluq.discord.lavaplayer.source.http.HttpAudioSourceManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioItem;
import com.sedmelluq.discord.lavaplayer.track.AudioReference;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.DelegatedAudioTrack;
import com.sedmelluq.discord.lavaplayer.track.InternalAudioTrack;
import com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class CompanionAudioTrack extends DelegatedAudioTrack implements com.norule.musicbot.domain.music.PlaybackPreparation {
    private static final Logger LOGGER = LoggerFactory.getLogger(CompanionAudioTrack.class);
    private static final Pattern HTTP_STATUS = Pattern.compile(
            "(?i)(?:HTTP(?: status)?[ :=]*|status code[^\\r\\n:]{0,80}:[ ]*)([45]\\d{2})\\b");

    private final String videoId;
    private final InternalAudioTrack youtubeSourceTrack;
    private final YouTubePlaybackResolver resolver;
    private final HttpAudioSourceManager companionHttpSource;
    private final java.time.Clock clock;
    private volatile long playbackGuild;
    private volatile java.util.concurrent.CompletableFuture<ResolvedYouTubePlayback> preparation;

    @Override public java.util.concurrent.CompletableFuture<Void> preparePlayback(long guildId) {
        playbackGuild = guildId;
        var context = getUserData() instanceof com.norule.musicbot.domain.music.TrackLoadContext value ? value : null;
        CompanionRequestTrace previous = CompanionRequestTrace.CURRENT.get();
        CompanionRequestTrace.CURRENT.set(new CompanionRequestTrace(guildId,
                context == null ? java.util.UUID.randomUUID().toString() : context.requestId(),
                context == null ? "-" : context.batchId(), context == null ? "UNKNOWN" : context.requestSource()));
        try { preparation = resolver.resolveAsync(videoId, guildId); }
        finally {
            if (previous == null) CompanionRequestTrace.CURRENT.remove();
            else CompanionRequestTrace.CURRENT.set(previous);
        }
        return preparation.thenAccept(ignored -> { });
    }

    @Override public void cancelPreparation() {
        var pending = preparation;
        if (pending != null) pending.cancel(false);
    }

    public CompanionAudioTrack(String videoId,
                               AudioTrack youtubeSourceTrack,
                               YouTubePlaybackResolver resolver,
                               HttpAudioSourceManager companionHttpSource) {
        this(videoId, youtubeSourceTrack, resolver, companionHttpSource, java.time.Clock.systemUTC());
    }

    CompanionAudioTrack(String videoId, AudioTrack youtubeSourceTrack, YouTubePlaybackResolver resolver,
                        HttpAudioSourceManager companionHttpSource, java.time.Clock clock) {
        super(youtubeSourceTrack.getInfo());
        if (!(youtubeSourceTrack instanceof InternalAudioTrack internalTrack)) {
            throw new IllegalArgumentException("YouTube source track must support local playback.");
        }
        this.videoId = videoId;
        this.youtubeSourceTrack = internalTrack;
        this.resolver = resolver;
        this.companionHttpSource = companionHttpSource;
        this.clock = clock;
        setUserData(youtubeSourceTrack.getUserData());
    }

    @Override
    public void process(LocalAudioTrackExecutor executor) throws Exception {
        ResolvedYouTubePlayback resolved;
        try {
            var pending = preparation;
            // The scheduler starts playback only after this future has completed.
            resolved = pending == null ? resolver.resolve(videoId) : pending.join();
        } catch (YouTubePlaybackException failure) {
            LOGGER.debug("[NoRule] YouTube playback resolution ended: configuredBackend=COMPANION actualBackend=COMPANION "
                    + "videoId={} reason={} fallbackAttempted=false", videoId, failure.category());
            throw friendly(failure);
        }
        if (resolved.usesCompanionStream() && expiresSoon(resolved, clock.instant())) {
            if (preparation != null) throw friendly(new YouTubePlaybackException(YoutubeFailureCategory.COMPANION_TIMEOUT,
                    "Prepared Companion stream expired before playback; a new user operation is required."));
            resolved = resolver.resolve(videoId);
        }
        if (!resolved.usesCompanionStream()) {
            logSelection(resolved, false);
            processSource(executor, resolved.primaryFailureCategory());
            return;
        }

        logSelection(resolved, false);
        try {
            if (expiresSoon(resolved, clock.instant())) {
                throw new YouTubePlaybackException(YoutubeFailureCategory.COMPANION_STREAM_UNAVAILABLE,
                        "Companion stream still expires within five seconds after one refresh.");
            }
            processCompanionStream(resolved, executor);
        } catch (Exception streamFailure) {
            if (streamFailure instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
                throw streamFailure;
            }
            YouTubePlaybackException classified = classifyStreamFailure(streamFailure);
            resolver.streamFailed(playbackGuild, classified);
            var request = observation();
            if (request != null) request.error(Backend.COMPANION, Stage.CDN, classified.category().name(), true, videoId);
            LOGGER.warn(
                    "[NoRule] Companion audio stream failed: videoId={} stage={} "
                            + "category={} httpStatus={} failureType={}",
                    videoId,
                    classified.category() == YoutubeFailureCategory.DECODER_FAILURE ? "AUDIO_DECODING" : "STREAM_EXTRACTION",
                    classified.category(),
                    classified.httpStatus(),
                    streamFailure.getClass().getSimpleName()
            );
            ResolvedYouTubePlayback fallback;
            try {
                fallback = resolver.fallback(videoId, classified);
            } catch (YouTubePlaybackException finalFailure) {
                LOGGER.debug("[NoRule] YouTube playback resolution ended: configuredBackend=COMPANION actualBackend=COMPANION "
                        + "videoId={} reason={} fallbackAttempted=false", videoId, finalFailure.category());
                throw friendly(finalFailure);
            }
            if (fallback.backend() != com.norule.musicbot.domain.music.YouTubePlaybackBackend.YOUTUBE_SOURCE) {
                throw friendly(classified);
            }
            logSelection(fallback, true);
            processSource(executor, classified.category());
        }
    }

    private void processSource(LocalAudioTrackExecutor executor, YoutubeFailureCategory primaryFailure) throws Exception {
        youtubeSourceTrack.setUserData(getUserData());
        try (var scope = PolicyCipherManager.streamScope()) {
            // Check capability before opening a source HTTP interface or iterating its clients.
            if (youtubeSourceTrack.getSourceManager() instanceof BackendYoutubeAudioSourceManager source) {
                source.getClients();
            }
            processDelegate(youtubeSourceTrack, executor);
        } catch (Exception failure) {
            var report = new com.norule.musicbot.domain.music.YoutubeFailureClassifier().classify(failure);
            var finalFailure = new YouTubePlaybackException(report.category(), "YouTube source fallback failed.",
                    report.httpStatus(), failure, com.norule.musicbot.domain.music.YouTubePlaybackBackend.YOUTUBE_SOURCE);
            if (primaryFailure != null) {
                finalFailure.addSuppressed(new YouTubePlaybackException(primaryFailure, "Companion primary attempt failed."));
            }
            throw friendly(finalFailure);
        }
    }

    static boolean expiresSoon(ResolvedYouTubePlayback resolved, java.time.Instant now) {
        return resolved.expiresAt() != null && !resolved.expiresAt().isAfter(now.plusSeconds(5));
    }

    private void processCompanionStream(ResolvedYouTubePlayback resolved,
                                        LocalAudioTrackExecutor executor) throws Exception {
        AudioItem loaded = companionHttpSource.loadItem(
                (AudioPlayerManager) null,
                new AudioReference(resolved.streamUri().toString(), trackInfo.title)
        );
        String loadedType = loaded == null ? "null" : loaded.getClass().getSimpleName();
        LOGGER.debug(
                "[NoRule] Companion audio load result: videoId={} stage=STREAM_EXTRACTION loadedType={}",
                videoId,
                loadedType
        );
        if (!(loaded instanceof InternalAudioTrack httpTrack)) {
            throw new YouTubePlaybackException(
                    YoutubeFailureCategory.COMPANION_STREAM_UNAVAILABLE,
                    "Companion proxy did not expose a supported audio container."
            );
        }
        LOGGER.debug(
                "[NoRule] Companion audio stream opened: videoId={} stage=STREAM_EXTRACTION mime={} codec={}",
                videoId,
                mimeBase(resolved.mimeType()),
                resolved.codec()
        );
        processDelegate(httpTrack, executor);
    }

    static YouTubePlaybackException classifyStreamFailure(Throwable failure) {
        // A generic FriendlyException/IOException may wrap a structured backend error.
        // Inspect the entire cause chain before interpreting transport or decoder text.
        for (Throwable current : throwableGraph(failure)) {
            if (current instanceof YouTubePlaybackException playbackException) {
                return playbackException;
            }
        }
        for (Throwable current : throwableGraph(failure)) {
            if (current instanceof SocketTimeoutException || current instanceof HttpTimeoutException) {
                return new YouTubePlaybackException(
                        YoutubeFailureCategory.COMPANION_TIMEOUT,
                        "Companion playback proxy timed out.",
                        null,
                        failure
                );
            }
            Integer status = current instanceof org.apache.http.client.HttpResponseException response
                    ? Integer.valueOf(response.getStatusCode()) : httpStatus(current.getMessage());
            if (status != null && status == 403) {
                // A signed media URL rejection is not proof of invalid Companion API credentials.
                return new YouTubePlaybackException(YoutubeFailureCategory.HTTP_FORBIDDEN,
                        "Companion media stream was forbidden (signed URL or upstream access rejected).", status, failure);
            }
            if (status != null && status == 401) {
                return new YouTubePlaybackException(YoutubeFailureCategory.COMPANION_AUTH_FAILED,
                        "Companion playback proxy rejected authentication.", status, failure);
            }
            if (status != null && status == 408) {
                return new YouTubePlaybackException(
                        YoutubeFailureCategory.COMPANION_TIMEOUT,
                        "Companion playback proxy timed out with HTTP 408.",
                        status,
                        failure
                );
            }
            if (Integer.valueOf(429).equals(status)) {
                return new YouTubePlaybackException(YoutubeFailureCategory.HTTP_RATE_LIMITED,
                        "Companion playback proxy returned HTTP 429.", status, failure);
            }
            if (status != null && status >= 500) {
                return new YouTubePlaybackException(
                        YoutubeFailureCategory.COMPANION_UNAVAILABLE,
                        "Companion playback proxy returned HTTP " + status + ".",
                        status,
                        failure
                );
            }
            if (status != null && (status == 400 || status == 404 || status == 422)) {
                return new YouTubePlaybackException(
                        YoutubeFailureCategory.COMPANION_BAD_REQUEST,
                        "Companion playback proxy rejected the request with HTTP " + status + ".",
                        status,
                        failure
                );
            }
        }
        var report = new com.norule.musicbot.domain.music.YoutubeFailureClassifier().classify(failure);
        if (report.category() == YoutubeFailureCategory.DECODER_FAILURE) {
            return new YouTubePlaybackException(YoutubeFailureCategory.DECODER_FAILURE,
                    "Companion audio decoding failed.", null, failure);
        }
        for (Throwable current : throwableGraph(failure)) {
            if (current instanceof IOException) {
                return new YouTubePlaybackException(
                        YoutubeFailureCategory.COMPANION_UNAVAILABLE,
                        "Companion playback proxy is unavailable.",
                        null,
                        failure
                );
            }
        }
        return new YouTubePlaybackException(
                YoutubeFailureCategory.COMPANION_STREAM_UNAVAILABLE,
                "Companion playback proxy stream is unavailable.",
                null,
                failure
        );
    }

    private void logSelection(ResolvedYouTubePlayback resolved, boolean cdnFailureAlreadyObserved) {
        var request = observation();
        if (request != null) {
            if (resolved.usesCompanionStream()) {
                request.streamReady(Backend.COMPANION);
                request.stagePassed(Backend.COMPANION, Stage.STREAM);
                request.stagePassed(Backend.COMPANION, Stage.AUTHENTICATION);
            } else if (resolved.primaryFailureCategory() != null) {
                if (!cdnFailureAlreadyObserved) {
                    var category = resolved.primaryFailureCategory();
                    request.error(Backend.COMPANION,
                            category == YoutubeFailureCategory.COMPANION_AUTH_FAILED ? Stage.AUTHENTICATION : Stage.STREAM,
                            category.name(), category != YoutubeFailureCategory.VIDEO_UNAVAILABLE, videoId);
                }
                request.fallback();
                request.attempt(Backend.YOUTUBE_SOURCE);
            }
        }
        if (resolved.backend() == com.norule.musicbot.domain.music.YouTubePlaybackBackend.YOUTUBE_SOURCE
                && resolved.primaryFailureCategory() != null) {
            LOGGER.info(
                    "[NoRule] YouTube playback fallback: videoId={} primaryBackend=COMPANION "
                            + "primaryFailure={} primaryHttpStatus={} configuredBackend=COMPANION actualBackend=YOUTUBE_SOURCE fallbackAttempted=true correlationId={}",
                    videoId,
                    resolved.primaryFailureCategory(),
                    resolved.primaryHttpStatus(),
                    getUserData() instanceof com.norule.musicbot.domain.music.TrackLoadContext context ? context.correlationId() : "-"
            );
            return;
        }
        LOGGER.debug(
                "[NoRule] YouTube playback resolved: videoId={} configuredBackend=COMPANION actualBackend={}",
                videoId,
                resolved.backend()
        );
    }

    private Request observation() {
        return getUserData() instanceof TrackLoadContext context ? context.observation() : null;
    }

    private String mimeBase(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) {
            return "-";
        }
        int separator = mimeType.indexOf(';');
        return (separator < 0 ? mimeType : mimeType.substring(0, separator)).trim();
    }

    private FriendlyException friendly(YouTubePlaybackException failure) {
        return new FriendlyException(
                "YouTube playback failed: backend=" + failure.backend() + " category=" + failure.category(),
                CompanionRequestScheduler.sourceFailure(failure.category())
                        || new com.norule.musicbot.domain.music.YoutubeFailureClassifier().classify(failure).recoveryClass()
                        == com.norule.musicbot.domain.music.YoutubeRecoveryClass.PERMANENT
                        ? FriendlyException.Severity.COMMON : FriendlyException.Severity.SUSPICIOUS,
                failure
        );
    }

    private static Iterable<Throwable> throwableGraph(Throwable failure) {
        java.util.List<Throwable> failures = new java.util.ArrayList<>();
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = failure;
        while (current != null && visited.add(current)) {
            failures.add(current);
            current = current.getCause();
        }
        return failures;
    }

    private static Integer httpStatus(String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        Matcher matcher = HTTP_STATUS.matcher(message);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : null;
    }

    @Override
    protected AudioTrack makeShallowClone() {
        return new CompanionAudioTrack(
                videoId,
                youtubeSourceTrack.makeClone(),
                resolver,
                companionHttpSource,
                clock
        );
    }

    @Override
    public AudioSourceManager getSourceManager() {
        return youtubeSourceTrack.getSourceManager();
    }
}

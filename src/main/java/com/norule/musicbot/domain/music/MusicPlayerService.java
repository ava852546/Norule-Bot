package com.norule.musicbot.domain.music;

import com.norule.musicbot.config.domain.MusicConfig;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Backend;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Request;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Source;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Stage;
import com.norule.musicbot.service.music.MusicFailureLog;
import com.norule.musicbot.service.music.BilibiliLoadScheduler;
import com.norule.musicbot.service.music.PlaylistLoadCoordinator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import com.norule.musicbot.domain.music.bilibili.BilibiliFailureClassifier;
import com.norule.musicbot.domain.music.bilibili.BilibiliFailureReport;
import com.norule.musicbot.domain.music.bilibili.BilibiliFailureStage;
import com.norule.musicbot.domain.music.bilibili.BilibiliRequestException;
import com.norule.musicbot.domain.music.bilibili.BilibiliSourceLifecycle;
import com.norule.musicbot.domain.music.bilibili.BilibiliVideoIdentifier;

import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.filter.AudioFilter;
import com.sedmelluq.discord.lavaplayer.filter.ResamplingPcmAudioFilter;
import com.sedmelluq.discord.lavaplayer.source.AudioSourceManager;
import com.sedmelluq.discord.lavaplayer.source.AudioSourceManagers;
import com.sedmelluq.discord.lavaplayer.source.http.HttpAudioSourceManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import dev.lavalink.bilibili.BilibiliAudioSourceManager;
import dev.lavalink.youtube.YoutubeAudioSourceManager;
import dev.lavalink.youtube.clients.Web;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;

import org.apache.http.ProtocolException;
import org.apache.http.impl.client.DefaultRedirectStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongToIntFunction;
import java.util.function.LongPredicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MusicPlayerService {
    private static final Logger LOGGER = LoggerFactory.getLogger(MusicPlayerService.class);
    private final MusicPlaybackMetrics playbackMetrics;
    private final MusicFailureLog failureLog = new MusicFailureLog();
    private static final String YT_SEARCH_PREFIX = "ytsearch:";
    private static final Pattern JSON_FIELD_PATTERN_TEMPLATE = Pattern.compile("\"%s\"\\s*:\\s*\"(.*?)\"");
    private static final long SPOTIFY_RATE_LIMIT_COOLDOWN_MS = 10 * 60_000L;
    private static final int SPOTIFY_TIMEOUT_RETRY_MAX_ATTEMPTS = 2;
    private static final String SPOTIFY_RATE_LIMIT_ERROR_KEY = "SPOTIFY_RATE_LIMITED";
    private static final String SPOTIFY_PLAYLIST_COOLDOWN_ERROR_KEY = "SPOTIFY_PLAYLIST_COOLDOWN";
    private static final String SPOTIFY_RESTRICTED_PLAYLIST_ERROR_KEY = "SPOTIFY_RESTRICTED_OR_PERSONALIZED";
    private static final String SPOTIFY_EMPTY_PLAYLIST_ERROR_KEY = "SPOTIFY_PLAYLIST_EMPTY";
    private static final String SPOTIFY_AUTH_FAILED_ERROR_KEY = "SPOTIFY_AUTH_FAILED";
    private static final String SPOTIFY_UNSUPPORTED_LINK_ERROR_KEY = "SPOTIFY_UNSUPPORTED_LINK";
    private static final String SPOTIFY_JAM_UNSUPPORTED_ERROR_KEY = "SPOTIFY_JAM_UNSUPPORTED";
    private static final String SPOTIFY_SHOW_UNSUPPORTED_ERROR_KEY = "SPOTIFY_SHOW_UNSUPPORTED";
    private static final String SPOTIFY_EPISODE_UNSUPPORTED_ERROR_KEY = "SPOTIFY_EPISODE_UNSUPPORTED";
    private static final String DIRECT_HTTP_DISABLED_ERROR_KEY = "AUDIO_DIRECT_HTTP_DISABLED";
    private static final String TRACK_RECOVERING_ERROR_KEY = "AUDIO_TRACK_RECOVERING";
    private static final String TRACK_RECOVERY_EXHAUSTED_ERROR_KEY = "AUDIO_TRACK_RECOVERY_EXHAUSTED";
    private static final String TRACK_RECOVERY_FAILED_ERROR_KEY = "AUDIO_TRACK_RECOVERY_FAILED";
    private static final AudioLoadFailureClassifier FAILURE_CLASSIFIER = new AudioLoadFailureClassifier();
    private static final YoutubeFailureClassifier YOUTUBE_FAILURE_CLASSIFIER = new YoutubeFailureClassifier();
    private static final BilibiliFailureClassifier BILIBILI_FAILURE_CLASSIFIER = new BilibiliFailureClassifier();
    private static final Pattern SPOTIFY_URL_START_PATTERN = Pattern.compile(
            "(?i)https?://(?:www\\.)?open\\.spotify\\.com/"
    );
    private static final Pattern SPOTIFY_RESOURCE_PATTERN = Pattern.compile(
            "(?i)^https?://(?:www\\.)?open\\.spotify\\.com/(?:intl-[a-z]{2}/)?"
                    + "(track|album|playlist|artist)/([a-zA-Z0-9_-]+)"
    );
    private static final String YOUTUBE_PRECHECK_BLOCKED_ERROR_KEY = "YOUTUBE_PRECHECK_BLOCKED";
    private static final String YOUTUBE_PRECHECK_TIMEOUT_ERROR_KEY = "YOUTUBE_PRECHECK_TIMEOUT";
    private static final String YOUTUBE_PRECHECK_UNAVAILABLE_ERROR_KEY = "YOUTUBE_PRECHECK_UNAVAILABLE";
    private static final String YOUTUBE_PRECHECK_INVALID_ERROR_KEY = "YOUTUBE_PRECHECK_INVALID";
    private static final String YOUTUBE_PRECHECK_UNKNOWN_ERROR_KEY = "YOUTUBE_PRECHECK_UNKNOWN";
    private static final String STRICT_YOUTUBE_PLAYLIST_PREFIX = "https://www.youtube.com/playlist?list=";
    private static final long YOUTUBE_PLAYLIST_CACHE_TTL_MS = 30 * 60_000L;
    private static final int YOUTUBE_PLAYLIST_BATCH_SIZE = 25;
    private static final int MAX_CACHED_PLAYLIST_TRACKS = 2048;

    private static final long FAILED_CANDIDATE_TTL_MS = 30 * 60_000L;
    private static final int MAX_FAILED_CANDIDATES = 2048;
    // Video access restrictions span requests and guilds. Guard every access with the map lock.
    private final java.util.LinkedHashMap<String, Long> failedYoutubeCandidates = new java.util.LinkedHashMap<>();
    private final PlaylistLoadCoordinator playlistLoads = new PlaylistLoadCoordinator();
    private final BilibiliLoadScheduler bilibiliLoads = new BilibiliLoadScheduler(this::bilibiliDelayMillis,
            () -> bilibiliPlaybackDelayMillis());
    private long bilibiliDelayMillis() {
        return bilibiliSourceLifecycle == null ? 0L : bilibiliSourceLifecycle.nextMetadataDelayMillis();
    }
    private long bilibiliPlaybackDelayMillis() {
        return bilibiliSourceLifecycle == null ? 0L : bilibiliSourceLifecycle.nextPlaybackDelayMillis();
    }
    private static final class LoadProgress {
        int loaded;
        int queued;
        final PlaylistLoadCoordinator.EntryContext context;
        final String source;
        Source mediaSource;
        MusicPlaybackMetrics.Request observation;
        Consumer<Runnable> commit = Runnable::run;
        LoadProgress(PlaylistLoadCoordinator.EntryContext context) { this(context, "PLAYLIST_LOAD"); }
        LoadProgress(PlaylistLoadCoordinator.EntryContext context, String source) {
            this.context = context; this.source = source;
            if (context != null) this.commit = context.commit();
        }
        void markLoaded() {
            loaded++;
            if (context != null) context.progress().accept(1, 0);
        }
        void markQueued() {
            queued++;
            if (context != null) context.progress().accept(0, 1);
        }
    }
    private final AudioPlayerManager playerManager;
    private final AudioSourceManager bilibiliSourceManager;
    private final BilibiliSourceLifecycle bilibiliSourceLifecycle;
    private final MusicDataService musicDataService;
    private final SpotifyPlaylistInspector spotifyPlaylistInspector;
    private final YouTubePlaybackTrackFactory youtubePlaybackTrackFactory;
    private final AudioInputClassifier inputClassifier = new AudioInputClassifier();
    private final TrackRecoveryService trackRecoveryService;
    private final MusicConfig.Youtube.AuthMode effectiveYoutubeAuthMode;
    private final Map<YoutubeFailureCategory, LongAdder> youtubePlaybackFailureCounters =
            createYoutubeFailureCounters();
    private final Map<Long, GuildMusicManager> musicManagers = new ConcurrentHashMap<>();
    private final Object playerLifecycle = new Object();
    private static final long IDLE_PLAYER_MILLIS = Duration.ofMinutes(10).toMillis();
    // Accessed under playerLifecycle. A new music operation cancels retirement.
    private final Map<Long, Long> idlePlayers = new java.util.HashMap<>();
    private boolean stoppingPlayback;
    private boolean loadsClosed;
    private final List<BiConsumer<Long, MusicStateChange>> stateChangeListeners = new CopyOnWriteArrayList<>();
    private final Map<Long, Set<PlaybackLoad>> pendingPlaybackLoads = new ConcurrentHashMap<>();
    private static final class PlaybackLoad {
        private final Request observation;
        private final String batchId;
        private PlaybackLoad(LoadProgress progress) {
            observation = progress == null ? null : progress.observation;
            batchId = progress == null || progress.context == null ? null : progress.context.batchId();
        }
        private void cancelObservation() { if (observation != null) observation.cancel(false); }
    }
    private final Map<Long, Consumer<MusicStateChange>> guildStateListeners = new ConcurrentHashMap<>();
    private final Map<Long, Long> lastCommandChannelByGuild = new ConcurrentHashMap<>();
    private final Map<Long, String> autoplayNoticeByGuild = new ConcurrentHashMap<>();
    private final Map<Long, AudioTrack> deferredAutoplaySeeds = new ConcurrentHashMap<>();
    private final Map<Long, Long> spotifyRateLimitGuildCooldownUntil = new ConcurrentHashMap<>();
    private final Map<Long, Long> spotifyRateLimitUserCooldownUntil = new ConcurrentHashMap<>();
    private final Map<Long, Long> spotifyPlaylistCooldownByGuild = new ConcurrentHashMap<>();
    private final java.util.LinkedHashMap<String, CachedPlaylistTracks> youtubePlaylistCache =
            new java.util.LinkedHashMap<>(16, 0.75f, true);
    private volatile MusicConfig.Youtube youtubeConfig;
    private volatile MusicConfig.Oauth oauthConfig;
    private final CipherPolicy cipherPolicy;
    private volatile MusicConfig.Spotify spotifyConfig;
    private volatile MusicConfig.Audio audioConfig;
    private volatile AudioUrlSafetyValidator directHttpValidator;
    private volatile int playlistTrackLimit;
    private volatile int spotifyPlaylistMaxTracks;
    private volatile long spotifyPlaylistLoadCooldownMs;
    private final boolean spotifySourceEnabled;
    private final boolean directHttpSourceEnabled;
    private volatile BiConsumer<Long, PlaybackFailure> playbackFailureListener;
    private volatile BiConsumer<Long, MusicDataService.PlaybackEntry> trackStartedListener;
    private volatile LongPredicate autoplayEnabledChecker = guildId -> true;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .build();
    private final YouTubePlaybackPrecheckService youtubePrecheckService =
            new YouTubePlaybackPrecheckService(() -> {
                MusicConfig.Youtube config = youtubeConfig;
                return config == null ? MusicConfig.Youtube.StrictPrecheck.fromLegacy(null) : config.getStrictPrecheck();
            });

    public MusicPlayerService(Path dataDir,
                              LongToIntFunction historyLimitProvider,
                              LongToIntFunction statsRetentionDaysProvider,
                              LongToIntFunction playlistTrackLimitProvider,
                              MusicConfig globalMusicConfig,
                              CipherPolicy cipherPolicy,
                              Function<MusicConfig.Youtube.AuthMode, YoutubeAudioSourceManager> youtubeSourceFactory) {
        this(dataDir,
                historyLimitProvider,
                statsRetentionDaysProvider,
                playlistTrackLimitProvider,
                globalMusicConfig,
                null, cipherPolicy, youtubeSourceFactory);
    }

    @SuppressWarnings("deprecation")
    public MusicPlayerService(Path dataDir,
                              LongToIntFunction historyLimitProvider,
                              LongToIntFunction statsRetentionDaysProvider,
                              LongToIntFunction playlistTrackLimitProvider,
                              MusicConfig globalMusicConfig,
                              Path sqliteDbPath,
                              CipherPolicy cipherPolicy,
                              Function<MusicConfig.Youtube.AuthMode, YoutubeAudioSourceManager> youtubeSourceFactory) {
        this(dataDir,
                historyLimitProvider,
                statsRetentionDaysProvider,
                playlistTrackLimitProvider,
                globalMusicConfig,
                sqliteDbPath,
                SpotifyPlaylistInspector.noOp(), cipherPolicy, youtubeSourceFactory);
    }

    @SuppressWarnings("deprecation")
    public MusicPlayerService(Path dataDir,
                              LongToIntFunction historyLimitProvider,
                              LongToIntFunction statsRetentionDaysProvider,
                              LongToIntFunction playlistTrackLimitProvider,
                              MusicConfig globalMusicConfig,
                              Path sqliteDbPath,
                              SpotifyPlaylistInspector spotifyPlaylistInspector,
                              CipherPolicy cipherPolicy,
                              Function<MusicConfig.Youtube.AuthMode, YoutubeAudioSourceManager> youtubeSourceFactory) {
        this(
                dataDir,
                historyLimitProvider,
                statsRetentionDaysProvider,
                playlistTrackLimitProvider,
                globalMusicConfig,
                sqliteDbPath,
                spotifyPlaylistInspector,
                YouTubePlaybackTrackFactory.youtubeSource(), cipherPolicy, youtubeSourceFactory
        );
    }

    @SuppressWarnings("deprecation")
    public MusicPlayerService(Path dataDir,
                              LongToIntFunction historyLimitProvider,
                              LongToIntFunction statsRetentionDaysProvider,
                              LongToIntFunction playlistTrackLimitProvider,
                              MusicConfig globalMusicConfig,
                              Path sqliteDbPath,
                              SpotifyPlaylistInspector spotifyPlaylistInspector,
                              YouTubePlaybackTrackFactory youtubePlaybackTrackFactory,
                              CipherPolicy cipherPolicy,
                              Function<MusicConfig.Youtube.AuthMode, YoutubeAudioSourceManager> youtubeSourceFactory) {
        this(
                dataDir,
                historyLimitProvider,
                statsRetentionDaysProvider,
                playlistTrackLimitProvider,
                globalMusicConfig,
                sqliteDbPath,
                spotifyPlaylistInspector,
                youtubePlaybackTrackFactory,
                new BilibiliAudioSourceManager(), cipherPolicy, youtubeSourceFactory
        );
    }

    @SuppressWarnings("deprecation")
    public MusicPlayerService(Path dataDir,
                              LongToIntFunction historyLimitProvider,
                              LongToIntFunction statsRetentionDaysProvider,
                              LongToIntFunction playlistTrackLimitProvider,
                              MusicConfig globalMusicConfig,
                              Path sqliteDbPath,
                              SpotifyPlaylistInspector spotifyPlaylistInspector,
                              YouTubePlaybackTrackFactory youtubePlaybackTrackFactory,
                              AudioSourceManager bilibiliSourceManager,
                              CipherPolicy cipherPolicy,
                              Function<MusicConfig.Youtube.AuthMode, YoutubeAudioSourceManager> youtubeSourceFactory) {
        this(dataDir, historyLimitProvider, statsRetentionDaysProvider, playlistTrackLimitProvider, globalMusicConfig,
                sqliteDbPath, spotifyPlaylistInspector, youtubePlaybackTrackFactory, bilibiliSourceManager, cipherPolicy,
                youtubeSourceFactory, new MusicPlaybackMetrics());
    }

    @SuppressWarnings("deprecation")
    public MusicPlayerService(Path dataDir,
                              LongToIntFunction historyLimitProvider,
                              LongToIntFunction statsRetentionDaysProvider,
                              LongToIntFunction playlistTrackLimitProvider,
                              MusicConfig globalMusicConfig,
                              Path sqliteDbPath,
                              SpotifyPlaylistInspector spotifyPlaylistInspector,
                              YouTubePlaybackTrackFactory youtubePlaybackTrackFactory,
                              AudioSourceManager bilibiliSourceManager,
                              CipherPolicy cipherPolicy,
                              Function<MusicConfig.Youtube.AuthMode, YoutubeAudioSourceManager> youtubeSourceFactory,
                              MusicPlaybackMetrics playbackMetrics) {
        this.playbackMetrics = Objects.requireNonNull(playbackMetrics);
        this.cipherPolicy = Objects.requireNonNull(cipherPolicy, "cipherPolicy");
        this.musicDataService = new MusicDataService(
                dataDir,
                historyLimitProvider,
                statsRetentionDaysProvider,
                playlistTrackLimitProvider,
                sqliteDbPath
        );
        this.spotifyPlaylistInspector = spotifyPlaylistInspector == null
                ? SpotifyPlaylistInspector.noOp()
                : spotifyPlaylistInspector;
        this.youtubePlaybackTrackFactory = youtubePlaybackTrackFactory == null
                ? YouTubePlaybackTrackFactory.youtubeSource()
                : youtubePlaybackTrackFactory;
        this.bilibiliSourceManager = bilibiliSourceManager == null
                ? new BilibiliAudioSourceManager()
                : bilibiliSourceManager;
        this.bilibiliSourceLifecycle = this.bilibiliSourceManager instanceof BilibiliSourceLifecycle lifecycle
                ? lifecycle
                : null;
        applyGlobalMusicConfig(globalMusicConfig == null ? MusicConfig.defaultValues() : globalMusicConfig);
        MusicConfig.Audio.Recovery recoveryConfig = audioConfig.getRecovery();
        this.trackRecoveryService = new TrackRecoveryService(
                recoveryConfig.isEnabled(),
                recoveryConfig.getMaxStuckRetries(),
                recoveryConfig.getResumeRewindMillis()
        );
        playerManager = new DefaultAudioPlayerManager();
        playerManager.setTrackStuckThreshold(recoveryConfig.getStuckThresholdMillis());
        updateBilibiliPlaylistLimit();
        playerManager.registerSourceManager(bilibiliSourceManager);
        LOGGER.info("[NoRule] Bilibili audio source registered.");
        YoutubeAuthRuntime youtubeAuth = configureYouTubePoToken(resolveYoutubeAuthentication());
        YoutubeAudioSourceManager youtubeSourceManager = youtubeSourceFactory.apply(youtubeAuth.mode());
        youtubeAuth = configureYouTubeOauth(youtubeSourceManager, youtubeAuth);
        this.effectiveYoutubeAuthMode = youtubeAuth.mode();
        playerManager.registerSourceManager(youtubeSourceManager);
        this.spotifySourceEnabled = registerSpotifySourceIfConfigured();
        AudioSourceManagers.registerLocalSource(playerManager);
        AudioSourceManagers.registerRemoteSources(playerManager,
                com.sedmelluq.discord.lavaplayer.source.youtube.YoutubeAudioSourceManager.class,
                HttpAudioSourceManager.class);
        this.directHttpSourceEnabled = registerDirectHttpSourceIfConfigured();
    }

    public void replaceGuildLimits(LongToIntFunction historyLimitProvider,
                                   LongToIntFunction statsRetentionDaysProvider,
                                   LongToIntFunction playlistTrackLimitProvider) {
        musicDataService.replaceGuildLimits(historyLimitProvider, statsRetentionDaysProvider, playlistTrackLimitProvider);
    }

    public void replaceGlobalMusicConfig(MusicConfig globalMusicConfig) {
        applyGlobalMusicConfig(globalMusicConfig == null ? MusicConfig.defaultValues() : globalMusicConfig);
        MusicConfig.Audio.Recovery recoveryConfig = audioConfig.getRecovery();
        trackRecoveryService.updateConfig(
                recoveryConfig.isEnabled(),
                recoveryConfig.getMaxStuckRetries(),
                recoveryConfig.getResumeRewindMillis()
        );
        playerManager.setTrackStuckThreshold(recoveryConfig.getStuckThresholdMillis());
        updateBilibiliPlaylistLimit();
    }

    private void updateBilibiliPlaylistLimit() {
        int pageCount = Math.max(1, Math.ceilDiv(playlistTrackLimit, 100));
        if (bilibiliSourceLifecycle != null) {
            bilibiliSourceLifecycle.setPlaylistPageCount(pageCount);
        } else if (bilibiliSourceManager instanceof BilibiliAudioSourceManager sourceManager) {
            sourceManager.setPlaylistPageCount(pageCount);
        }
    }

    public void cleanupTransientCaches(long nowMillis) {
        long now = nowMillis <= 0L ? System.currentTimeMillis() : nowMillis;
        spotifyRateLimitGuildCooldownUntil.entrySet().removeIf(entry -> entry.getValue() == null || entry.getValue() <= now);
        spotifyRateLimitUserCooldownUntil.entrySet().removeIf(entry -> entry.getValue() == null || entry.getValue() <= now);
        spotifyPlaylistCooldownByGuild.entrySet().removeIf(entry -> entry.getValue() == null || entry.getValue() <= now);
        synchronized (youtubePlaylistCache) {
            youtubePlaylistCache.values().removeIf(entry -> entry.expiresAtMs <= now);
        }
        youtubePrecheckService.cleanupExpired(Instant.ofEpochMilli(now));
        synchronized (failedYoutubeCandidates) {
            failedYoutubeCandidates.values().removeIf(expiresAt -> expiresAt <= now);
        }
        if (bilibiliSourceLifecycle != null) {
            bilibiliSourceLifecycle.cleanupExpiredMetadata();
        }
        musicManagers.forEach((id, manager) -> {
            try {
                releaseIdlePlayer(id, manager, now);
            } catch (net.dv8tion.jda.api.exceptions.DetachedEntityException detached) {
                // Guild removal owns cleanup. A stale JDA entity must not interrupt other guilds.
                LOGGER.debug("Idle player check skipped for detached guildId={}", id);
            }
        });
        musicDataService.cleanupTransientCaches();
    }

    private void applyGlobalMusicConfig(MusicConfig config) {
        this.youtubeConfig = config.getYoutube();
        this.oauthConfig = config.getOauth();
        this.cipherPolicy.update(config.getCipher().isEnabled());
        this.spotifyConfig = config.getSpotify();
        this.audioConfig = config.getAudio();
        if (bilibiliSourceLifecycle != null) {
            bilibiliSourceLifecycle.updateConfig(config.getBilibili());
        }
        this.directHttpValidator = new AudioUrlSafetyValidator(
                Set.copyOf(this.audioConfig.getDirectHttp().getAllowedHosts()),
                AudioUrlSafetyValidator.systemResolver()
        );
        this.playlistTrackLimit = Math.min(100, Math.max(1, config.getPlaylistTrackLimit()));
        this.spotifyPlaylistMaxTracks = Math.max(1, this.spotifyConfig.getPlaylistMaxTracks());
        this.spotifyPlaylistLoadCooldownMs = Math.max(0L, this.spotifyConfig.getPlaylistLoadCooldownSeconds()) * 1000L;
    }

    private boolean registerDirectHttpSourceIfConfigured() {
        MusicConfig.Audio.DirectHttp config = audioConfig.getDirectHttp();
        if (!config.isEnabled()) {
            LOGGER.info("[NoRule] Direct HTTP audio source disabled.");
            return false;
        }
        if (config.getAllowedHosts().isEmpty()) {
            LOGGER.warn("[NoRule] Direct HTTP audio source requested but allowedHosts is empty; source remains disabled.");
            return false;
        }
        HttpAudioSourceManager sourceManager = new HttpAudioSourceManager();
        sourceManager.configureRequests(existing -> org.apache.http.client.config.RequestConfig.copy(existing)
                .setConnectTimeout(config.getConnectTimeoutMillis())
                .setConnectionRequestTimeout(config.getConnectTimeoutMillis())
                .setSocketTimeout(config.getReadTimeoutMillis())
                .setMaxRedirects(config.getMaxRedirects())
                .build());
        sourceManager.configureBuilder(builder -> builder
                .setDnsResolver(this::resolveSafeDirectHttpHost)
                .setRedirectStrategy(new DefaultRedirectStrategy() {
                    @Override
                    public URI getLocationURI(org.apache.http.HttpRequest request,
                                              org.apache.http.HttpResponse response,
                                              org.apache.http.protocol.HttpContext context) throws ProtocolException {
                        URI destination = super.getLocationURI(request, response, context);
                        AudioUrlSafetyValidator.Validation validation = directHttpValidator.validateStructure(destination);
                        if (!validation.allowed()) {
                            throw new ProtocolException("Unsafe audio redirect blocked: " + validation.status());
                        }
                        return destination;
                    }
                }));
        playerManager.registerSourceManager(sourceManager);
        LOGGER.info("[NoRule] Direct HTTP audio source enabled for {} allowlisted hosts.", config.getAllowedHosts().size());
        return true;
    }

    private InetAddress[] resolveSafeDirectHttpHost(String host) throws UnknownHostException {
        InetAddress[] addresses = InetAddress.getAllByName(host);
        AudioUrlSafetyValidator.Validation validation = directHttpValidator.validateResolvedHost(host, Arrays.asList(addresses));
        if (!validation.allowed()) {
            throw new UnknownHostException("Unsafe audio destination blocked: " + validation.status());
        }
        return addresses;
    }

    private boolean registerSpotifySourceIfConfigured() {
        if (!isSpotifySourceInitializationEnabled()) {
            LOGGER.debug("[NoRule] Spotify source initialization disabled.");
            return false;
        }
        String clientId = firstNonBlank(System.getenv("SPOTIFY_CLIENT_ID"), spotifyConfig.getClientId());
        String clientSecret = firstNonBlank(System.getenv("SPOTIFY_CLIENT_SECRET"), spotifyConfig.getClientSecret());
        String spDc = firstNonBlank(System.getenv("SPOTIFY_SP_DC"), spotifyConfig.getSpDc());
        if (clientId == null || clientSecret == null) {
            LOGGER.warn("[NoRule] Spotify credentials incomplete; using the oEmbed resolver.");
            return false;
        }
        try {
            String countryCode = firstNonBlank(System.getenv("SPOTIFY_COUNTRY_CODE"), spotifyConfig.getCountryCode());
            if (countryCode == null) {
                countryCode = "TW";
            }
            String[] providers = new String[] {"ytsearch:\"%ISRC%\"", "ytsearch:%QUERY%"};
            Class<?> resolverClass = Class.forName("com.github.topi314.lavasrc.mirror.DefaultMirroringAudioTrackResolver");
            Class<?> resolverType = Class.forName("com.github.topi314.lavasrc.mirror.MirroringAudioTrackResolver");
            Object resolver = resolverClass.getConstructor(String[].class).newInstance((Object) providers);
            Class<?> sourceClass = Class.forName("com.github.topi314.lavasrc.spotify.SpotifySourceManager");
            boolean preferAnonymousToken = getBooleanEnvOverride("SPOTIFY_PREFER_ANONYMOUS_TOKEN", spotifyConfig.isPreferAnonymousToken());
            String customTokenEndpoint = normalizeCustomTokenEndpoint(
                    firstNonBlank(System.getenv("SPOTIFY_CUSTOM_TOKEN_ENDPOINT"))
            );
            Object source = createSpotifySourceManager(
                    sourceClass,
                    resolverType,
                    resolver,
                    clientId,
                    clientSecret,
                    spDc == null ? "" : spDc,
                    countryCode,
                    preferAnonymousToken,
                    customTokenEndpoint
            );
            applySpotifyOptions(sourceClass, source);
            playerManager.registerSourceManager((AudioSourceManager) source);
            LOGGER.info("[NoRule] LavaSrc Spotify source registered.");
            return true;
        } catch (Exception ex) {
            LOGGER.warn("[NoRule] Failed to initialize LavaSrc Spotify source, fallback enabled: exception={}", ex.getClass().getSimpleName());
            return false;
        }
    }

    private String normalizeCustomTokenEndpoint(String endpoint) {
        if (endpoint == null) {
            return null;
        }
        String value = endpoint.trim();
        if (value.isBlank()) {
            return null;
        }
        if (value.startsWith("http://") || value.startsWith("https://")) {
            return value;
        }
        LOGGER.warn("[NoRule] Ignoring invalid Spotify customTokenEndpoint (must start with http/https).");
        return null;
    }

    private void applySpotifyOptions(Class<?> sourceClass, Object source) {
        tryInvokeBooleanSetter(sourceClass, source, "setPreferAnonymousToken",
                getBooleanEnvOverride("SPOTIFY_PREFER_ANONYMOUS_TOKEN", spotifyConfig.isPreferAnonymousToken()));
        String customEndpoint = firstNonBlank(System.getenv("SPOTIFY_CUSTOM_TOKEN_ENDPOINT"));
        if (customEndpoint != null) {
            tryInvokeStringSetter(sourceClass, source, "setCustomTokenEndpoint", customEndpoint);
        }
    }

    private Object createSpotifySourceManager(Class<?> sourceClass,
                                              Class<?> resolverType,
                                              Object resolver,
                                              String clientId,
                                              String clientSecret,
                                              String spDc,
                                              String countryCode,
                                              boolean preferAnonymousToken,
                                              String customTokenEndpoint) throws Exception {
        Function<Void, AudioPlayerManager> managerFunction = ignored -> playerManager;
        if (customTokenEndpoint != null && !customTokenEndpoint.isBlank()) {
            try {
                return sourceClass
                        .getConstructor(String.class, String.class, boolean.class, String.class, String.class, String.class, Function.class, resolverType)
                        .newInstance(clientId, clientSecret, preferAnonymousToken, customTokenEndpoint, spDc, countryCode,
                                managerFunction, resolver);
            } catch (NoSuchMethodException ignored) {
            }
        }
        try {
            return sourceClass
                    .getConstructor(String.class, String.class, boolean.class, String.class, String.class, Function.class, resolverType)
                    .newInstance(clientId, clientSecret, preferAnonymousToken, spDc, countryCode, managerFunction, resolver);
        } catch (NoSuchMethodException ignored) {
        }
        try {
            Supplier<AudioPlayerManager> managerSupplier = () -> playerManager;
            return sourceClass
                    .getConstructor(String.class, String.class, boolean.class, String.class, String.class, Supplier.class, resolverType)
                    .newInstance(clientId, clientSecret, preferAnonymousToken, spDc, countryCode, managerSupplier, resolver);
        } catch (NoSuchMethodException ignored) {
        }
        try {
            return sourceClass
                    .getConstructor(String.class, String.class, String.class, String.class, Function.class, resolverType)
                    .newInstance(clientId, clientSecret, spDc, countryCode, managerFunction, resolver);
        } catch (NoSuchMethodException ignored) {
            Supplier<AudioPlayerManager> managerSupplier = () -> playerManager;
            return sourceClass
                    .getConstructor(String.class, String.class, String.class, String.class, Supplier.class, resolverType)
                    .newInstance(clientId, clientSecret, spDc, countryCode, managerSupplier, resolver);
        }
    }

    private boolean getBooleanEnvOverride(String envName, boolean fallback) {
        String value = firstNonBlank(System.getenv(envName));
        return value == null ? fallback : isTruthy(value);
    }

    private boolean isSpotifySourceInitializationEnabled() {
        return getBooleanEnvOverride("SPOTIFY_ENABLED", spotifyConfig.isEnabled());
    }

    private void tryInvokeBooleanSetter(Class<?> type, Object instance, String methodName, boolean value) {
        try {
            type.getMethod(methodName, boolean.class).invoke(instance, value);
        } catch (Exception ignored) {
        }
    }

    private void tryInvokeStringSetter(Class<?> type, Object instance, String methodName, String value) {
        try {
            type.getMethod(methodName, String.class).invoke(instance, value);
        } catch (Exception ignored) {
        }
    }

    private YoutubeAuthRuntime resolveYoutubeAuthentication() {
        String configuredMode = firstNonBlank(System.getenv("YOUTUBE_AUTH_MODE"));
        MusicConfig.Youtube.AuthMode mode = configuredMode == null
                ? (getBooleanEnvOverride("YOUTUBE_OAUTH_ENABLED", oauthConfig.isEnabled())
                        ? MusicConfig.Youtube.AuthMode.OAUTH
                        : MusicConfig.Youtube.AuthMode.NONE)
                : parseYoutubeAuthMode(configuredMode);
        boolean strict = getBooleanEnvOverride("YOUTUBE_STRICT_AUTH_CONFIG", false);
        String poToken = firstNonBlank(
                System.getenv("YOUTUBE_PO_TOKEN"),
                System.getenv("YOUTUBE_POTOKEN")
        );
        String visitorData = firstNonBlank(
                System.getenv("YOUTUBE_VISITOR_DATA"),
                System.getenv("YOUTUBE_VISITORDATA")
        );
        String oauthRefreshToken = firstNonBlank(
                System.getenv("YOUTUBE_OAUTH_REFRESH_TOKEN"),
                System.getenv("YOUTUBE_REFRESH_TOKEN"),
                oauthConfig.getRefreshToken()
        );
        if (mode == MusicConfig.Youtube.AuthMode.POT && (poToken == null || visitorData == null)) {
            return invalidYoutubeAuthentication(
                    strict,
                    "YouTube POT authentication disabled: required credentials are missing."
            );
        }
        if (mode == MusicConfig.Youtube.AuthMode.OAUTH && oauthRefreshToken == null) {
            return invalidYoutubeAuthentication(
                    strict,
                    "YouTube OAuth authentication disabled: refresh token is missing."
            );
        }
        YoutubeAuthRuntime runtime = new YoutubeAuthRuntime(mode, strict, poToken, visitorData, oauthRefreshToken);
        logYoutubeAuthentication(runtime);
        return runtime;
    }

    private YoutubeAuthRuntime configureYouTubePoToken(YoutubeAuthRuntime auth) {
        if (auth.mode() != MusicConfig.Youtube.AuthMode.POT) {
            return auth;
        }
        try {
            Web.setPoTokenAndVisitorData(auth.poToken(), auth.visitorData());
            return auth;
        } catch (RuntimeException failure) {
            if (auth.strict()) {
                throw new IllegalStateException("YouTube POT authentication initialization failed.", failure);
            }
            LOGGER.warn("[NoRule] YouTube POT authentication disabled: initialization failed.");
            LOGGER.debug("YouTube POT initialization failure: exception={}", failure.getClass().getName());
            YoutubeAuthRuntime fallback = YoutubeAuthRuntime.none(false);
            logYoutubeAuthentication(fallback);
            return fallback;
        }
    }

    private YoutubeAuthRuntime configureYouTubeOauth(YoutubeAudioSourceManager youtubeSourceManager,
                                                     YoutubeAuthRuntime auth) {
        if (auth.mode() != MusicConfig.Youtube.AuthMode.OAUTH) {
            return auth;
        }
        try {
            youtubeSourceManager.useOauth2(auth.oauthRefreshToken(), true);
            return auth;
        } catch (RuntimeException failure) {
            if (auth.strict()) {
                throw new IllegalStateException("YouTube OAuth authentication initialization failed.", failure);
            }
            LOGGER.warn("[NoRule] YouTube OAuth authentication disabled: initialization failed.");
            LOGGER.debug("YouTube OAuth initialization failure: exception={}", failure.getClass().getName());
            YoutubeAuthRuntime fallback = YoutubeAuthRuntime.none(false);
            logYoutubeAuthentication(fallback);
            return fallback;
        }
    }

    private YoutubeAuthRuntime invalidYoutubeAuthentication(boolean strict, String message) {
        if (strict) {
            throw new IllegalStateException(message);
        }
        LOGGER.warn("[NoRule] {}", message);
        YoutubeAuthRuntime fallback = YoutubeAuthRuntime.none(false);
        logYoutubeAuthentication(fallback);
        return fallback;
    }

    private MusicConfig.Youtube.AuthMode parseYoutubeAuthMode(String value) {
        if (value == null || value.isBlank()) {
            return MusicConfig.Youtube.AuthMode.NONE;
        }
        try {
            return MusicConfig.Youtube.AuthMode.valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException failure) {
            LOGGER.warn("[NoRule] Invalid YouTube authentication mode; falling back to NONE.");
            return MusicConfig.Youtube.AuthMode.NONE;
        }
    }

    private void logYoutubeAuthentication(YoutubeAuthRuntime auth) {
        LOGGER.info(
                "[NoRule] YouTube authentication: mode={} tokenConfigured={} visitorDataConfigured={}",
                auth.mode(),
                auth.mode() == MusicConfig.Youtube.AuthMode.POT
                        ? auth.poToken() != null
                        : auth.oauthRefreshToken() != null,
                auth.visitorData() != null
        );
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    private boolean isTruthy(String value) {
        if (value == null) {
            return false;
        }
        String normalized = value.trim().toLowerCase();
        return normalized.equals("true") || normalized.equals("1") || normalized.equals("yes") || normalized.equals("on");
    }

    public void reloadData() {
        musicDataService.reloadAll();
        for (Map.Entry<Long, GuildMusicManager> entry : musicManagers.entrySet()) {
            GuildMusicManager manager = entry.getValue();
            if (manager != null) {
                manager.getPlayer().setVolume(musicDataService.getVolume(entry.getKey()));
                applyPlaybackSpeedFilter(manager, musicDataService.getPlaybackSpeed(entry.getKey()));
            }
        }
    }

    public void reloadGuildData(long guildId) {
        musicDataService.reload(guildId);
    }

    public int clearPlayHistoryByRetentionMillis(long retentionMillis) {
        return musicDataService.clearPlayHistoryByRetentionMillis(retentionMillis);
    }

    public GuildMusicManager getGuildMusicManager(Guild guild) {
        long guildId = guild.getIdLong();
        synchronized (playerLifecycle) {
            idlePlayers.remove(guildId);
            if (stoppingPlayback) throw new IllegalStateException("Music playback is shutting down");
            return musicManagers.computeIfAbsent(guildId, id -> createGuildMusicManager(guild, id));
        }
    }

    private void releaseIdlePlayer(long id, GuildMusicManager manager, long now) {
        var scheduler = manager.getScheduler();
        synchronized (scheduler) {
            synchronized (playerLifecycle) {
                if (stoppingPlayback || musicManagers.get(id) != manager) return;
                if (manager.isConnected() || !scheduler.isIdle(scheduler.getPlaybackGeneration())
                        || !"OFF".equals(scheduler.getRepeatModeName()) || manager.getPlayer().isPaused()
                        || pendingPlaybackLoads.containsKey(id) || playlistLoads.hasPending(id)
                        || deferredAutoplaySeeds.containsKey(id) || trackRecoveryService.isRecoveryInProgress(id)) {
                    idlePlayers.remove(id);
                    return;
                }
                long since = idlePlayers.computeIfAbsent(id, ignored -> now);
                if (now - since < IDLE_PLAYER_MILLIS) return;
                idlePlayers.remove(id);
                if (!musicManagers.remove(id, manager)) return;
            }
            // Keep guild data, panel listeners and settings. close detaches only our own handler.
            manager.close();
        }
    }

    private GuildMusicManager createGuildMusicManager(Guild guild, long id) {
        if (guild.isDetached()) throw new net.dv8tion.jda.api.exceptions.DetachedEntityException();
        var audio = guild.getAudioManager();
        GuildMusicManager manager = new GuildMusicManager(
                playerManager,
                () -> notifyStateChanged(id),
                endedTrack -> handleQueueExhausted(id, endedTrack),
                startedTrack -> handleTrackStarted(id, startedTrack),
                finishedTrack -> handleTrackFinished(id, finishedTrack),
                (track, exception) -> handleTrackException(id, track, exception),
                (track, thresholdMs) -> handleTrackStuck(id, track, thresholdMs),
                () -> audio.getConnectedChannel() != null,
                handler -> {
                    synchronized (playerLifecycle) {
                        if (audio.getSendingHandler() == handler) audio.setSendingHandler(null);
                    }
                }
        );
        manager.getScheduler().setGuildId(id);
        manager.getScheduler().setStateChangeListener(reason -> notifyStateChanged(id, reason));
        manager.getScheduler().setDiagnosticFrameListener(track -> confirmDiagnosticPlayback(id, track));
        manager.getScheduler().setRecoveryFrameListener(track -> {
            TrackLoadContext context = readContext(track);
            LOGGER.info("[NoRule] Recovery audio frame observed: guildId={} videoId={} correlationId={} attempt={} stage=AUDIO_FRAME",
                    id, youtubeVideoId(track), context == null ? "-" : context.correlationId(),
                    context == null ? 0 : context.recoveryAttempts());
            clearAutoplayNotice(id);
            notifyStateChanged(id, MusicStateChange.RECOVERY);
        });
        manager.getPlayer().setVolume(musicDataService.getVolume(id));
        applyPlaybackSpeedFilter(manager, musicDataService.getPlaybackSpeed(id));
        audio.setSendingHandler(manager.getSendHandler());
        return manager;
    }

    public void setAutoplayEnabledChecker(LongPredicate autoplayEnabledChecker) {
        this.autoplayEnabledChecker = autoplayEnabledChecker == null ? (id -> true) : autoplayEnabledChecker;
    }

    private volatile Consumer<MusicDiagnostics.Event> diagnosticsListener = ignored -> {};
    private final Map<Long, MusicDiagnostics.Error> diagnosticErrors = new ConcurrentHashMap<>();
    private volatile java.util.function.LongFunction<java.util.List<MusicDiagnostics.Timer>> leaveTimers = ignored -> null;

    public void setDiagnosticsListener(Consumer<MusicDiagnostics.Event> listener) { diagnosticsListener = listener; }
    public void setDiagnosticLeaveTimers(java.util.function.LongFunction<java.util.List<MusicDiagnostics.Timer>> timers) { leaveTimers = timers; }
    public java.util.List<MusicDiagnostics.Timer> diagnosticLeaveTimers(long guildId) { return leaveTimers.apply(guildId); }

    public synchronized Runnable bindAutoLeaveDiagnostics(
            java.util.function.LongFunction<java.util.List<MusicDiagnostics.Timer>> timers,
            java.util.function.LongFunction<MusicDiagnostics.AutoLeave> diagnostics) {
        setDiagnosticLeaveTimers(timers);
        setAutoLeaveDiagnostics(diagnostics);
        return () -> {
            synchronized (this) {
                if (leaveTimers == timers) leaveTimers = ignored -> null;
                if (autoLeaveDiagnostics == diagnostics) autoLeaveDiagnostics = NO_AUTO_LEAVE_DIAGNOSTICS;
            }
        };
    }
    private static final java.util.function.LongFunction<MusicDiagnostics.AutoLeave> NO_AUTO_LEAVE_DIAGNOSTICS =
            ignored -> new MusicDiagnostics.AutoLeave("MONITOR_NOT_INITIALIZED", null);
    private volatile java.util.function.LongFunction<MusicDiagnostics.AutoLeave> autoLeaveDiagnostics = NO_AUTO_LEAVE_DIAGNOSTICS;
    public void setAutoLeaveDiagnostics(java.util.function.LongFunction<MusicDiagnostics.AutoLeave> diagnostics) {
        autoLeaveDiagnostics = diagnostics;
    }
    public MusicDiagnostics.AutoLeave diagnosticAutoLeave(long guildId) { return autoLeaveDiagnostics.apply(guildId); }
    public MusicDiagnostics.Error diagnosticError(long guildId) { return diagnosticErrors.get(guildId); }
    public MusicDiagnostics.Event recordDiagnosticRequest(long guildId, Long channelId, Long requesterId, String source, String outcome) {
        var event = new MusicDiagnostics.Event(guildId, "REQUEST", java.time.Instant.now(), channelId,
                requesterId, source, null, null, outcome);
        publishDiagnostic(event);
        return event;
    }
    public void completeDiagnosticRequest(MusicDiagnostics.Event request, String outcome) {
        if (request != null) publishDiagnostic(new MusicDiagnostics.Event(request.guildId(), request.kind(), request.at(),
                request.channelId(), request.requesterId(), request.source(), null, null, outcome));
    }
    private void publishDiagnostic(MusicDiagnostics.Event event) {
        try { diagnosticsListener.accept(event); }
        catch (RuntimeException failure) { LOGGER.warn("Music diagnostic event delivery failed: guildId={}", event.guildId()); }
    }
    private void confirmDiagnosticPlayback(long guildId, AudioTrack track) {
        TrackLoadContext trace = readContext(track);
        if (trace != null && trace.observation() != null) {
            var observed = trace.observation();
            var backend = observed.backend() == null ? playbackBackend(track) : observed.backend();
            observed.audioFrame(backend);
            if (backend == Backend.COMPANION) youtubePlaybackTrackFactory.audioFrame(guildId, track);
            if (backend == Backend.BILIBILI_CDN || backend == Backend.COMPANION) {
                playbackMetrics.observe(backend, MusicPlaybackMetrics.Stage.CDN, null, guildId);
            }
            LOGGER.debug("event=MUSIC_AUDIO_FRAME requestId={} correlationId={} guildId={} actualBackend={}",
                    trace.requestId(), trace.correlationId(), guildId, backend);
        }
        TrackLoadContext context = readContext(track);
        String url = MusicDiagnostics.publicSongUrl(context == null ? null : context.originalInput());
        if (url == null) url = MusicDiagnostics.publicSongUrl(track.getInfo().uri);
        publishDiagnostic(new MusicDiagnostics.Event(guildId, "START", java.time.Instant.now(), null,
                context == null ? null : context.requesterId(), context == null ? "unknown" : context.sourceName(),
                trackTitle(track), url, "AUDIO_FRAME_CONFIRMED"));
    }
    /** Never creates a manager, installs a send handler, loads tracks, or notifies listeners. */
    public MusicDiagnostics.Playback diagnosticPlayback(long guildId) {
        GuildMusicManager manager = musicManagers.get(guildId);
        if (manager == null) return new MusicDiagnostics.Playback("UNINITIALIZED", null, 0, 0, false, null, null, 0);
        AudioPlayer player = manager.getPlayer();
        AudioTrack track = player.getPlayingTrack();
        var loads = pendingPlaybackLoads.get(guildId);
        boolean loading = (loads != null && !loads.isEmpty()) || playlistLoads.hasPending(guildId)
                || trackRecoveryService.isRecoveryInProgress(guildId);
        String state = track == null ? (loading ? "LOADING" : "IDLE")
                : trackRecoveryService.isRecoveryInProgress(guildId) ? "LOADING" : player.isPaused() ? "PAUSED"
                : track.getState() == com.sedmelluq.discord.lavaplayer.track.AudioTrackState.LOADING ? "LOADING"
                : track.getState() == com.sedmelluq.discord.lavaplayer.track.AudioTrackState.FINISHED ? "IDLE" : "PLAYING";
        return new MusicDiagnostics.Playback(state, track == null ? null : trackTitle(track),
                track == null ? 0 : Math.max(0, track.getPosition()), track == null ? 0 : track.getDuration(),
                track != null && track.getInfo().isStream, player.getVolume(), manager.getScheduler().getRepeatModeName(),
                manager.getScheduler().snapshotQueue().size());
    }

    public void setPlaybackFailureListener(BiConsumer<Long, PlaybackFailure> playbackFailureListener) {
        this.playbackFailureListener = playbackFailureListener;
    }

    public void setTrackStartedListener(BiConsumer<Long, MusicDataService.PlaybackEntry> listener) {
        this.trackStartedListener = listener;
    }

    /** Additional runtime subscribers; leaves the existing per-guild panel subscriber intact. */
    public Runnable addStateChangeListener(BiConsumer<Long, MusicStateChange> listener) {
        stateChangeListeners.add(listener);
        return () -> stateChangeListeners.remove(listener);
    }

    public boolean isPlaybackTransitioning(Guild guild) {
        var manager = musicManagers.get(guild.getIdLong());
        if (manager != null && manager.getScheduler().isPreparing()) return true;
        var loads = pendingPlaybackLoads.get(guild.getIdLong());
        return (loads != null && !loads.isEmpty()) || playlistLoads.hasPending(guild.getIdLong())
                || trackRecoveryService.isRecoveryInProgress(guild.getIdLong());
    }

    /** Read-only view of the existing playlist jobs; panel pacing never waits for metadata. */
    public boolean isPlaylistLoading(long guildId) {
        return playlistLoads.hasPending(guildId);
    }

    private PlaybackLoad beginPlaybackLoad(long guildId, LoadProgress progress) {
        var token = new PlaybackLoad(progress);
        pendingPlaybackLoads.compute(guildId, (id, loads) -> {
            if (loads == null) loads = ConcurrentHashMap.newKeySet();
            loads.add(token);
            return loads;
        });
        notifyStateChanged(guildId, progress != null && progress.context != null
                ? MusicStateChange.BATCH_PROGRESS : MusicStateChange.STATE_CHANGED);
        return token;
    }

    private void endPlaybackLoad(long guildId, PlaybackLoad token, boolean playlistEntry) {
        pendingPlaybackLoads.computeIfPresent(guildId, (id, loads) -> {
            loads.remove(token);
            return loads.isEmpty() ? null : loads;
        });
        notifyStateChanged(guildId, playlistEntry ? MusicStateChange.BATCH_PROGRESS : MusicStateChange.STATE_CHANGED);
    }

    private boolean isPlaybackLoadCurrent(long guildId, PlaybackLoad token) {
        var loads = pendingPlaybackLoads.get(guildId);
        return loads != null && loads.contains(token);
    }

    private void submitLoad(long guildId, GuildMusicManager manager, String identifier, String source,
                            AudioLoadResultHandler handler) {
        submitLoad(guildId, manager, identifier, source, () -> true, handler);
    }

    private void submitLoad(long guildId, GuildMusicManager manager, String identifier, String source,
                            java.util.function.BooleanSupplier current, AudioLoadResultHandler handler) {
        submitLoad(guildId, manager, identifier, source, null, current, handler);
    }

    private void submitLoad(long guildId, GuildMusicManager manager, String identifier, String source,
                            Request observation, java.util.function.BooleanSupplier current, AudioLoadResultHandler handler) {
        BiConsumer<String, AudioLoadResultHandler> start = (requestId, callback) -> {
            if (!current.getAsBoolean()) { callback.noMatches(); return; }
            String correlation = observation == null ? requestId : observation.correlationId();
            if (bilibiliSourceLifecycle != null && BilibiliVideoIdentifier.isBilibiliInput(identifier))
                bilibiliSourceLifecycle.traceNextLoad(identifier, "loadRequestId=" + requestId + " correlationId=" + correlation
                        + " guildId=" + guildId + " source=" + source);
            String tracedIdentifier = identifier;
            var youtube = playerManager.source(YoutubeAudioSourceManager.class);
            if (youtube instanceof SourceLoadTracing tracing) tracedIdentifier = tracing.traceLoad(identifier, guildId, correlation, source, observation);
            if (manager == null) playerManager.loadItem(tracedIdentifier, callback);
            else playerManager.loadItemOrdered(manager, tracedIdentifier, callback);
        };
        if (BilibiliVideoIdentifier.isBilibiliInput(identifier)) {
            bilibiliLoads.submitTraced(guildId, source, source.startsWith("PLAYLIST") || "AUTOPLAY".equals(source),
                    () -> bilibiliSourceLifecycle == null ? 0L : bilibiliSourceLifecycle.nextRedirectDelayMillis(identifier), start, handler);
        } else start.accept(java.util.UUID.randomUUID().toString(), handler);
    }

    private void loadPlaybackItem(long guildId, GuildMusicManager manager, String identifier, String source,
                                  LoadProgress progress, AudioLoadResultHandler handler) {
        PlaybackLoad token = beginPlaybackLoad(guildId, progress);
        Consumer<Runnable> commit = action -> {
            Runnable guarded = () -> {
                synchronized (manager.getScheduler()) {
                    if (isPlaybackLoadCurrent(guildId, token)) action.run();
                }
            };
            if (progress != null && progress.context != null) progress.context.commit().accept(guarded);
            else guarded.run();
        };
        if (progress != null) progress.commit = commit;
        Consumer<Runnable> deliver = action -> {
            if (isPlaybackLoadCurrent(guildId, token) && (progress == null || progress.context == null
                    || progress.context.isCurrent().getAsBoolean())) action.run();
            else token.cancelObservation();
        };
        try {
            submitLoad(guildId, manager, identifier, source,
                    progress == null ? null : progress.observation,
                    () -> isPlaybackLoadCurrent(guildId, token) && (progress == null || progress.context == null
                            || progress.context.isCurrent().getAsBoolean()), new AudioLoadResultHandler() {
                @Override
                public void trackLoaded(AudioTrack track) {
                    try {
                        deliver.accept(() -> handler.trackLoaded(track));
                    } finally {
                        endPlaybackLoad(guildId, token, progress != null && progress.context != null);
                    }
                }
                @Override
                public void playlistLoaded(AudioPlaylist playlist) {
                    try {
                        deliver.accept(() -> handler.playlistLoaded(playlist));
                    } finally {
                        endPlaybackLoad(guildId, token, progress != null && progress.context != null);
                    }
                }
                @Override
                public void noMatches() {
                    try {
                        deliver.accept(handler::noMatches);
                    } finally {
                        endPlaybackLoad(guildId, token, progress != null && progress.context != null);
                    }
                }
                @Override
                public void loadFailed(FriendlyException error) {
                    try {
                        deliver.accept(() -> {
                            diagnosticErrors.put(guildId, new MusicDiagnostics.Error(java.time.Instant.now(), "LOAD_FAILED",
                                    YOUTUBE_FAILURE_CLASSIFIER.isYoutubeSourceFailure(error)
                                            ? YOUTUBE_FAILURE_CLASSIFIER.classify(error).category().name()
                                            : FAILURE_CLASSIFIER.classify(error).name()));
                            handler.loadFailed(error);
                        });
                    } finally {
                        endPlaybackLoad(guildId, token, progress != null && progress.context != null);
                    }
                }
            });
        } catch (RuntimeException error) {
            endPlaybackLoad(guildId, token, progress != null && progress.context != null);
            if (progress != null && progress.observation != null) progress.observation.failure();
            throw error;
        }
    }

    public void setGuildStateListener(long guildId, Runnable listener) {
        setGuildStateChangeListener(guildId, listener == null ? null : ignored -> listener.run());
    }

    public void setGuildStateChangeListener(long guildId, Consumer<MusicStateChange> listener) {
        if (listener == null) {
            guildStateListeners.remove(guildId);
        } else {
            guildStateListeners.put(guildId, listener);
        }
    }

    public void rememberCommandChannel(long guildId, long channelId) {
        lastCommandChannelByGuild.put(guildId, channelId);
    }

    public Long getLastCommandChannelId(long guildId) {
        return lastCommandChannelByGuild.get(guildId);
    }

    public String getAutoplayNotice(long guildId) {
        return autoplayNoticeByGuild.get(guildId);
    }

    public void clearAutoplayNotice(long guildId) {
        autoplayNoticeByGuild.remove(guildId);
    }

    public void joinChannel(Guild guild, AudioChannel channel) {
        guild.getAudioManager().openAudioConnection(channel);
        notifyStateChanged(guild.getIdLong());
    }

    public void leaveChannel(Guild guild) {
        cancelLoads(guild.getIdLong());
        GuildMusicManager manager = musicManagers.get(guild.getIdLong());
        trackRecoveryService.cancel(guild.getIdLong());
        if (manager != null) {
            manager.getScheduler().invalidatePlaybackGeneration();
        }
        musicDataService.resetPlaybackSpeed(guild.getIdLong());
        guild.getAudioManager().closeAudioConnection();
        notifyStateChanged(guild.getIdLong());
    }

    public void loadAndPlay(Guild guild, MessageChannel channel, String input) {
        loadAndPlay(guild, message -> channel.sendMessage(message).queue(), input, null, null);
    }

    public void loadAndPlay(Guild guild, Consumer<String> messageSender, String input) {
        loadAndPlay(guild, messageSender, input, null, null);
    }

    public void loadAndPlay(Guild guild, Consumer<String> messageSender, String input, Long requesterId, String requesterName) {
        loadAndPlay(guild, messageSender, input, requesterId, requesterName, "USER_PLAY");
    }

    public void loadAndPlay(Guild guild, Consumer<String> messageSender, String input, Long requesterId,
                            String requesterName, String requestSource) {
        GuildMusicManager guildMusicManager = getGuildMusicManager(guild);
        clearAutoplayNotice(guild.getIdLong());
        resumeIfPaused(guildMusicManager.getPlayer(), guild.getIdLong());
        String normalizedInput = normalizeRepeatedSpotifyUrl(AudioInputNormalizer.extractFirstHttpUrlOrQuery(input));
        AudioInputClassifier.Classification classification = inputClassifier.classify(normalizedInput);
        ResolvedInput resolvedInput = resolveInput(normalizedInput, classification);
        String identifier = resolvedInput.isUrl ? resolvedInput.identifier : YT_SEARCH_PREFIX + resolvedInput.identifier;
        load(guild.getIdLong(), guildMusicManager, messageSender, normalizedInput, identifier,
                resolvedInput.sourceLabel, true, requesterId, requesterName, 0, null,
                new LoadProgress(null, requestSource));
    }

    public void searchTopTracks(String query, int limit, Consumer<List<AudioTrack>> onSuccess, Consumer<String> onError) {
        String trimmed = query == null ? "" : query.trim();
        if (trimmed.isBlank()) {
            onSuccess.accept(List.of());
            return;
        }
        String identifier = YT_SEARCH_PREFIX + trimmed;
        playerManager.loadItem(identifier, new AudioLoadResultHandler() {
            @Override
            public void trackLoaded(AudioTrack track) {
                onSuccess.accept(isFailedYoutubeCandidate(track) ? List.of() : List.of(track));
            }

            @Override
            public void playlistLoaded(AudioPlaylist playlist) {
                if (playlist.getTracks().isEmpty()) {
                    onSuccess.accept(List.of());
                    return;
                }
                int max = Math.max(1, Math.min(10, limit));
                onSuccess.accept(playlist.getTracks().stream()
                        .filter(track -> !isFailedYoutubeCandidate(track)).limit(max).toList());
            }

            @Override
            public void noMatches() {
                onSuccess.accept(List.of());
            }

            @Override
            public void loadFailed(FriendlyException exception) {
                YoutubeFailureReport youtubeFailure = YOUTUBE_FAILURE_CLASSIFIER.classify(exception);
                logYoutubeFailure("search-load", 0L, null, "-", youtubeFailure, exception);
                onError.accept(youtubeFailure.errorKey());
            }
        });
    }

    public void queueTrackByIdentifier(Guild guild, String identifier, String sourceLabel, Consumer<String> messageSender) {
        queueTrackByIdentifier(guild, identifier, sourceLabel, messageSender, null, null);
    }

    public void queueTrackByIdentifier(Guild guild,
                                       String identifier,
                                       String sourceLabel,
                                       Consumer<String> messageSender,
                                       Long requesterId,
                                       String requesterName) {
        GuildMusicManager guildMusicManager = getGuildMusicManager(guild);
        clearAutoplayNotice(guild.getIdLong());
        resumeIfPaused(guildMusicManager.getPlayer(), guild.getIdLong());
        load(guild.getIdLong(), guildMusicManager, messageSender, identifier, identifier, sourceLabel, false, requesterId, requesterName, 0);
    }

    public boolean isUrlLikeInput(String input) {
        return inputClassifier.classify(AudioInputNormalizer.extractFirstHttpUrlOrQuery(input)).isUrlLike();
    }

    private void load(long guildId,
                      GuildMusicManager guildMusicManager,
                      Consumer<String> messageSender,
                      String userInput,
                      String identifier,
                      String sourceLabel,
                      boolean allowFallback,
                      Long requesterId,
                      String requesterName,
                      int spotifyRateLimitRetryAttempt) {
        load(guildId, guildMusicManager, messageSender, userInput, identifier, sourceLabel, allowFallback,
                requesterId, requesterName, spotifyRateLimitRetryAttempt, null);
    }

    private void load(long guildId,
                      GuildMusicManager guildMusicManager,
                      Consumer<String> messageSender,
                      String userInput,
                      String identifier,
                      String sourceLabel,
                      boolean allowFallback,
                      Long requesterId,
                      String requesterName,
                      int spotifyRateLimitRetryAttempt,
                      SpotifyPlaylistInspector.Inspection spotifyPlaylistInspection) {
        load(guildId, guildMusicManager, messageSender, userInput, identifier, sourceLabel, allowFallback,
                requesterId, requesterName, spotifyRateLimitRetryAttempt, spotifyPlaylistInspection,
                new LoadProgress(null, "USER_PLAY"));
    }

    private void load(long guildId, GuildMusicManager guildMusicManager, Consumer<String> messageSender,
                      String userInput, String identifier, String sourceLabel, boolean allowFallback,
                      Long requesterId, String requesterName, int spotifyRateLimitRetryAttempt,
                      SpotifyPlaylistInspector.Inspection spotifyPlaylistInspection, LoadProgress progress) {
        if (progress.observation == null) {
            var entry = progress.context;
            Source media = progress.mediaSource == null ? requestSource(sourceLabel, userInput) : progress.mediaSource;
            progress.observation = playbackMetrics.begin(media, guildId, entry == null ? null : entry.requestId(),
                    requestOrigin(progress.source), entry == null ? null : entry.batchId(),
                    entry == null ? null : entry.batchId() + ":" + entry.index());
        }
        var observation = progress.observation;
        var metadataBackend = metadataBackend(observation.source(), identifier);
        Consumer<String> reply = message -> {
            if (progress.queued == 0) {
                observation.metadata(metadataBackend, progress.loaded != 0);
                observation.failure();
            }
            messageSender.accept(message);
        };
        String inputError = validateInputForLoad(userInput);
        if (inputError != null) {
            reply.accept("LOAD_FAILED:" + inputError);
            return;
        }
        if (isSpotifyPlaylistUrl(userInput) && spotifyPlaylistLoadCooldownMs > 0L) {
            long now = System.currentTimeMillis();
            Long cooldownUntil = spotifyPlaylistCooldownByGuild.get(guildId);
            if (cooldownUntil != null && cooldownUntil > now) {
                reply.accept("LOAD_FAILED:" + SPOTIFY_PLAYLIST_COOLDOWN_ERROR_KEY);
                return;
            }
        }
        if (looksLikeSpotifyUrl(userInput)) {
            long now = System.currentTimeMillis();
            Long guildLimitedUntil = spotifyRateLimitGuildCooldownUntil.get(guildId);
            if (guildLimitedUntil != null && guildLimitedUntil > now) {
                reply.accept("LOAD_FAILED:" + SPOTIFY_RATE_LIMIT_ERROR_KEY);
                return;
            }
            if (requesterId != null) {
                Long userLimitedUntil = spotifyRateLimitUserCooldownUntil.get(requesterId);
                if (userLimitedUntil != null && userLimitedUntil > now) {
                    reply.accept("LOAD_FAILED:" + SPOTIFY_RATE_LIMIT_ERROR_KEY);
                    return;
                }
            }
        }
        if (spotifySourceEnabled && isSpotifyPlaylistUrl(userInput) && spotifyPlaylistInspection == null) {
            inspectSpotifyPlaylistThenLoad(
                    guildId,
                    guildMusicManager,
                    reply,
                    userInput,
                    identifier,
                    sourceLabel,
                    allowFallback,
                    requesterId,
                    requesterName,
                    spotifyRateLimitRetryAttempt, progress
            );
            return;
        }
        if (isYouTubePlaylistUrl(userInput)) {
            List<AudioTrack> cachedTracks = getCachedYoutubePlaylistTracks(userInput);
            if (!cachedTracks.isEmpty()) {
                List<AudioTrack> limited = cachedTracks.stream().limit(playlistTrackLimit).toList();
                if (!limited.isEmpty()) observation.metadata(null, true);
                if (progress != null && !limited.isEmpty()) progress.markLoaded();
                AudioTrack firstQueued = enqueuePlaylistTracksBatched(
                        guildMusicManager, limited, sourceLabel, requesterId, requesterName, userInput, identifier, progress);
                reply.accept(firstQueued == null
                        ? "LOAD_FAILED:" + YOUTUBE_PRECHECK_BLOCKED_ERROR_KEY
                        : firstQueued.getInfo().title);
                return;
            }
        }
        loadPlaybackItem(guildId, guildMusicManager, identifier,
                progress == null ? "USER_PLAY userId=" + requesterId : progress.source
                        + (progress.context == null ? "" : " batchId=" + progress.context.batchId()
                        + " requestId=" + progress.context.requestId()) + " userId=" + requesterId, progress, new AudioLoadResultHandler() {
            @Override
            public void trackLoaded(AudioTrack track) {
                observation.metadata(metadataBackend, true);
                if (progress != null) progress.markLoaded();
                if (progress != null && progress.context != null && requiresYoutubePlayback(track)
                        && !youtubePlaybackAvailable(guildId)) {
                    observation.error(Backend.valueOf(youtubePlaybackTrackFactory.backend().name()),
                            Stage.STREAM, YoutubeFailureCategory.SOURCE_COOLDOWN.name(), false);
                    reply.accept("LOAD_FAILED:YOUTUBE_SOURCE_COOLDOWN");
                    return;
                }
                YouTubePlaybackPrecheckResult precheck = precheckTrack(track, sourceLabel);
                if (!precheck.allowsQueue()) {
                    reply.accept("LOAD_FAILED:" + mapYouTubePrecheckFailure(precheck));
                    return;
                }
                commitLoad(progress, () -> {
                    applyTrackMetadata(track, sourceLabel, requesterId, requesterName, userInput, identifier);
                    queuePlaybackTrack(guildMusicManager, track, progress);
                    if (progress != null) progress.markQueued();
                    reply.accept(track.getInfo().title);
                });
            }

            @Override
            public void playlistLoaded(AudioPlaylist playlist) {
                if (!playlist.getTracks().isEmpty()) observation.metadata(metadataBackend, true);
                if (progress != null && !playlist.getTracks().isEmpty()) progress.markLoaded();
                if (playlist.getTracks().isEmpty()) {
                    reply.accept("NO_MATCH");
                    return;
                }
                if (isSpotifyPlaylistUrl(userInput) && spotifyPlaylistLoadCooldownMs > 0L) {
                    spotifyPlaylistCooldownByGuild.put(guildId, System.currentTimeMillis() + spotifyPlaylistLoadCooldownMs);
                }
                if (isSpotifyPlaylistUrl(userInput)) {
                    int limit = Math.min(spotifyPlaylistMaxTracks, playlist.getTracks().size());
                    commitLoad(progress, () -> {
                        for (int i = 0; i < limit; i++) {
                            AudioTrack track = playlist.getTracks().get(i);
                            applyTrackMetadata(track, sourceLabel, requesterId, requesterName, userInput, identifier);
                            queuePlaybackTrack(guildMusicManager, track, progress);
                            if (progress != null) progress.markQueued();
                        }
                        reply.accept(playlist.getTracks().get(0).getInfo().title);
                    });
                    return;
                }
                if (isYouTubePlaylistUrl(userInput)) {
                    List<AudioTrack> tracksToQueue = playlist.getTracks().stream()
                            .limit(playlistTrackLimit)
                            .map(AudioTrack::makeClone)
                            .toList();
                    cacheYoutubePlaylistTracks(userInput, tracksToQueue);
                    AudioTrack firstQueued = enqueuePlaylistTracksBatched(
                            guildMusicManager,
                            tracksToQueue,
                            sourceLabel,
                            requesterId,
                            requesterName,
                            userInput,
                            identifier, progress
                    );
                    reply.accept(firstQueued == null
                            ? "LOAD_FAILED:" + YOUTUBE_PRECHECK_BLOCKED_ERROR_KEY
                            : firstQueued.getInfo().title);
                    return;
                }
                AudioTrack firstTrack = playlist.getSelectedTrack() != null
                        ? playlist.getSelectedTrack()
                        : playlist.getTracks().get(0);
                YouTubePlaybackPrecheckResult precheck = precheckTrack(firstTrack, sourceLabel);
                if (!precheck.allowsQueue()) {
                    reply.accept("LOAD_FAILED:" + mapYouTubePrecheckFailure(precheck));
                    return;
                }
                commitLoad(progress, () -> {
                    applyTrackMetadata(firstTrack, sourceLabel, requesterId, requesterName, userInput, identifier);
                    queuePlaybackTrack(guildMusicManager, firstTrack, progress);
                    if (progress != null) progress.markQueued();
                    reply.accept(firstTrack.getInfo().title);
                });
            }

            @Override
            public void noMatches() {
                reply.accept("NO_MATCH");
            }

            @Override
            public void loadFailed(FriendlyException exception) {
                if (isBilibiliLoadAttempt(userInput, identifier, sourceLabel, exception)) {
                    BilibiliFailureReport bilibiliFailure = BILIBILI_FAILURE_CLASSIFIER.classify(
                            exception,
                            BilibiliFailureStage.METADATA
                    );
                    logBilibiliFailure(
                            guildId,
                            firstNonBlank(userInput, identifier),
                            bilibiliFailure,
                            exception,
                            observation
                    );
                    reply.accept("LOAD_FAILED:" + bilibiliFailure.errorKey());
                    return;
                }
                if (isYoutubeLoadAttempt(userInput, identifier, sourceLabel, exception)) {
                    YoutubeFailureReport youtubeFailure = YOUTUBE_FAILURE_CLASSIFIER.classify(exception);
                    logYoutubeFailure(
                            "load",
                            guildId,
                            extractYouTubeVideoId(firstNonBlank(userInput, identifier)),
                            "-",
                            youtubeFailure,
                            exception,
                            observation.id()
                    );
                    reportYoutubeObservation(guildId, extractYouTubeVideoId(firstNonBlank(userInput, identifier)),
                            youtubeFailure, exception, observation, MusicPlaybackMetrics.Stage.METADATA);
                    reply.accept("LOAD_FAILED:" + youtubeFailure.errorKey());
                    return;
                }
                AudioLoadFailureClassifier.Category category = resolveLoadFailureCategory(
                        exception,
                        spotifyPlaylistInspection
                );
                reportGenericObservation(guildId, "-", metadataBackend, MusicPlaybackMetrics.Stage.METADATA,
                        category, exception, observation);
                logLoadFailureDetails(
                        "queue/load",
                        guildId,
                        userInput,
                        identifier,
                        spotifyPlaylistInspection,
                        category,
                        exception
                );
                if (isSpotifyPlaylistUrl(userInput)
                        && (category == AudioLoadFailureClassifier.Category.SPOTIFY_GENERATED_PLAYLIST_UNAVAILABLE
                        || category == AudioLoadFailureClassifier.Category.SPOTIFY_PLAYLIST_PRIVATE
                        || category == AudioLoadFailureClassifier.Category.SPOTIFY_PLAYLIST_UNAVAILABLE)) {
                    reply.accept("LOAD_FAILED:" + FAILURE_CLASSIFIER.errorKey(category));
                    return;
                }
                if (isSpotifyJamLink(userInput)) {
                    reply.accept("LOAD_FAILED:" + SPOTIFY_JAM_UNSUPPORTED_ERROR_KEY);
                    return;
                }
                if (isSpotifyProfileLink(userInput)) {
                    reply.accept("LOAD_FAILED:" + SPOTIFY_UNSUPPORTED_LINK_ERROR_KEY);
                    return;
                }
                if (looksLikeSpotifyUrl(userInput)
                        && (category == AudioLoadFailureClassifier.Category.SPOTIFY_AUTH_FAILED
                        || isSpotifyAuthFailure(exception))) {
                    reply.accept("LOAD_FAILED:" + SPOTIFY_AUTH_FAILED_ERROR_KEY);
                    return;
                }
                if (looksLikeSpotifyUrl(userInput)
                        && (category == AudioLoadFailureClassifier.Category.SPOTIFY_RATE_LIMITED
                        || isSpotifyRateLimited(exception))) {
                    applySpotifyRateLimitCooldown(guildId, requesterId);
                    reply.accept("LOAD_FAILED:" + SPOTIFY_RATE_LIMIT_ERROR_KEY);
                    return;
                }
                if (isSpotifyPlaylistUrl(userInput)
                        && category == AudioLoadFailureClassifier.Category.SPOTIFY_PLAYLIST_EMPTY) {
                    reply.accept("LOAD_FAILED:" + SPOTIFY_EMPTY_PLAYLIST_ERROR_KEY);
                    return;
                }
                if (isSpotifyPlaylistUrl(userInput)
                        && (category == AudioLoadFailureClassifier.Category.SPOTIFY_RESTRICTED_OR_PERSONALIZED
                        || isSpotifySecretFailure(exception))) {
                    reply.accept("LOAD_FAILED:" + SPOTIFY_RESTRICTED_PLAYLIST_ERROR_KEY);
                    return;
                }
                if (looksLikeSpotifyUrl(userInput)
                        && isSpotifyTimeout(exception)
                        && spotifyRateLimitRetryAttempt < SPOTIFY_TIMEOUT_RETRY_MAX_ATTEMPTS) {
                    int nextAttempt = spotifyRateLimitRetryAttempt + 1;
                    observation.retry(nextAttempt);
                    LOGGER.warn(
                            "[NoRule] Spotify load timeout, retrying attempt {}/{} for input={}",
                            nextAttempt,
                            SPOTIFY_TIMEOUT_RETRY_MAX_ATTEMPTS,
                            sanitizeInputForLog(userInput)
                    );
                    load(guildId, guildMusicManager, messageSender, userInput, identifier, sourceLabel,
                            allowFallback, requesterId, requesterName, nextAttempt, spotifyPlaylistInspection, progress);
                    return;
                }
                if (looksLikeSpotifyOrShareUrl(userInput) && isUnknownFileFormat(exception)) {
                    reply.accept("LOAD_FAILED:" + SPOTIFY_UNSUPPORTED_LINK_ERROR_KEY);
                    return;
                }
                if (allowFallback && looksLikeYouTubeUrl(userInput)) {
                    observation.fallback();
                    String fallbackIdentifier = YT_SEARCH_PREFIX + userInput;
                    load(guildId, guildMusicManager, messageSender, userInput, fallbackIdentifier, sourceLabel, false, requesterId, requesterName, 0, null, progress);
                    return;
                }
                reply.accept("LOAD_FAILED:" + FAILURE_CLASSIFIER.errorKey(category));
            }
        });
    }

    private void inspectSpotifyPlaylistThenLoad(long guildId,
                                                GuildMusicManager guildMusicManager,
                                                Consumer<String> messageSender,
                                                String userInput,
                                                String identifier,
                                                String sourceLabel,
                                                boolean allowFallback,
                                                Long requesterId,
                                                String requesterName,
                                                int spotifyRateLimitRetryAttempt, LoadProgress progress) {
        PlaybackLoad loadToken = beginPlaybackLoad(guildId, progress);
        try {
            spotifyPlaylistInspector.inspect(userInput, "queue/load guild=" + guildId, spotifyConfig)
                    .whenComplete((inspection, error) -> {
                        try {
                            if (!isPlaybackLoadCurrent(guildId, loadToken) || (progress != null && progress.context != null
                                    && !progress.context.isCurrent().getAsBoolean())) return;
                            if (error != null) {
                                LOGGER.warn(
                                        "[NoRule] Spotify playlist preflight failed unexpectedly: context=queue/load guild={} input={} reason={}",
                                        guildId,
                                        sanitizeInputForLog(userInput),
                                        rootCauseDetails(error)
                                );
                            } else if (handleSpotifyPlaylistInspection(
                                    inspection,
                                    guildId,
                                    requesterId,
                                    messageSender, progress.observation
                            )) {
                                return;
                            }
                            load(guildId, guildMusicManager, messageSender, userInput, identifier, sourceLabel,
                                    allowFallback, requesterId, requesterName, spotifyRateLimitRetryAttempt,
                                    inspection == null ? SpotifyPlaylistInspector.Inspection.unavailable() : inspection, progress);
                        } finally {
                            endPlaybackLoad(guildId, loadToken, progress != null && progress.context != null);
                        }
                    });
        } catch (RuntimeException exception) {
            LOGGER.warn(
                    "[NoRule] Spotify playlist preflight could not start: context=queue/load guild={} input={} reason={}",
                    guildId,
                    sanitizeInputForLog(userInput),
                    rootCauseDetails(exception)
            );
            try {
                if (isPlaybackLoadCurrent(guildId, loadToken)) {
                    load(guildId, guildMusicManager, messageSender, userInput, identifier, sourceLabel,
                            allowFallback, requesterId, requesterName, spotifyRateLimitRetryAttempt,
                            SpotifyPlaylistInspector.Inspection.unavailable(), progress);
                }
            } finally {
                endPlaybackLoad(guildId, loadToken, progress != null && progress.context != null);
            }
        }
    }

    private boolean handleSpotifyPlaylistInspection(SpotifyPlaylistInspector.Inspection inspection,
                                                    long guildId, Long requesterId,
                                                    Consumer<String> messageSender, Request observation) {
        if (inspection == null || inspection.outcome() == SpotifyPlaylistInspector.Outcome.UNAVAILABLE
                || inspection.outcome() == SpotifyPlaylistInspector.Outcome.READABLE) return false;
        var category = resolveLoadFailureCategory(null, inspection);
        if (category == AudioLoadFailureClassifier.Category.SPOTIFY_RATE_LIMITED)
            applySpotifyRateLimitCooldown(guildId, requesterId);
        boolean affectsHealth = category == AudioLoadFailureClassifier.Category.SPOTIFY_RATE_LIMITED
                || category == AudioLoadFailureClassifier.Category.SPOTIFY_AUTH_FAILED;
        reportObservedFailure(guildId, "-", Backend.SPOTIFY_API, Backend.SPOTIFY_API, Stage.METADATA,
                category.name(), inspection.statusCode() > 0 ? inspection.statusCode() : null,
                false, null, observation, affectsHealth);
        messageSender.accept("LOAD_FAILED:" + FAILURE_CLASSIFIER.errorKey(category));
        return true;
    }

    static AudioLoadFailureClassifier.Category resolveLoadFailureCategory(
            Throwable failure,
            SpotifyPlaylistInspector.Inspection inspection) {
        AudioLoadFailureClassifier.Category throwableCategory = FAILURE_CLASSIFIER.classify(failure);
        if (inspection != null && inspection.outcome() == SpotifyPlaylistInspector.Outcome.UNAVAILABLE
                && (throwableCategory == AudioLoadFailureClassifier.Category.UNKNOWN
                    || throwableCategory == AudioLoadFailureClassifier.Category.HTTP_NOT_FOUND
                    || throwableCategory == AudioLoadFailureClassifier.Category.HTTP_FORBIDDEN)
                && (inspection.statusCode() == 403 || inspection.statusCode() == 404)) {
            // Spotify also hides private playlists behind 404. Do not infer ownership.
            return AudioLoadFailureClassifier.Category.SPOTIFY_PLAYLIST_UNAVAILABLE;
        }
        if (throwableCategory != AudioLoadFailureClassifier.Category.UNKNOWN) {
            return throwableCategory;
        }
        if (inspection == null || inspection.outcome() == null) {
            return AudioLoadFailureClassifier.Category.UNKNOWN;
        }
        return switch (inspection.outcome()) {
            case SPOTIFY_PLAYLIST_EMPTY -> AudioLoadFailureClassifier.Category.SPOTIFY_PLAYLIST_EMPTY;
            case SPOTIFY_RESTRICTED_OR_PERSONALIZED ->
                    inspection.metadata() != null && Boolean.FALSE.equals(inspection.metadata().publicPlaylist())
                            ? AudioLoadFailureClassifier.Category.SPOTIFY_PLAYLIST_PRIVATE
                            : AudioLoadFailureClassifier.Category.SPOTIFY_RESTRICTED_OR_PERSONALIZED;
            case SPOTIFY_AUTH_FAILED -> AudioLoadFailureClassifier.Category.SPOTIFY_AUTH_FAILED;
            case SPOTIFY_RATE_LIMITED -> AudioLoadFailureClassifier.Category.SPOTIFY_RATE_LIMITED;
            case READABLE, UNAVAILABLE -> AudioLoadFailureClassifier.Category.UNKNOWN;
        };
    }

    private void applySpotifyRateLimitCooldown(long guildId, Long requesterId) {
        long cooldownUntil = System.currentTimeMillis() + SPOTIFY_RATE_LIMIT_COOLDOWN_MS;
        spotifyRateLimitGuildCooldownUntil.put(guildId, cooldownUntil);
        if (requesterId != null) {
            spotifyRateLimitUserCooldownUntil.put(requesterId, cooldownUntil);
        }
    }

    private YouTubePlaybackPrecheckResult precheckTrack(AudioTrack track, String sourceLabel) {
        if (youtubePlaybackTrackFactory.backend() == YouTubePlaybackBackend.COMPANION) {
            // The external /youtube/stream precheck extracts with another backend.
            // Companion owns stream validation as well as actual playback in this mode.
            return new YouTubePlaybackPrecheckResult(YouTubePlaybackPrecheckStatus.CONFIG_DISABLED,
                    youtubeVideoId(track), Instant.now(), null, "Companion validates its own stream", null);
        }
        if (track == null || track.getInfo() == null) {
            return youtubePrecheckService.check(null);
        }
        AudioTrackInfo info = track.getInfo();
        YouTubePlaybackPrecheckResult uriResult = youtubePrecheckService.check(info.uri);
        if (uriResult.status() != YouTubePlaybackPrecheckStatus.SKIPPED) {
            return uriResult;
        }
        if ("youtube".equalsIgnoreCase(normalizeSourceLabel(sourceLabel))
                && YouTubePlaybackPrecheckService.isValidVideoId(info.identifier)) {
            return youtubePrecheckService.check(info.identifier);
        }
        return uriResult;
    }

    private String mapYouTubePrecheckFailure(YouTubePlaybackPrecheckResult result) {
        if (result == null || result.status() == null) {
            return YOUTUBE_PRECHECK_UNKNOWN_ERROR_KEY;
        }
        return switch (result.status()) {
            case BLOCKED, PERMANENT_FAILURE, AUTH_REQUIRED, TEMPORARY_FAILURE ->
                    YOUTUBE_PRECHECK_BLOCKED_ERROR_KEY;
            case TIMEOUT -> YOUTUBE_PRECHECK_TIMEOUT_ERROR_KEY;
            case LAVALINK_UNAVAILABLE -> YOUTUBE_PRECHECK_UNAVAILABLE_ERROR_KEY;
            case INVALID_YOUTUBE_ID -> YOUTUBE_PRECHECK_INVALID_ERROR_KEY;
            default -> YOUTUBE_PRECHECK_UNKNOWN_ERROR_KEY;
        };
    }

    private String validateInputForLoad(String input) {
        AudioInputClassifier.Classification classification = inputClassifier.classify(input);
        String errorKey = switch (classification.type()) {
            case SPOTIFY_SHOW -> SPOTIFY_SHOW_UNSUPPORTED_ERROR_KEY;
            case SPOTIFY_EPISODE -> SPOTIFY_EPISODE_UNSUPPORTED_ERROR_KEY;
            case INVALID_URL -> FAILURE_CLASSIFIER.errorKey(AudioLoadFailureClassifier.Category.INVALID_INPUT);
            case UNSUPPORTED_URL -> validateUnsupportedUrl(input, classification);
            case DIRECT_HTTP_AUDIO -> validateDirectHttpInput(classification);
            default -> null;
        };
        if (errorKey != null) {
            LOGGER.warn(
                    "[NoRule] Load rejected: context=queue/load input={} category={}",
                    sanitizeInputForLog(input),
                    errorKey
            );
        }
        return errorKey;
    }

    private String validateUnsupportedUrl(String input, AudioInputClassifier.Classification classification) {
        if (isSpotifyJamLink(input)) {
            return SPOTIFY_JAM_UNSUPPORTED_ERROR_KEY;
        }
        AudioUrlSafetyValidator.Validation boundary = directHttpValidator.validateNetworkBoundary(classification.uri());
        if (!boundary.allowed()) {
            LOGGER.warn(
                    "[NoRule] URL safety rejection: input={} safetyStatus={}",
                    sanitizeInputForLog(input),
                    boundary.status()
            );
        }
        return FAILURE_CLASSIFIER.errorKey(AudioLoadFailureClassifier.Category.UNSUPPORTED_SOURCE);
    }

    private String validateDirectHttpInput(AudioInputClassifier.Classification classification) {
        MusicConfig.Audio.DirectHttp directHttp = audioConfig.getDirectHttp();
        if (!directHttp.isEnabled() || !directHttpSourceEnabled) {
            return DIRECT_HTTP_DISABLED_ERROR_KEY;
        }
        AudioUrlSafetyValidator.Validation validation = directHttpValidator.validate(classification.uri());
        if (validation.allowed()) {
            return null;
        }
        LOGGER.warn(
                "[NoRule] Direct HTTP safety rejection: input={} safetyStatus={}",
                sanitizeInputForLog(classification.normalizedInput()),
                validation.status()
        );
        if (validation.status() == AudioUrlSafetyValidator.Status.DNS_FAILURE) {
            return FAILURE_CLASSIFIER.errorKey(AudioLoadFailureClassifier.Category.DNS_FAILURE);
        }
        if (validation.status() == AudioUrlSafetyValidator.Status.INVALID_URL
                || validation.status() == AudioUrlSafetyValidator.Status.INVALID_HOST
                || validation.status() == AudioUrlSafetyValidator.Status.UNSUPPORTED_SCHEME) {
            return FAILURE_CLASSIFIER.errorKey(AudioLoadFailureClassifier.Category.INVALID_INPUT);
        }
        return FAILURE_CLASSIFIER.errorKey(AudioLoadFailureClassifier.Category.UNSUPPORTED_SOURCE);
    }

    private String sanitizeInputForLog(String input) {
        if (input == null || input.isBlank()) {
            return "-";
        }
        String sanitized = input.trim()
                .replaceAll("(?i)(cookie|set-cookie)\\s*[:=]\\s*[^\\r\\n]*", "$1=<redacted>")
                .replaceAll("(?i)(access_token|token|key|signature|sig|auth|authorization)=([^&\\s]*)", "$1=<redacted>")
                .replaceAll("(?i)([?&])(si|utm_source)=([^&\\s]*)", "$1$2=<removed>");
        return sanitized.length() <= 300 ? sanitized : sanitized.substring(0, 300);
    }

    private void logLoadFailureDetails(String context,
                                       long guildId,
                                       String userInput,
                                       String identifier,
                                       SpotifyPlaylistInspector.Inspection inspection,
                                       AudioLoadFailureClassifier.Category category,
                                       FriendlyException exception) {
        String inspectionOutcome = inspection == null || inspection.outcome() == null
                ? "-"
                : inspection.outcome().name();
        String inspectionClassification = inspection == null || inspection.classification() == null
                ? "-"
                : inspection.classification().name();
        int inspectionStatus = inspection == null ? 0 : inspection.statusCode();
        if (exception == null) {
            LOGGER.warn(
                    "[NoRule] Load failed: context={} guildId={} input={} identifier={} playlistId={} "
                            + "inspectionOutcome={} inspectionClassification={} inspectionStatus={} category={} message=-",
                    context,
                    guildId,
                    sanitizeInputForLog(userInput),
                    sanitizeInputForLog(identifier),
                    spotifyPlaylistId(userInput),
                    inspectionOutcome,
                    inspectionClassification,
                    inspectionStatus,
                    category
            );
            return;
        }
        String root = safeExceptionMessage(exception);
        Throwable cause = exception.getCause();
        while (cause != null) {
            if (cause.getMessage() != null && !cause.getMessage().isBlank()) {
                root = cause.getClass().getSimpleName() + ": " + safeExceptionMessage(cause);
            } else {
                root = cause.getClass().getSimpleName();
            }
            cause = cause.getCause();
        }
        String prefix = category == AudioLoadFailureClassifier.Category.SPOTIFY_GENERATED_PLAYLIST_UNAVAILABLE
                ? "[NoRule] Load rejected: context="
                : "[NoRule] Load failed: context=";
        String summary = prefix + context
                + " guildId=" + guildId
                + " input=" + sanitizeInputForLog(userInput)
                + " identifier=" + sanitizeInputForLog(identifier)
                + " playlistId=" + spotifyPlaylistId(userInput)
                + " inspectionOutcome=" + inspectionOutcome
                + " inspectionClassification=" + inspectionClassification
                + " inspectionStatus=" + inspectionStatus
                + " category=" + category
                + " message=" + safeExceptionMessage(exception)
                + " rootCause=" + root;
        if ("queue/load".equals(context) || FAILURE_CLASSIFIER.isExpectedInputFailure(category)) {
            LOGGER.warn(summary);
        } else {
            LOGGER.error(summary, exception);
        }
    }

    private String spotifyPlaylistId(String input) {
        if (input == null || input.isBlank()) {
            return "-";
        }
        Matcher matcher = SPOTIFY_RESOURCE_PATTERN.matcher(input.trim());
        if (!matcher.find() || !"playlist".equalsIgnoreCase(matcher.group(1))) {
            return "-";
        }
        return sanitizeInputForLog(matcher.group(2));
    }

    private String rootCauseDetails(Throwable exception) {
        if (exception == null) {
            return "-";
        }
        String root = exception.getClass().getSimpleName() + ": " + safeExceptionMessage(exception);
        Throwable cause = exception.getCause();
        while (cause != null) {
            root = cause.getClass().getSimpleName() + ": " + safeExceptionMessage(cause);
            cause = cause.getCause();
        }
        return root;
    }

    private String safeExceptionMessage(Throwable exception) {
        String message = exception == null ? null : exception.getMessage();
        return message == null || message.isBlank() ? "-" : sanitizeInputForLog(message);
    }

    private boolean isSpotifyRateLimited(FriendlyException exception) {
        Throwable current = exception;
        while (current != null) {
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase();
                if (lower.contains("too many requests")
                        || lower.contains("response code from channel info is 429")
                        || lower.contains(" 429")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean isSpotifySecretFailure(FriendlyException exception) {
        Throwable current = exception;
        while (current != null) {
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase();
                if (lower.contains("failed to retrieve secret")
                        || lower.contains("no secret found")
                        || lower.contains("no secret array found")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean isSpotifyAuthFailure(FriendlyException exception) {
        Throwable current = exception;
        while (current != null) {
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase();
                if (lower.contains("unauthorized")
                        || lower.contains("invalid_client")
                        || lower.contains("response code from channel info is 401")
                        || lower.contains(" 401")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean isSpotifyTimeout(FriendlyException exception) {
        Throwable current = exception;
        while (current != null) {
            if (current instanceof java.net.SocketTimeoutException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase();
                if (lower.contains("read timed out") || lower.contains("connect timed out")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean isUnknownFileFormat(FriendlyException exception) {
        Throwable current = exception;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && message.toLowerCase().contains("unknown file format")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean isSpotifyPlaylistUrl(String text) {
        return inputClassifier.classify(text).type() == AudioInputClassifier.AudioInputType.SPOTIFY_PLAYLIST;
    }

    public void skip(Guild guild) {
        trackRecoveryService.cancel(guild.getIdLong());
        getGuildMusicManager(guild).getScheduler().nextTrack();
    }

    public void cancelLoads(long guildId) {
        var loads = pendingPlaybackLoads.get(guildId);
        if (loads != null) loads.forEach(PlaybackLoad::cancelObservation);
        GuildMusicManager existingManager = musicManagers.get(guildId);
        if (existingManager != null && existingManager.getScheduler().isPreparing())
            existingManager.getScheduler().invalidatePlaybackGeneration();
        var youtube = playerManager.source(YoutubeAudioSourceManager.class);
        if (youtube instanceof SourceLoadTracing tracing) tracing.cancelGuildLoads(guildId);
        deferredAutoplaySeeds.remove(guildId);
        trackRecoveryService.cancel(guildId);
        playlistLoads.cancelGuild(guildId);
        GuildMusicManager manager = musicManagers.get(guildId);
        if (manager == null) pendingPlaybackLoads.remove(guildId);
        else synchronized (manager.getScheduler()) { pendingPlaybackLoads.remove(guildId); }
        bilibiliLoads.cancelGuild(guildId);
    }

    public void releaseGuild(long guildId) {
        guildStateListeners.remove(guildId);
        cancelLoads(guildId);
        GuildMusicManager manager;
        synchronized (playerLifecycle) {
            idlePlayers.remove(guildId);
            manager = musicManagers.remove(guildId);
        }
        if (manager != null) manager.close();
        lastCommandChannelByGuild.remove(guildId);
        autoplayNoticeByGuild.remove(guildId);
        diagnosticErrors.remove(guildId);
        musicDataService.release(guildId);
    }

    public void shutdownLoads() {
        synchronized (playerLifecycle) {
            if (loadsClosed) return;
            loadsClosed = true;
        }
        deferredAutoplaySeeds.clear();
        playlistLoads.close();
        for (Long guildId : musicManagers.keySet()) cancelLoads(guildId);
        bilibiliLoads.close();
        var youtube = playerManager.source(YoutubeAudioSourceManager.class);
        if (youtube instanceof SourceLoadTracing tracing) tracing.closeLoads();
    }

    public void shutdown() {
        List<GuildMusicManager> managers;
        synchronized (playerLifecycle) {
            if (stoppingPlayback) return;
            stoppingPlayback = true;
            managers = List.copyOf(musicManagers.values());
        }
        try {
            shutdownLoads();
            for (GuildMusicManager manager : managers) {
                try {
                    manager.stopAndClose();
                } catch (RuntimeException failure) {
                    LOGGER.warn("event=MUSIC_PLAYER_SHUTDOWN_FAILED exception={}", failure.getClass().getSimpleName());
                }
            }
        } finally {
            musicDataService.stopPersistence(Duration.ofSeconds(15));
            playerManager.shutdown();
        }
    }

    public void stop(Guild guild) {
        cancelLoads(guild.getIdLong());
        GuildMusicManager manager = getGuildMusicManager(guild);
        trackRecoveryService.cancel(guild.getIdLong());
        manager.getScheduler().clear();
        manager.getPlayer().stopTrack();
        clearAutoplayNotice(guild.getIdLong());
        resumeIfPaused(manager.getPlayer(), guild.getIdLong());
        notifyStateChanged(guild.getIdLong());
    }

    public void setRepeatMode(Guild guild, String mode) {
        getGuildMusicManager(guild).getScheduler().setRepeatMode(mode);
    }

    public String getRepeatMode(Guild guild) {
        return getRepeatModeByGuildId(guild.getIdLong());
    }

    public String getRepeatModeByGuildId(long guildId) {
        GuildMusicManager manager = musicManagers.get(guildId);
        if (manager == null) {
            return "OFF";
        }
        return manager.getScheduler().getRepeatModeName();
    }

    public String getCurrentTitle(Guild guild) {
        AudioTrack track = getCurrentTrack(guild);
        return track == null ? null : track.getInfo().title;
    }

    public String getCurrentSource(Guild guild) {
        AudioTrack track = getCurrentTrack(guild);
        if (track == null) {
            return "-";
        }
        TrackLoadContext context = readContext(track);
        return context == null ? "youtube" : context.sourceName();
    }

    public String getCurrentRequesterDisplay(Guild guild) {
        AudioTrack track = getCurrentTrack(guild);
        if (track == null) {
            return "-";
        }
        TrackLoadContext context = readContext(track);
        if (context == null) {
            return "-";
        }
        if (context.requesterId() != null) {
            var member = guild.getMemberById(context.requesterId());
            if (member != null) {
                return member.getAsMention();
            }
        }
        return context.requesterName().isBlank() ? "-" : context.requesterName();
    }

    public long getCurrentPositionMillis(Guild guild) {
        AudioTrack track = getCurrentTrack(guild);
        return track == null ? 0L : Math.max(0L, track.getPosition());
    }

    public long getCurrentDurationMillis(Guild guild) {
        AudioTrack track = getCurrentTrack(guild);
        return track == null ? 0L : Math.max(0L, track.getDuration());
    }

    public String getCurrentArtworkUrl(Guild guild) {
        AudioTrack track = getCurrentTrack(guild);
        return resolveArtworkUrl(track);
    }

    public String getCurrentUri(Guild guild) {
        AudioTrack track = getCurrentTrack(guild);
        if (track == null || track.getInfo() == null) {
            return null;
        }
        return track.getInfo().uri;
    }

    public boolean isCurrentStream(Guild guild) {
        AudioTrack track = getCurrentTrack(guild);
        return track != null && track.getInfo() != null && track.getInfo().isStream;
    }

    public AudioTrack getCurrentTrack(Guild guild) {
        GuildMusicManager manager = musicManagers.get(guild.getIdLong());
        return manager == null ? null : manager.getPlayer().getPlayingTrack();
    }

    public boolean togglePause(Guild guild) {
        AudioPlayer player = getGuildMusicManager(guild).getPlayer();
        boolean target = !player.isPaused();
        player.setPaused(target);
        notifyStateChanged(guild.getIdLong(), target ? MusicStateChange.PAUSE : MusicStateChange.RESUME);
        return target;
    }

    public boolean isPaused(Guild guild) {
        GuildMusicManager manager = musicManagers.get(guild.getIdLong());
        return manager != null && manager.getPlayer().isPaused();
    }

    public int getActivePlaybackGuildCount() {
        return (int) musicManagers.values().stream()
                .filter(manager -> manager != null
                        && manager.getPlayer().getPlayingTrack() != null
                        && !manager.getPlayer().isPaused())
                .count();
    }

    public TrackScheduler.QueuePreview getQueuePreview(Guild guild, int limit) {
        GuildMusicManager manager = musicManagers.get(guild.getIdLong());
        return manager == null ? new TrackScheduler.QueuePreview(List.of(), 0) : manager.getScheduler().previewQueue(limit);
    }

    public List<AudioTrack> getQueueSnapshot(Guild guild) {
        GuildMusicManager manager = musicManagers.get(guild.getIdLong());
        return manager == null ? List.of() : manager.getScheduler().snapshotQueue();
    }

    public int findQueuePosition(Guild guild, String title, Long requesterId) {
        List<AudioTrack> queue = getQueueSnapshot(guild);
        for (int index = queue.size() - 1; index >= 0; index--) {
            AudioTrack track = queue.get(index);
            if (track == null || track.getInfo() == null || !Objects.equals(title, track.getInfo().title)) {
                continue;
            }
            TrackLoadContext context = readContext(track);
            if (requesterId == null || (context != null && Objects.equals(requesterId, context.requesterId()))) {
                return index + 1;
            }
        }
        return 0;
    }

    public int shuffleQueue(Guild guild) {
        return getGuildMusicManager(guild).getScheduler().shuffleQueue();
    }

    public int getVolume(Guild guild) {
        GuildMusicManager manager = musicManagers.get(guild.getIdLong());
        return manager == null ? musicDataService.getVolume(guild.getIdLong()) : manager.getPlayer().getVolume();
    }

    public int setVolume(Guild guild, int volume) {
        int applied = musicDataService.setVolume(guild.getIdLong(), volume);
        getGuildMusicManager(guild).getPlayer().setVolume(applied);
        notifyStateChanged(guild.getIdLong(), MusicStateChange.VOLUME_CHANGED);
        return applied;
    }

    public double getPlaybackSpeed(Guild guild) {
        return musicDataService.getPlaybackSpeed(guild.getIdLong());
    }

    public double setPlaybackSpeed(Guild guild, double speed) {
        double applied = musicDataService.setPlaybackSpeed(guild.getIdLong(), speed);
        applyPlaybackSpeedFilter(getGuildMusicManager(guild), applied);
        notifyStateChanged(guild.getIdLong());
        return applied;
    }

    private void applyPlaybackSpeedFilter(GuildMusicManager manager, double speed) {
        if (manager == null) {
            return;
        }
        double applied = Math.max(0.5d, Math.min(2.0d, speed));
        if (Math.abs(applied - 1.0d) < 0.0001d) {
            manager.getPlayer().setFilterFactory(null);
            return;
        }
        manager.getPlayer().setFilterFactory((track, format, output) -> {
            int sourceRate = format.sampleRate;
            int targetRate = Math.max(8000, (int) Math.round(sourceRate * applied));
            AudioFilter filter = new ResamplingPcmAudioFilter(
                    playerManager.getConfiguration(),
                    format.channelCount,
                    output,
                    sourceRate,
                    targetRate
            );
            return List.of(filter);
        });
    }

    public String getCurrentAuthor(Guild guild) {
        AudioTrack track = getCurrentTrack(guild);
        if (track == null || track.getInfo() == null || track.getInfo().author == null || track.getInfo().author.isBlank()) {
            return "-";
        }
        return track.getInfo().author;
    }

    public List<MusicDataService.PlaybackEntry> getRecentHistory(long guildId, int limit) {
        return musicDataService.getRecentHistory(guildId, limit);
    }

    public MusicDataService.MusicStatsSnapshot getStats(long guildId) {
        return musicDataService.getStats(guildId);
    }

    public List<MusicDataService.PlaylistSummary> listPlaylists(long guildId) {
        return musicDataService.listPlaylists(guildId);
    }

    public List<MusicDataService.PlaylistSummary> cachedPlaylists(long guildId) {
        return musicDataService.cachedPlaylists(guildId);
    }

    public List<MusicDataService.PlaylistSummary> listPlaylists(long guildId, Long ownerIdFilter) {
        return musicDataService.listPlaylists(guildId, ownerIdFilter);
    }

    public MusicDataService.PlaylistSummary getPlaylistSummary(long guildId, String playlistName) {
        return musicDataService.getPlaylistSummary(guildId, playlistName);
    }

    public MusicDataService.PlaylistShareCode exportPlaylist(long guildId, String playlistName) {
        return musicDataService.exportPlaylist(guildId, playlistName);
    }

    public MusicDataService.PlaylistImportResult importPlaylist(long guildId, String code, String playlistName, Long requesterId, String requesterName) {
        return musicDataService.importPlaylist(guildId, code, playlistName, requesterId, requesterName);
    }

    public MusicDataService.PlaylistSaveResult saveCurrentPlaylist(Guild guild, String playlistName, Long requesterId, String requesterName) {
        List<MusicDataService.PlaybackEntry> snapshot = new ArrayList<>();
        MusicDataService.PlaybackEntry current = snapshotTrack(getCurrentTrack(guild));
        if (current != null) {
            snapshot.add(current);
        }
        for (AudioTrack track : getQueueSnapshot(guild)) {
            MusicDataService.PlaybackEntry entry = snapshotTrack(track);
            if (entry != null) {
                snapshot.add(entry);
            }
        }
        return musicDataService.savePlaylist(guild.getIdLong(), playlistName, snapshot, requesterId, requesterName);
    }

    public MusicDataService.PlaylistDeleteResult deletePlaylist(long guildId, String playlistName, Long requesterId) {
        return musicDataService.deletePlaylist(guildId, playlistName, requesterId);
    }

    public MusicDataService.PlaylistDeleteResult deletePlaylist(long guildId, String playlistName, Long requesterId, boolean allowManageOverride) {
        return musicDataService.deletePlaylist(guildId, playlistName, requesterId, allowManageOverride);
    }

    public MusicDataService.PlaylistTrackAddResult addCurrentTrackToPlaylist(Guild guild, String playlistName, Long requesterId) {
        return musicDataService.addPlaylistTrack(guild.getIdLong(), playlistName, snapshotTrack(getCurrentTrack(guild)), requesterId);
    }

    public void addTrackToPlaylistByInput(Guild guild,
                                          String playlistName,
                                          String input,
                                          Long requesterId,
                                          String requesterName,
                                          Consumer<MusicDataService.PlaylistTrackAddResult> onSuccess,
                                          Consumer<String> onError) {
        String trimmed = AudioInputNormalizer.extractFirstHttpUrlOrQuery(input);
        if (trimmed.isBlank()) {
            onSuccess.accept(new MusicDataService.PlaylistTrackAddResult(
                    MusicDataService.PlaylistMutationStatus.EMPTY,
                    playlistName,
                    "",
                    0,
                    null,
                    ""
            ));
            return;
        }
        String inputError = validateInputForLoad(trimmed);
        if (inputError != null) {
            onError.accept(inputError);
            return;
        }
        ResolvedInput resolvedInput = resolveInput(trimmed, inputClassifier.classify(trimmed));
        String identifier = resolvedInput.isUrl ? resolvedInput.identifier : YT_SEARCH_PREFIX + resolvedInput.identifier;
        submitLoad(guild.getIdLong(), null, identifier, "PLAYLIST_IMPORT userId=" + requesterId, new AudioLoadResultHandler() {
            @Override
            public void trackLoaded(AudioTrack track) {
                applyTrackMetadata(track, resolvedInput.sourceLabel, requesterId, requesterName, trimmed, identifier);
                onSuccess.accept(musicDataService.addPlaylistTrack(
                        guild.getIdLong(),
                        playlistName,
                        snapshotTrack(track),
                        requesterId
                ));
            }

            @Override
            public void playlistLoaded(AudioPlaylist playlist) {
                if (playlist != null && isYouTubePlaylistUrl(identifier) && !playlist.isSearchResult()) {
                    List<MusicDataService.PlaybackEntry> entries = playlist.getTracks().stream().limit(100).map(t -> {
                        applyTrackMetadata(t, resolvedInput.sourceLabel, requesterId, requesterName);
                        return snapshotTrack(t);
                    }).toList();
                    onSuccess.accept(
                            musicDataService.addPlaylistTracks(guild.getIdLong(), playlistName, entries, requesterId));
                    return;
                }
                
                AudioTrack track = playlist == null ? null
                        : (playlist.getSelectedTrack() != null ? playlist.getSelectedTrack()
                        : (playlist.getTracks().isEmpty() ? null : playlist.getTracks().get(0)));
                if (track == null) {
                    onSuccess.accept(new MusicDataService.PlaylistTrackAddResult(
                            MusicDataService.PlaylistMutationStatus.EMPTY,
                            playlistName,
                            "",
                            0,
                            null,
                            ""
                    ));
                    return;
                }
                applyTrackMetadata(track, resolvedInput.sourceLabel, requesterId, requesterName, trimmed, identifier);
                onSuccess.accept(musicDataService.addPlaylistTrack(
                        guild.getIdLong(),
                        playlistName,
                        snapshotTrack(track),
                        requesterId
                ));
            }

            @Override
            public void noMatches() {
                onSuccess.accept(new MusicDataService.PlaylistTrackAddResult(
                        MusicDataService.PlaylistMutationStatus.EMPTY,
                        playlistName,
                        "",
                        0,
                        null,
                        ""
                ));
            }

            @Override
            public void loadFailed(FriendlyException exception) {
                if (isYoutubeLoadAttempt(trimmed, identifier, resolvedInput.sourceLabel, exception)) {
                    YoutubeFailureReport youtubeFailure = YOUTUBE_FAILURE_CLASSIFIER.classify(exception);
                    logYoutubeFailure(
                            "playlist-add-load",
                            guild.getIdLong(),
                            extractYouTubeVideoId(trimmed),
                            "-",
                            youtubeFailure,
                            exception
                    );
                    onError.accept(youtubeFailure.errorKey());
                    return;
                }
                AudioLoadFailureClassifier.Category category = FAILURE_CLASSIFIER.classify(exception);
                onError.accept(FAILURE_CLASSIFIER.errorKey(category));
            }
        });
    }

    public MusicDataService.PlaylistTrackRemoveResult removePlaylistTrack(long guildId, String playlistName, int index, Long requesterId) {
        return musicDataService.removePlaylistTrack(guildId, playlistName, index, requesterId);
    }

    public List<MusicDataService.PlaybackEntry> getPlaylistTracks(long guildId, String playlistName) {
        return musicDataService.getPlaylistTracks(guildId, playlistName);
    }

    /** Compatibility API: returns accepted entries, never a successful-queue count. */
    public int loadPlaylist(Guild guild,
                            String playlistName,
                            Consumer<String> messageSender,
                            Long requesterId,
                            String requesterName) {
        return loadPlaylist(guild, playlistName, messageSender, requesterId, requesterName, null);
    }

    public int loadPlaylist(Guild guild,
                            String playlistName,
                            Consumer<String> messageSender,
                            Long requesterId,
                            String requesterName,
                            String sourceLabelOverride) {
        var submission = loadPlaylistAsync(guild, playlistName, requesterId, requesterName, sourceLabelOverride);
        return submission.status() == PlaylistLoadCoordinator.Status.ACCEPTED ? submission.initial().totalTracks() : 0;
    }

    private boolean youtubePlaybackAvailable(long guildId) {
        if (!youtubePlaybackTrackFactory.available(guildId)) return false;
        if (youtubePlaybackTrackFactory.backend() != YouTubePlaybackBackend.YOUTUBE_SOURCE) return true;
        var youtube = playerManager.source(YoutubeAudioSourceManager.class);
        return !(youtube instanceof SourceLoadTracing source) || source.sourceAvailable();
    }

    public PlaylistLoadCoordinator.Submission loadPlaylistAsync(Guild guild, String playlistName,
                            Long requesterId, String requesterName, String sourceLabelOverride) {
        long guildId = guild.getIdLong();
        List<MusicDataService.PlaybackEntry> entries = musicDataService.getPlaylistTracks(guildId, playlistName);
        if (entries.isEmpty()) return playlistLoads.submit(guildId, requesterId, playlistName, List.of());
        GuildMusicManager manager = getGuildMusicManager(guild);
        List<Function<PlaylistLoadCoordinator.EntryContext, CompletionStage<PlaylistLoadCoordinator.TrackResult>>> tasks = new ArrayList<>();
        var youtubeEntries = new java.util.BitSet(entries.size());
        var youtubeStopped = new java.util.concurrent.atomic.AtomicBoolean();
        for (MusicDataService.PlaybackEntry entry : entries) {
            String identifier = playlistIdentifier(entry);
            // Prefer the effective URL/search over a saved label (including Spotify mirrors).
            if (identifier != null && (requestSource(null, identifier) == Source.YOUTUBE
                    || identifier.startsWith("ytmsearch:") || YouTubePlaybackPrecheckService.isValidVideoId(identifier))) {
                youtubeEntries.set(tasks.size());
            }
            tasks.add(context -> {
                if (!context.isCurrent().getAsBoolean()) return CompletableFuture.completedFuture(
                        new PlaylistLoadCoordinator.TrackResult(0, 0, false, true));
                if (identifier == null || identifier.isBlank()) return CompletableFuture.completedFuture(
                        new PlaylistLoadCoordinator.TrackResult(0, 0, true, false, "AUDIO_INVALID_INPUT"));
                var completed = new CompletableFuture<PlaylistLoadCoordinator.TrackResult>();
                var progress = new LoadProgress(context);
                progress.mediaSource = requestSource(entry.source(), identifier);
                clearAutoplayNotice(guildId);
                load(guildId, manager, message -> {
                    String key = progress.queued == 0 && message != null && message.startsWith("LOAD_FAILED:")
                            ? message.substring("LOAD_FAILED:".length()) : null;
                    boolean skipped = "YOUTUBE_SOURCE_COOLDOWN".equals(key);
                    if ("YOUTUBE_HTTP_RATE_LIMITED".equals(key) || "YOUTUBE_BOT_DETECTED".equals(key)
                            || "YOUTUBE_COMPANION_AUTH_FAILED".equals(key)) youtubeStopped.set(true);
                    completed.complete(new PlaylistLoadCoordinator.TrackResult(progress.loaded, progress.queued,
                            progress.queued == 0 && !skipped, skipped, key));
                },
                        identifier, identifier,
                        sourceLabelOverride == null || sourceLabelOverride.isBlank() ? entry.source() : sourceLabelOverride,
                        true, requesterId, requesterName, 0, null, progress);
                return completed;
            });
        }
        // Slash and prefix loads append to the same queue. A translated label is not an operation.
        String operation = "append:" + requesterId;
        var submission = playlistLoads.submit(guildId, requesterId, playlistName, tasks, operation,
            index -> !youtubeEntries.get(index) || (!youtubeStopped.get() && youtubePlaybackAvailable(guildId)),
            index -> youtubeEntries.get(index) && !youtubeStopped.get());
        if (submission.status() == PlaylistLoadCoordinator.Status.ACCEPTED) {
            resumeIfPaused(manager.getPlayer(), guildId);
            submission.completion().thenAccept(result -> {
                if (result.cancelled() > 0) {
                    pendingPlaybackLoads.computeIfPresent(guildId, (id, loads) -> {
                        loads.removeIf(load -> {
                            if (!result.batchId().equals(load.batchId)) return false;
                            load.cancelObservation();
                            return true;
                        });
                        return loads.isEmpty() ? null : loads;
                    });
                }
                if (musicManagers.get(guildId) != manager) return;
                notifyStateChanged(guildId, MusicStateChange.BATCH_COMPLETE);
                if (playlistLoads.hasPending(guildId)) return;
                AudioTrack seed = deferredAutoplaySeeds.remove(guildId);
                if (seed != null) handleQueueExhausted(guildId, seed);
            });
        }
        return submission;
    }

    private void notifyStateChanged(long guildId) {
        notifyStateChanged(guildId, MusicStateChange.STATE_CHANGED);
    }

    private void notifyStateChanged(long guildId, MusicStateChange reason) {
        for (BiConsumer<Long, MusicStateChange> subscriber : stateChangeListeners) {
            subscriber.accept(guildId, reason);
        }
        Consumer<MusicStateChange> listener = guildStateListeners.get(guildId);
        if (listener != null) {
            listener.accept(reason);
        }
    }

    private void handleTrackStarted(long guildId, AudioTrack track) {
        var request = observation(track);
        if (request != null && request.backend() == null) request.attempt(playbackBackend(track));
        TrackLoadContext context = readContext(track);
        if (context != null && context.recoveryAttempts() > 0) {
            return;
        }
        MusicDataService.PlaybackEntry entry = snapshotTrack(track);
        if (entry != null) {
            musicDataService.recordTrackStarted(guildId, entry);
            var listener = trackStartedListener;
            if (listener != null) {
                listener.accept(guildId, entry);
            }
        }
    }

    private void handleTrackFinished(long guildId, AudioTrack track) {
        if (track == null) {
            return;
        }
        long duration = Math.max(0L, track.getDuration());
        long position = Math.max(0L, track.getPosition());
        TrackLoadContext context = readContext(track);
        long segmentStart = context == null ? 0L : Math.min(position, context.recoveryResumePosition());
        long playedPosition = Math.max(0L, position - segmentStart);
        long playableDuration = duration > 0L ? Math.max(0L, duration - segmentStart) : playedPosition;
        long playedMillis = duration > 0L ? Math.min(playableDuration, playedPosition) : playedPosition;
        musicDataService.recordTrackFinished(guildId, playedMillis);
    }

    private void handleTrackException(long guildId, AudioTrack track, Throwable exception) {
        boolean diagnosticYoutubeFailure = isYoutubeTrack(track) || YOUTUBE_FAILURE_CLASSIFIER.isYoutubeSourceFailure(exception);
        diagnosticErrors.put(guildId, new MusicDiagnostics.Error(java.time.Instant.now(),
                diagnosticYoutubeFailure ? "YOUTUBE_PLAYBACK_FAILED" : "PLAYBACK_FAILED",
                diagnosticYoutubeFailure ? YOUTUBE_FAILURE_CLASSIFIER.classify(exception).category().name() : FAILURE_CLASSIFIER.classify(exception).name()));
        TrackLoadContext failureContext = readContext(track);
        if (failureContext == null && track != null) {
            String identifier = resolveRecoveryIdentifier(track, track.getIdentifier());
            failureContext = new TrackLoadContext(identifier, identifier, "youtube", null, "", 0);
        }
        if (failureContext != null) track.setUserData(failureContext.withFailure(exception));
        if (isBilibiliTrack(track) || BILIBILI_FAILURE_CLASSIFIER.isBilibiliSourceFailure(exception)) {
            BilibiliFailureReport bilibiliFailure = BILIBILI_FAILURE_CLASSIFIER.classify(
                    exception,
                    BilibiliFailureStage.PLAYBACK
            );
            logBilibiliFailure(guildId, bilibiliVideoId(track), bilibiliFailure, exception, observation(track));
            if (bilibiliFailure.retryable()) {
                TrackRecoveryService.StartResult recovery = recoverTrack(
                        guildId,
                        track,
                        bilibiliFailure.category().name(),
                        bilibiliFailure.errorKey()
                );
                if (recovery == TrackRecoveryService.StartResult.STARTED
                        || recovery == TrackRecoveryService.StartResult.ALREADY_IN_PROGRESS
                        || recovery == TrackRecoveryService.StartResult.EXHAUSTED
                        || recovery == TrackRecoveryService.StartResult.STALE) {
                    return;
                }
            }
            notifyPlaybackFailure(guildId, trackTitle(track), bilibiliFailure.errorKey());
            skipFailedTrack(guildId, track);
            return;
        }
        if (isYoutubeTrack(track) || YOUTUBE_FAILURE_CLASSIFIER.isYoutubeSourceFailure(exception)) {
            YoutubeFailureReport youtubeFailure = YOUTUBE_FAILURE_CLASSIFIER.classify(exception);
            reportYoutubeObservation(guildId, youtubeVideoId(track), youtubeFailure, exception, observation(track), Stage.STREAM);
            recordYoutubePlaybackFailure(youtubeFailure);
            recordYoutubePrecheckFailure(track, youtubeFailure);
            GuildMusicManager failureManager = musicManagers.get(guildId);
            if (failureManager != null && failureManager.getScheduler().shouldHoldSource(youtubeFailure.category())) {
                trackRecoveryService.cancel(guildId);
                GuildMusicManager manager = musicManagers.get(guildId);
                if (manager != null) {
                    var scheduler = manager.getScheduler();
                    scheduler.holdSource(this::isYoutubeTrack, 60_000);
                    scheduler.stopIfCurrent(track, scheduler.getPlaybackGeneration());
                }
                logFinalYoutubePlaybackFailure(guildId, track, exception);
                var request = observation(track);
                if (request != null) request.failure();
                notifyPlaybackFailure(guildId, trackTitle(track), youtubeFailure.errorKey());
                return;
            }
            var attemptLog = youtubeFailure.category() != YoutubeFailureCategory.UNKNOWN
                    ? LOGGER.atDebug() : LOGGER.atWarn();
            attemptLog.log("[NoRule] YouTube attempt failed: guildId={} correlationId={} attempt={} history={}",
                    guildId, failureContext == null ? "-" : failureContext.correlationId(),
                    failureContext == null ? 0 : failureContext.recoveryAttempts(),
                    failureContext == null ? java.util.List.of() : failureContext.failures().stream()
                            .map(cause -> YOUTUBE_FAILURE_CLASSIFIER.classify(cause).category()).toList());
            logYoutubeFailure(
                    "playback",
                    guildId,
                    youtubeVideoId(track),
                    trackTitle(track),
                    youtubeFailure,
                    exception,
                    failureContext == null ? "-" : failureContext.correlationId()
            );
            if ("YOUTUBE_SOURCE".equals(YOUTUBE_FAILURE_CLASSIFIER.provider(exception))
                    && youtubeFailure.accessRestricted()) {
                trackRecoveryService.cancel(guildId);
                GuildMusicManager manager = musicManagers.get(guildId);
                if (manager != null) {
                    var scheduler = manager.getScheduler();
                    scheduler.stopIfCurrent(track, scheduler.getPlaybackGeneration());
                }
                logFinalYoutubePlaybackFailure(guildId, track, exception);
                var request = observation(track);
                if (request != null) request.failure();
                notifyPlaybackFailure(guildId, trackTitle(track), youtubeFailure.errorKey());
                return;
            }
            if (youtubeFailure.allowsPlaybackRecovery(effectiveYoutubeAuthMode)) {
                TrackRecoveryService.StartResult recovery = recoverTrack(
                        guildId,
                        track,
                        youtubeFailure.category().name(),
                        youtubeFailure.errorKey()
                );
                if (recovery == TrackRecoveryService.StartResult.STARTED
                        || recovery == TrackRecoveryService.StartResult.ALREADY_IN_PROGRESS
                        || recovery == TrackRecoveryService.StartResult.EXHAUSTED
                        || recovery == TrackRecoveryService.StartResult.STALE) {
                    return;
                }
            }
            logFinalYoutubePlaybackFailure(guildId, track, exception);
            notifyPlaybackFailure(guildId, trackTitle(track), youtubeFailure.errorKey());
            skipFailedTrack(guildId, track);
            return;
        }
        AudioLoadFailureClassifier.Category category = FAILURE_CLASSIFIER.classify(exception);
        logPlaybackFailure(guildId, track, category, exception);
        if (FAILURE_CLASSIFIER.isRecoverable(category)) {
            TrackRecoveryService.StartResult recovery = recoverTrack(
                    guildId,
                    track,
                    category.name(),
                    FAILURE_CLASSIFIER.errorKey(category)
            );
            if (recovery == TrackRecoveryService.StartResult.STARTED
                    || recovery == TrackRecoveryService.StartResult.ALREADY_IN_PROGRESS
                    || recovery == TrackRecoveryService.StartResult.EXHAUSTED
                    || recovery == TrackRecoveryService.StartResult.STALE) {
                return;
            }
        }
        notifyPlaybackFailure(guildId, trackTitle(track), FAILURE_CLASSIFIER.errorKey(category));
        skipFailedTrack(guildId, track);
    }

    private void handleTrackStuck(long guildId, AudioTrack track, long thresholdMs) {
        reportGenericObservation(guildId, "-", playbackBackend(track), Stage.PLAYBACK,
                AudioLoadFailureClassifier.Category.TRACK_STUCK, null, observation(track));
        LOGGER.warn(
                "[NoRule] Track stuck: guildId={} identifier={} thresholdMs={} positionMs={}",
                guildId,
                sanitizeInputForLog(track == null ? null : track.getIdentifier()),
                thresholdMs,
                track == null ? 0L : Math.max(0L, track.getPosition())
        );
        TrackRecoveryService.StartResult recovery = recoverTrack(
                guildId,
                track,
                AudioLoadFailureClassifier.Category.TRACK_STUCK.name(),
                FAILURE_CLASSIFIER.errorKey(AudioLoadFailureClassifier.Category.TRACK_STUCK)
        );
        if (recovery == TrackRecoveryService.StartResult.STARTED
                || recovery == TrackRecoveryService.StartResult.ALREADY_IN_PROGRESS
                || recovery == TrackRecoveryService.StartResult.EXHAUSTED
                || recovery == TrackRecoveryService.StartResult.STALE) {
            return;
        }
        notifyPlaybackFailure(guildId, trackTitle(track), FAILURE_CLASSIFIER.errorKey(AudioLoadFailureClassifier.Category.TRACK_STUCK));
        skipFailedTrack(guildId, track);
    }

    private TrackRecoveryService.StartResult recoverTrack(long guildId,
                                                          AudioTrack track,
                                                          String category,
                                                          String finalErrorKey) {
        GuildMusicManager manager = musicManagers.get(guildId);
        if (manager == null || track == null) {
            return TrackRecoveryService.StartResult.STALE;
        }
        TrackLoadContext context = readContext(track);
        if (context == null) {
            String identifier = resolveRecoveryIdentifier(track, track.getIdentifier());
            context = new TrackLoadContext(identifier, identifier, "youtube", null, "", 0);
        }
        String title = trackTitle(track);
        return trackRecoveryService.recover(
                guildId,
                track,
                context,
                Math.max(0L, track.getPosition()),
                track.isSeekable(),
                recoveryGateway(guildId, manager),
                new TrackRecoveryService.Listener() {
                    @Override
                    public void recovering(int attempt, int maxAttempts) {
                        var request = observation(track);
                        if (request != null) request.playbackRetry(attempt);
                        notifyStateChanged(guildId, MusicStateChange.RECOVERY);
                        if (attempt == 1) {
                            notifyPlaybackFailure(guildId, title, TRACK_RECOVERING_ERROR_KEY);
                        }
                        LOGGER.warn(
                                "[NoRule] Track recovery started: guildId={} identifier={} category={} attempt={}/{} correlationId={}",
                                guildId,
                                sanitizeInputForLog(track.getIdentifier()),
                                category,
                                attempt,
                                maxAttempts,
                                readContext(track) == null ? "-" : readContext(track).correlationId()
                        );
                    }

                    @Override
                    public void replacementSubmitted(int attempt) {
                        notifyStateChanged(guildId, MusicStateChange.RECOVERY);
                        LOGGER.debug(
                                "[NoRule] Track recovery replacement submitted: guildId={} identifier={} attempt={} correlationId={}",
                                guildId,
                                sanitizeInputForLog(track.getIdentifier()),
                                attempt,
                                readContext(track) == null ? "-" : readContext(track).correlationId()
                        );
                    }

                    @Override
                    public void recoveryFailed(Throwable failure) {
                        TrackLoadContext history = readContext(track);
                        if (history != null && history.observation() != null) history.observation().failure();
                        if (history != null) track.setUserData(history.withFailure(failure));
                        LOGGER.warn("[NoRule] Recovery load failed: guildId={} correlationId={} initialCategory={} recoveryCategory={}",
                                guildId, history == null ? "-" : history.correlationId(), category,
                                YOUTUBE_FAILURE_CLASSIFIER.classify(failure).category());
                        if (isBilibiliTrack(track)
                                || BILIBILI_FAILURE_CLASSIFIER.isBilibiliSourceFailure(failure)) {
                            BilibiliFailureReport bilibiliFailure = BILIBILI_FAILURE_CLASSIFIER.classify(
                                    failure,
                                    BilibiliFailureStage.METADATA
                            );
                            logBilibiliFailure(guildId, bilibiliVideoId(track), bilibiliFailure, failure, observation(track));
                            notifyPlaybackFailure(guildId, title, bilibiliFailure.errorKey());
                            return;
                        }
                        if (isYoutubeTrack(track) || YOUTUBE_FAILURE_CLASSIFIER.isYoutubeSourceFailure(failure)) {
                            YoutubeFailureReport youtubeFailure = YOUTUBE_FAILURE_CLASSIFIER.classify(failure);
                            reportYoutubeObservation(guildId, youtubeVideoId(track), youtubeFailure, failure, observation(track), Stage.METADATA);
                            recordYoutubePlaybackFailure(youtubeFailure);
                            recordYoutubePrecheckFailure(track, youtubeFailure);
                            logYoutubeFailure(
                                    "recovery-load",
                                    guildId,
                                    youtubeVideoId(track),
                                    title,
                                    youtubeFailure,
                                    failure,
                                    history == null ? "-" : history.correlationId()
                            );
                            logFinalYoutubePlaybackFailure(guildId, track, failure);
                            notifyPlaybackFailure(guildId, title, youtubeFailure.errorKey());
                            return;
                        }
                        logPlaybackFailure(guildId, track, FAILURE_CLASSIFIER.classify(failure), failure);
                        notifyPlaybackFailure(guildId, title,
                                finalErrorKey == null ? TRACK_RECOVERY_FAILED_ERROR_KEY : finalErrorKey);
                    }

                    @Override
                    public void exhausted(int maxAttempts) {
                        var request = observation(track);
                        if (request != null) request.failure();
                        LOGGER.warn(
                                "[NoRule] Track recovery exhausted: guildId={} identifier={} maxAttempts={}",
                                guildId,
                                sanitizeInputForLog(track.getIdentifier()),
                                maxAttempts
                        );
                        TrackLoadContext history = readContext(track);
                        if (isYoutubeTrack(track) && history != null && !history.failures().isEmpty()) {
                            logFinalYoutubePlaybackFailure(guildId, track, history.failures().getLast());
                        }
                        notifyPlaybackFailure(guildId, title,
                                finalErrorKey == null ? TRACK_RECOVERY_EXHAUSTED_ERROR_KEY : finalErrorKey);
                    }
                }
        );
    }

    private TrackRecoveryService.RecoveryGateway recoveryGateway(long guildId, GuildMusicManager manager) {
        return new TrackRecoveryService.RecoveryGateway() {
            @Override
            public long playbackGeneration() {
                return manager.getScheduler().getPlaybackGeneration();
            }

            @Override
            public boolean isActive(Object track, long expectedGeneration) {
                return manager.isConnected()
                        && track instanceof AudioTrack audioTrack
                        && manager.getScheduler().isActiveTrack(audioTrack, expectedGeneration);
            }

            @Override
            public void pause(Object track, long expectedGeneration) {
                if (track instanceof AudioTrack audioTrack) {
                    manager.getScheduler().pauseIfCurrent(audioTrack, expectedGeneration);
                }
            }

            @Override
            public void reload(String identifier, TrackRecoveryService.RecoveryLoadHandler handler) {
                String inputError = validateInputForLoad(identifier);
                if (inputError != null) {
                    handler.failed(new IllegalArgumentException(inputError));
                    return;
                }
                long generation = manager.getScheduler().getPlaybackGeneration();
                TrackLoadContext recoveringContext = readContext(manager.getPlayer().getPlayingTrack());
                submitLoad(guildId, manager, identifier, "TRACK_RECOVERY userId="
                                + (recoveringContext == null ? null : recoveringContext.requesterId()),
                        recoveringContext == null ? null : recoveringContext.observation(),
                        () -> manager.isConnected() && trackRecoveryService.isRecoveryInProgress(guildId)
                                && manager.getScheduler().getPlaybackGeneration() == generation, new AudioLoadResultHandler() {
                    @Override
                    public void trackLoaded(AudioTrack loadedTrack) {
                        AudioTrack playbackTrack = preparePlaybackTrack(loadedTrack);
                        handler.loaded(playbackTrack, playbackTrack.isSeekable());
                    }

                    @Override
                    public void playlistLoaded(AudioPlaylist playlist) {
                        AudioTrack loadedTrack = playlist == null ? null
                                : (playlist.getSelectedTrack() != null
                                ? playlist.getSelectedTrack()
                                : (playlist.getTracks().isEmpty() ? null : playlist.getTracks().get(0)));
                        if (loadedTrack == null) {
                            handler.noMatches();
                        } else {
                            AudioTrack playbackTrack = preparePlaybackTrack(loadedTrack);
                            handler.loaded(playbackTrack, playbackTrack.isSeekable());
                        }
                    }

                    @Override
                    public void noMatches() {
                        handler.noMatches();
                    }

                    @Override
                    public void loadFailed(FriendlyException exception) {
                        handler.failed(exception);
                    }
                });
            }

            @Override
            public boolean replace(Object expectedTrack,
                                   Object replacement,
                                   long expectedGeneration,
                                   long resumePosition,
                                   TrackLoadContext context) {
                if (!(expectedTrack instanceof AudioTrack oldTrack) || !(replacement instanceof AudioTrack newTrack)) {
                    return false;
                }
                newTrack.setUserData(context);
                return manager.getScheduler().replaceIfCurrent(oldTrack, newTrack, expectedGeneration, resumePosition);
            }

            @Override
            public boolean skip(Object expectedTrack, long expectedGeneration) {
                if (expectedTrack instanceof AudioTrack audioTrack) {
                    return manager.isConnected() && manager.getScheduler().skipIfCurrent(audioTrack, expectedGeneration);
                }
                return false;
            }
        };
    }

    private void skipFailedTrack(long guildId, AudioTrack track) {
        var request = observation(track);
        if (request != null) request.failure();
        GuildMusicManager manager = musicManagers.get(guildId);
        if (manager == null || track == null) {
            return;
        }
        long generation = manager.getScheduler().getPlaybackGeneration();
        manager.getScheduler().skipIfCurrent(track, generation);
    }

    private void notifyPlaybackFailure(long guildId, String title, String rawError) {
        setAutoplayNotice(guildId, "LOAD_FAILED:" + rawError);
        BiConsumer<Long, PlaybackFailure> listener = playbackFailureListener;
        if (listener != null) {
            listener.accept(guildId, new PlaybackFailure(title, rawError));
        }
    }

    private void logPlaybackFailure(long guildId,
                                    AudioTrack track,
                                    AudioLoadFailureClassifier.Category category,
                                    Throwable exception) {
        reportGenericObservation(guildId, "-", playbackBackend(track), Stage.PLAYBACK, category, exception, observation(track));
    }

    public MusicPlaybackMetrics playbackMetrics() { return playbackMetrics; }

    public Map<Backend, Boolean> installedMusicBackends() {
        var backends = new EnumMap<Backend, Boolean>(Backend.class);
        backends.put(Backend.YOUTUBE_SOURCE, true);
        backends.put(Backend.SPOTIFY_API, spotifySourceEnabled);
        backends.put(Backend.SPOTIFY_PREVIEW, spotifySourceEnabled);
        backends.put(Backend.BILIBILI_API, true);
        backends.put(Backend.BILIBILI_CDN, true);
        backends.put(Backend.DIRECT_HTTP, directHttpSourceEnabled);
        for (Backend backend : List.of(Backend.SOUNDCLOUD, Backend.BANDCAMP, Backend.VIMEO, Backend.TWITCH,
                Backend.BEAM, Backend.NICO, Backend.LOCAL, Backend.GETYARN, Backend.YANDEX_MUSIC)) {
            backends.put(backend, playerManager.getSourceManagers().stream()
                    .anyMatch(manager -> sourceManagerName(backend).equals(manager.getSourceName())));
        }
        return Map.copyOf(backends);
    }

    private static String sourceManagerName(Backend backend) {
        return backend == Backend.YANDEX_MUSIC ? "yamusic" : backend.name().toLowerCase(java.util.Locale.ROOT);
    }

    public Map<String, String> bilibiliCircuitStates() {
        if (bilibiliSourceLifecycle == null) return Map.of();
        return Map.of("METADATA", bilibiliSourceLifecycle.breakerState(BilibiliFailureStage.METADATA),
                "CDN", bilibiliSourceLifecycle.breakerState(BilibiliFailureStage.CDN));
    }

    public Resources musicResources() {
        int players = 0;
        int connected = 0;
        int playing = 0;
        int idle = 0;
        int paused = 0;
        int loading = 0;
        int recovering = 0;
        int queued = 0;
        int preparing = 0;
        int fallbackPending = 0;
        int failedGuilds = 0;
        GuildSampleFailure firstFailure = null;
        for (var entry : musicManagers.entrySet()) {
            long guildId = entry.getKey();
            GuildMusicManager manager = entry.getValue();
            try {
                var snapshot = manager.getScheduler().monitoringSnapshot();
                boolean voiceConnected = manager.isConnected();
                var request = observation(snapshot.scheduled());
                boolean fallback = request != null && request.fallbackPending();
                boolean recovery = trackRecoveryService.isRecoveryInProgress(guildId);
                var loads = pendingPlaybackLoads.get(guildId);
                boolean pending = (loads != null && !loads.isEmpty()) || playlistLoads.hasPending(guildId);
                AudioTrack current = snapshot.current();
                var trackState = snapshot.state();
                if (musicManagers.get(guildId) != manager) continue;

                players++;
                if (voiceConnected) connected++;
                queued += snapshot.queued();
                if (snapshot.preparing()) preparing++;
                if (fallback) fallbackPending++;
                if (recovery) recovering++;
                else if (snapshot.paused()) paused++;
                else if (snapshot.preparing() || trackState == com.sedmelluq.discord.lavaplayer.track.AudioTrackState.LOADING
                        || (current == null && pending)) loading++;
                else if (current == null || trackState == com.sedmelluq.discord.lavaplayer.track.AudioTrackState.FINISHED) idle++;
                else playing++;
            } catch (RuntimeException failure) {
                players++;
                failedGuilds++;
                if (firstFailure == null) firstFailure = new GuildSampleFailure(guildId, failure);
            }
        }
        return new Resources(players, connected, playing, queued, pendingPlaybackLoads.values().stream()
                .mapToInt(Set::size).sum(), preparing, trackRecoveryService.activeRecoveries(), fallbackPending,
                idle, paused, loading, recovering, failedGuilds, firstFailure);
    }

    public record Resources(int players, int voiceConnections, int playing, int queuedTracks, int pendingLoads,
                            int preparations, int recoveries, int fallbacks, int idle, int paused, int loading,
                            int recovering, int failedGuilds, GuildSampleFailure firstFailure) {
        @Override
        public String toString() {
            return "Resources[players=" + players + ", voiceConnections=" + voiceConnections + ", playing=" + playing
                    + ", queuedTracks=" + queuedTracks + ", pendingLoads=" + pendingLoads + ", preparations=" + preparations
                    + ", recoveries=" + recoveries + ", fallbacks=" + fallbacks + ", idle=" + idle + ", paused=" + paused
                    + ", loading=" + loading + ", recovering=" + recovering + ", failedGuilds=" + failedGuilds + "]";
        }
    }

    public record GuildSampleFailure(long guildId, RuntimeException cause) { }

    public void collectPlaybackObservations(boolean closing) {
        for (var result : playbackMetrics.collect()) {
            var log = switch (result.result()) {
                case FAILED, TERMINATED_FAILED -> LOGGER.atError();
                default -> LOGGER.atDebug();
            };
            log.log("timestamp={} event=MUSIC_PLAYBACK_RESULT requestId={} correlationId={} guildId={} source={} "
                            + "actualBackend={} result={} retryCount={} fallbackCount={} durationMs={} "
                            + "requestOrigin={} mediaSource={} resolvedSource={} batchId={} trackId={} failureCategory={}",
                    result.at(), result.requestId(), result.correlationId(), result.guildId(), result.source(), result.backend(),
                    result.result(), result.retries(), result.fallbacks(), result.durationMs(), result.requestOrigin(),
                    result.source(), result.resolvedSource(), result.batchId(), result.trackId(), result.failureCategory());
        }
        failureLog.flush(closing);
    }

    Source requestSource(String label, String input) {
        if (BilibiliVideoIdentifier.isBilibiliInput(input)) return Source.BILIBILI;
        if ("spotify".equalsIgnoreCase(label) || (input != null
                && (SPOTIFY_URL_START_PATTERN.matcher(input).find() || input.regionMatches(true, 0, "spotify:", 0, 8)))) {
            return Source.SPOTIFY;
        }
        if (looksLikeYouTubeUrl(input)) return Source.YOUTUBE;
        return switch (label == null ? "" : label.toLowerCase(java.util.Locale.ROOT)) {
            case "bilibili" -> Source.BILIBILI;
            case "spotify" -> Source.SPOTIFY;
            case "youtube", "autoplay" -> Source.YOUTUBE;
            case "url", "http" -> Source.DIRECT_HTTP;
            case "soundcloud" -> Source.SOUNDCLOUD;
            case "bandcamp" -> Source.BANDCAMP;
            case "vimeo.com" -> Source.VIMEO;
            case "twitch.tv" -> Source.TWITCH;
            case "beam.pro", "mixer.com" -> Source.BEAM;
            case "nico.ms", "nicovideo.jp" -> Source.NICO;
            case "local" -> Source.LOCAL;
            case "getyarn.io" -> Source.GETYARN;
            case "music.yandex.ru", "music.yandex.com" -> Source.YANDEX_MUSIC;
            default -> input != null && input.startsWith(YT_SEARCH_PREFIX) ? Source.YOUTUBE : Source.OTHER;
        };
    }

    private static MusicPlaybackMetrics.RequestOrigin requestOrigin(String source) {
        return switch (source) {
            case "/play", "play:pick" -> MusicPlaybackMetrics.RequestOrigin.SLASH_COMMAND;
            case "prefix play" -> MusicPlaybackMetrics.RequestOrigin.PREFIX_COMMAND;
            case "music-panel" -> MusicPlaybackMetrics.RequestOrigin.MUSIC_PANEL;
            case "PLAYLIST_LOAD" -> MusicPlaybackMetrics.RequestOrigin.PLAYLIST_LOAD;
            case "AUTOPLAY" -> MusicPlaybackMetrics.RequestOrigin.AUTOPLAY;
            default -> MusicPlaybackMetrics.RequestOrigin.OTHER;
        };
    }

    private Backend metadataBackend(Source source, String identifier) {
        var loaderSource = requestSource(null, identifier);
        if (loaderSource != Source.OTHER) source = loaderSource;
        return switch (source) {
            case BILIBILI -> Backend.BILIBILI_API;
            case SPOTIFY -> Backend.SPOTIFY_API;
            case YOUTUBE -> Backend.YOUTUBE_SOURCE;
            case DIRECT_HTTP -> Backend.DIRECT_HTTP;
            case OTHER, SOUNDCLOUD, BANDCAMP, VIMEO, TWITCH, BEAM, NICO, LOCAL, GETYARN, YANDEX_MUSIC -> Backend.valueOf(source.name());
        };
    }

    private Backend playbackBackend(AudioTrack track) {
        if (isBilibiliTrack(track)) return Backend.BILIBILI_CDN;
        if (isYoutubeTrack(track)) return Backend.valueOf(youtubePlaybackTrackFactory.backend().name());
        if (track instanceof com.github.topi314.lavasrc.mirror.MirroringAudioTrack mirror && !mirror.isPreview()) {
            // Production Spotify mirror providers are both ytsearch queries.
            return Backend.YOUTUBE_SOURCE;
        }
        if (track == null || track.getSourceManager() == null) return Backend.OTHER;
        return switch (track.getSourceManager().getSourceName()) {
            case "http" -> Backend.DIRECT_HTTP;
            case "soundcloud" -> Backend.SOUNDCLOUD;
            case "bandcamp" -> Backend.BANDCAMP;
            case "vimeo" -> Backend.VIMEO;
            case "twitch" -> Backend.TWITCH;
            case "beam" -> Backend.BEAM;
            case "nico" -> Backend.NICO;
            case "local" -> Backend.LOCAL;
            case "spotify" -> Backend.SPOTIFY_PREVIEW;
            case "getyarn" -> Backend.GETYARN;
            case "yamusic" -> Backend.YANDEX_MUSIC;
            default -> Backend.OTHER;
        };
    }

    private Request observation(AudioTrack track) {
        var context = readContext(track);
        return context == null ? null : context.observation();
    }

    private void reportGenericObservation(long guildId, String id, Backend backend, Stage stage,
                                          AudioLoadFailureClassifier.Category category, Throwable cause, Request observation) {
        boolean affectsHealth = switch (category) {
            case INVALID_INPUT, UNSUPPORTED_SOURCE, UNSUPPORTED_FORMAT, HTTP_NOT_FOUND, SPOTIFY_GENERATED_PLAYLIST_UNAVAILABLE,
                    SPOTIFY_RESTRICTED_OR_PERSONALIZED, SPOTIFY_PLAYLIST_EMPTY, SPOTIFY_PLAYLIST_PRIVATE,
                    SPOTIFY_PLAYLIST_UNAVAILABLE, UNKNOWN -> false;
            default -> true;
        };
        reportObservedFailure(guildId, id, backend, backend, stage, category.name(), FAILURE_CLASSIFIER.httpStatus(cause),
                FAILURE_CLASSIFIER.isRecoverable(category), cause, observation, affectsHealth);
    }

    private void reportYoutubeObservation(long guildId, String id, YoutubeFailureReport report, Throwable cause,
                                          Request observation, Stage stage) {
        Backend configured = Backend.valueOf(youtubePlaybackTrackFactory.backend().name());
        Backend actual = switch (YOUTUBE_FAILURE_CLASSIFIER.provider(cause)) {
            case "COMPANION" -> Backend.COMPANION;
            case "YOUTUBE_SOURCE" -> Backend.YOUTUBE_SOURCE;
            default -> stage == Stage.METADATA ? Backend.YOUTUBE_SOURCE
                    : observation != null && observation.backend() != null ? observation.backend() : configured;
        };
        boolean affectsHealth = switch (report.category()) {
            case VIDEO_UNAVAILABLE, VIDEO_PRIVATE, VIDEO_AGE_RESTRICTED, REGION_RESTRICTED,
                    SOURCE_COOLDOWN, ADMISSION_BUSY, LOGIN_REQUIRED, UNKNOWN -> false;
            default -> true;
        };
        if (report.category() == YoutubeFailureCategory.COMPANION_AUTH_FAILED) stage = Stage.AUTHENTICATION;
        reportObservedFailure(guildId, id, configured, actual, stage, report.category().name(), report.httpStatus(),
                report.allowsPlaybackRecovery(effectiveYoutubeAuthMode), cause, observation, affectsHealth);
    }

    private void reportObservedFailure(long guildId, String id, Backend configured, Backend actual, Stage stage,
                                       String category, Integer status, boolean retryable, Throwable cause,
                                       Request request, boolean affectsHealth) {
        if (request != null) request.error(actual, stage, category, affectsHealth, id);
        else if (affectsHealth) playbackMetrics.observe(actual, stage, category, guildId, id);
        String source = request == null ? switch (configured) {
            case COMPANION, YOUTUBE_SOURCE, EJS_CIPHER -> Source.YOUTUBE.name();
            case BILIBILI_API, BILIBILI_CDN -> Source.BILIBILI.name();
            case SPOTIFY_API -> Source.SPOTIFY.name();
            case SPOTIFY_PREVIEW -> Source.SPOTIFY.name();
            default -> configured.name();
        } : request.source().name();
        String requestId = request == null ? "-" : request.id();
        failureLog.report(new MusicFailureLog.Failure(source, configured.name(), actual.name(), stage.name(), category, status, retryable),
                new MusicFailureLog.Context(requestId, requestId, guildId, sanitizeInputForLog(id),
                        request == null ? 0 : request.retries(), request != null && request.hadFallback(),
                        request == null ? 0 : request.durationMillis()), cause);
    }

    private boolean isYoutubeLoadAttempt(String userInput,
                                         String identifier,
                                         String sourceLabel,
                                         Throwable failure) {
        if (YOUTUBE_FAILURE_CLASSIFIER.isYoutubeSourceFailure(failure)) {
            return true;
        }
        if (looksLikeYouTubeUrl(userInput) || looksLikeYouTubeUrl(identifier)) {
            return true;
        }
        String resolved = identifier == null ? "" : identifier.trim();
        return resolved.regionMatches(true, 0, YT_SEARCH_PREFIX, 0, YT_SEARCH_PREFIX.length())
                || "youtube".equalsIgnoreCase(normalizeSourceLabel(sourceLabel));
    }

    private boolean isBilibiliLoadAttempt(String userInput,
                                          String identifier,
                                          String sourceLabel,
                                          Throwable failure) {
        return BILIBILI_FAILURE_CLASSIFIER.isBilibiliSourceFailure(failure)
                || BilibiliVideoIdentifier.isBilibiliInput(userInput)
                || BilibiliVideoIdentifier.isBilibiliInput(identifier)
                || "bilibili".equalsIgnoreCase(normalizeSourceLabel(sourceLabel));
    }

    private boolean isBilibiliTrack(AudioTrack track) {
        AudioSourceManager sourceManager = track == null ? null : track.getSourceManager();
        return sourceManager != null && "bilibili".equalsIgnoreCase(sourceManager.getSourceName());
    }

    private String bilibiliVideoId(AudioTrack track) {
        if (track == null) {
            return "-";
        }
        String identifier = track.getIdentifier();
        if (identifier != null && identifier.regionMatches(true, 0, "BV", 0, 2)) {
            return identifier;
        }
        AudioTrackInfo info = track.getInfo();
        return BilibiliVideoIdentifier.from(info == null ? null : info.uri)
                .map(BilibiliVideoIdentifier.VideoRequest::bvid)
                .orElse("-");
    }

    private void logBilibiliFailure(long guildId,
                                    String input,
                                    BilibiliFailureReport failure,
                                    Throwable exception,
                                    Request observation) {
        String videoId = BilibiliVideoIdentifier.from(input)
                .map(BilibiliVideoIdentifier.VideoRequest::bvid)
                .orElseGet(() -> input != null && input.regionMatches(true, 0, "BV", 0, 2)
                        ? input
                        : "-");
        String selectionDiagnostics = "UNKNOWN";
        for (Throwable current = exception; current != null; current = current.getCause()) {
            if (current instanceof BilibiliRequestException requestFailure) {
                if (!requestFailure.videoId().isBlank()) videoId = requestFailure.videoId();
                if (requestFailure.category().isAudioSelectionFailure()) {
                    // The selector builds bounded diagnostics from numeric fields, validated labels and
                    // URL-presence flags. Preserve these fields instead of the generic 300-character cap.
                    selectionDiagnostics = requestFailure.getMessage();
                }
                break;
            }
        }
        String breakerState = bilibiliSourceLifecycle == null ? "UNKNOWN" : bilibiliSourceLifecycle.breakerState(failure.stage());
        var stage = switch (failure.stage()) {
            case METADATA, SHORT_URL_RESOLVE -> Stage.METADATA;
            case PLAY_URL, AUDIO_SELECTION -> Stage.STREAM;
            case CDN -> Stage.CDN;
            default -> Stage.PLAYBACK;
        };
        var backend = stage == Stage.CDN || stage == Stage.PLAYBACK ? Backend.BILIBILI_CDN : Backend.BILIBILI_API;
        reportObservedFailure(guildId, videoId, backend, backend, stage, failure.category().name(),
                failure.httpStatus() > 0 ? failure.httpStatus() : null, failure.retryable(), exception, observation,
                failure.breakerFailure() && failure.httpStatus() != 404);
        if (failure.category().isAudioSelectionFailure()) {
            LOGGER.warn("[Bilibili] PLAYBACK_FAILED guildId={} videoId={} stage={} category={} breakerState={} retryable={} diagnostics={}",
                    guildId, sanitizeInputForLog(videoId), failure.stage(), failure.category(), breakerState,
                    failure.retryable(), selectionDiagnostics);
            return;
        }
        String summary = "[NoRule] Bilibili request rejected: guildId=" + guildId
                + " videoId=" + sanitizeInputForLog(videoId)
                + " stage=" + failure.stage()
                + " httpStatus=" + failure.httpStatus()
                + " category=" + failure.category()
                + " breakerState=" + breakerState
                + " retryable=" + failure.retryable()
                + " message=" + safeExceptionMessage(exception)
                + " rootCause=" + rootCauseDetails(exception);
        LOGGER.warn(summary);
    }

    private boolean requiresYoutubePlayback(AudioTrack track) {
        // Both configured Spotify mirror queries use ytsearch. Previews play on Spotify itself.
        if (track instanceof com.github.topi314.lavasrc.mirror.MirroringAudioTrack mirror)
            return !mirror.isPreview();
        return isYoutubeTrack(track);
    }

    private boolean isYoutubeTrack(AudioTrack track) {
        if (track == null) {
            return false;
        }
        AudioSourceManager sourceManager = track.getSourceManager();
        if (sourceManager != null) return "youtube".equalsIgnoreCase(sourceManager.getSourceName());
        AudioTrackInfo info = track.getInfo();
        if (info != null && (looksLikeYouTubeUrl(info.uri)
                || YouTubePlaybackPrecheckService.isValidVideoId(info.identifier))) {
            return true;
        }
        TrackLoadContext context = readContext(track);
        return context != null
                && ("youtube".equalsIgnoreCase(context.sourceName())
                || looksLikeYouTubeUrl(context.resolvedIdentifier()));
    }

    private String youtubeVideoId(AudioTrack track) {
        if (track == null) {
            return null;
        }
        AudioTrackInfo info = track.getInfo();
        if (info != null) {
            if (YouTubePlaybackPrecheckService.isValidVideoId(info.identifier)) {
                return info.identifier.trim();
            }
            String uriVideoId = extractYouTubeVideoId(info.uri);
            if (uriVideoId != null) {
                return uriVideoId;
            }
        }
        TrackLoadContext context = readContext(track);
        if (context == null) {
            return null;
        }
        if (YouTubePlaybackPrecheckService.isValidVideoId(context.resolvedIdentifier())) {
            return context.resolvedIdentifier();
        }
        return extractYouTubeVideoId(context.resolvedIdentifier());
    }

    private void recordYoutubePrecheckFailure(AudioTrack track, YoutubeFailureReport failure) {
        String videoId = youtubeVideoId(track);
        if (videoId != null) {
            youtubePrecheckService.recordPlaybackFailure(videoId, failure);
        }
    }

    private void recordFailedYoutubeCandidate(String videoId, YoutubeFailureReport failure) {
        if (failure.recoveryClass() != YoutubeRecoveryClass.PERMANENT
                || !YouTubePlaybackPrecheckService.isValidVideoId(videoId)) {
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (failedYoutubeCandidates) {
            failedYoutubeCandidates.values().removeIf(expiresAt -> expiresAt <= now);
            failedYoutubeCandidates.remove(videoId);
            failedYoutubeCandidates.put(videoId, now + FAILED_CANDIDATE_TTL_MS);
            while (failedYoutubeCandidates.size() > MAX_FAILED_CANDIDATES) {
                failedYoutubeCandidates.remove(failedYoutubeCandidates.keySet().iterator().next());
            }
        }
    }

    private boolean isFailedYoutubeCandidate(AudioTrack track) {
        String videoId = youtubeVideoId(track);
        synchronized (failedYoutubeCandidates) {
            Long expiresAt = failedYoutubeCandidates.get(videoId);
            if (expiresAt == null) return false;
            if (expiresAt > System.currentTimeMillis()) return true;
            failedYoutubeCandidates.remove(videoId);
            return false;
        }
    }

    private void recordYoutubePlaybackFailure(YoutubeFailureReport failure) {
        if (failure != null) {
            youtubePlaybackFailureCounters.get(failure.category()).increment();
        }
    }

    public Map<YoutubeFailureCategory, Long> getYoutubePlaybackFailureCounts() {
        Map<YoutubeFailureCategory, Long> snapshot = new EnumMap<>(YoutubeFailureCategory.class);
        youtubePlaybackFailureCounters.forEach((category, counter) -> snapshot.put(category, counter.sum()));
        return Map.copyOf(snapshot);
    }

    private void logYoutubeFailure(String stage,
                                   long guildId,
                                   String videoId,
                                   String title,
                                   YoutubeFailureReport failure,
                                   Throwable exception) {
        logYoutubeFailure(stage, guildId, videoId, title, failure, exception, java.util.UUID.randomUUID().toString());
    }

    private void logYoutubeFailure(String stage, long guildId, String videoId, String title,
                                   YoutubeFailureReport failure, Throwable exception, String correlationId) {
        YoutubeFailureReport report = failure == null
                ? YOUTUBE_FAILURE_CLASSIFIER.classify(exception)
                : failure;
        recordFailedYoutubeCandidate(videoId, report);
        String summary = "[NoRule] YouTube " + stage + " attempt failed:"
                + " correlationId=" + correlationId
                + " guildId=" + guildId
                + " videoId=" + sanitizeInputForLog(videoId)
                + " title=" + sanitizeInputForLog(title)
                + " category=" + report.category()
                + " recoveryClass=" + report.recoveryClass()
                + " clients=" + report.clientsSummary();
        var attemptLog = report.category() != YoutubeFailureCategory.UNKNOWN
                ? LOGGER.atDebug() : LOGGER.atWarn();
        attemptLog.log(summary + " configuredBackend=" + youtubePlaybackTrackFactory.backend()
                + " provider=" + YOUTUBE_FAILURE_CLASSIFIER.provider(exception)
                + " stage=" + (stage.contains("load") ? "METADATA_DISCOVERY"
                    : report.category() == YoutubeFailureCategory.DECODER_FAILURE ? "AUDIO_DECODING" : "STREAM_EXTRACTION")
                + " httpStatus=" + report.httpStatus()
                + " reason=" + YOUTUBE_FAILURE_CLASSIFIER.safeDescription(exception));
        for (YoutubeClientFailure client : report.clientFailures()) {
            var clientLog = report.category() != YoutubeFailureCategory.UNKNOWN
                    ? LOGGER.atDebug() : LOGGER.atWarn();
            clientLog.log("[NoRule] YouTube client failure: correlationId={} guildId={} videoId={} client={} category={} httpStatus={} reason={}",
                    correlationId, guildId, sanitizeInputForLog(videoId), client.clientName(), client.category(),
                    client.httpStatus(), client.safeMessage());
        }
    }

    private void logFinalYoutubePlaybackFailure(long guildId, AudioTrack track, Throwable failure) {
        TrackLoadContext context = readContext(track);
        YoutubeFailureReport report = YOUTUBE_FAILURE_CLASSIFIER.classify(failure);
        String actualBackend = YOUTUBE_FAILURE_CLASSIFIER.provider(failure);
        boolean fallbackAttempted = youtubePlaybackTrackFactory.backend() == YouTubePlaybackBackend.COMPANION
                && "YOUTUBE_SOURCE".equals(actualBackend);
        var finalLog = report.recoveryClass() == YoutubeRecoveryClass.PERMANENT
                ? LOGGER.atInfo() : LOGGER.atWarn();
        finalLog.log("event=YOUTUBE_PLAYBACK_FAILED guildId={} videoId={} configuredBackend={} actualBackend={} "
                        + "failureCategory={} httpStatus={} fallbackAttempted={} retryCount={} correlationId={}",
                guildId, sanitizeInputForLog(youtubeVideoId(track)), youtubePlaybackTrackFactory.backend(), actualBackend,
                report.category(), report.httpStatus(), fallbackAttempted,
                context == null ? 0 : context.recoveryAttempts(), context == null ? "-" : context.correlationId());
        if (LOGGER.isDebugEnabled()) {
            var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
            var causes = new java.util.ArrayDeque<Throwable>();
            if (failure != null) causes.add(failure);
            while (!causes.isEmpty() && seen.size() < 64) {
                Throwable cause = causes.removeFirst();
                if (!seen.add(cause)) continue;
                // Raw Throwable rendering can include signed media URLs in nested messages.
                LOGGER.debug("YouTube playback diagnostic: correlationId={} failureType={} reason={} stack={}",
                        context == null ? "-" : context.correlationId(), cause.getClass().getSimpleName(),
                        YOUTUBE_FAILURE_CLASSIFIER.safeDescription(cause), java.util.Arrays.toString(cause.getStackTrace()));
                if (cause.getCause() != null) causes.add(cause.getCause());
                for (Throwable suppressed : cause.getSuppressed()) if (causes.size() < 64) causes.add(suppressed);
            }
        }
    }

    private String trackTitle(AudioTrack track) {
        return track == null || track.getInfo() == null || track.getInfo().title == null
                ? "-"
                : track.getInfo().title;
    }

    public record PlaybackFailure(String title, String rawError) {
    }

    private void handleQueueExhausted(long guildId, AudioTrack endedTrack) {
        if (playlistLoads.hasPending(guildId)) {
            if (endedTrack != null) deferredAutoplaySeeds.compute(guildId, (id, previous) ->
                    playlistLoads.hasPending(id) ? endedTrack.makeClone() : previous);
            return;
        }
        if (endedTrack == null || !autoplayEnabledChecker.test(guildId)) {
            clearAutoplayNotice(guildId);
            return;
        }
        GuildMusicManager guildMusicManager = musicManagers.get(guildId);
        if (guildMusicManager == null || !guildMusicManager.isConnected()) {
            return;
        }
        long generation = guildMusicManager.getScheduler().getPlaybackGeneration();
        if (!guildMusicManager.getScheduler().isIdle(generation)) {
            return;
        }
        String query = buildAutoplayQuery(endedTrack);
        if (query.isBlank()) {
            setAutoplayNotice(guildId, "NO_MATCH");
            return;
        }
        // Searching the full song title may return only the seed itself. Broaden once
        // to the artist before reporting that there are no recommendations.
        String fallbackQuery = stripNoise(endedTrack.getInfo().author);
        if (fallbackQuery.length() > 180) {
            fallbackQuery = fallbackQuery.substring(0, 180);
        }
        if (fallbackQuery.equalsIgnoreCase(query)) {
            fallbackQuery = null;
        }
        var progress = new LoadProgress(null, "AUTOPLAY");
        progress.observation = playbackMetrics.begin(Source.YOUTUBE, guildId, null, requestOrigin(progress.source), null, null);
        loadAutoplayCandidate(guildId, guildMusicManager, endedTrack, YT_SEARCH_PREFIX + query, fallbackQuery, generation, progress);
    }

    private void loadAutoplayCandidate(long guildId,
                                       GuildMusicManager guildMusicManager,
                                       AudioTrack seedTrack,
                                       String identifier,
                                       String fallbackQuery,
                                       long generation, LoadProgress progress) {
        var request = progress.observation;
        loadPlaybackItem(guildId, guildMusicManager, identifier, "AUTOPLAY", progress, new AudioLoadResultHandler() {
            @Override
            public void trackLoaded(AudioTrack track) {
                if (!isAutoplayRequestCurrent(guildId, guildMusicManager, generation)) {
                    request.cancel(false);
                    return;
                }
                request.metadata(Backend.YOUTUBE_SOURCE, true);
                if (isLikelySameTrack(seedTrack, track) || isFailedYoutubeCandidate(track)) {
                    if (tryFallback()) {
                        return;
                    }
                    noCandidate();
                    return;
                }
                if (wasRecentlyPlayed(guildId, track) && tryFallback()) {
                    return;
                }
                queueAutoplayTrack(guildId, guildMusicManager, track, generation, request);
            }

            @Override
            public void playlistLoaded(AudioPlaylist playlist) {
                if (!isAutoplayRequestCurrent(guildId, guildMusicManager, generation)) {
                    request.cancel(false);
                    return;
                }
                if (playlist.getTracks().isEmpty()) {
                    if (tryFallback()) {
                        return;
                    }
                    noCandidate();
                    return;
                }
                request.metadata(Backend.YOUTUBE_SOURCE, true);
                AudioTrack candidate = playlist.getTracks().stream()
                        .filter(track -> !isFailedYoutubeCandidate(track))
                        .filter(track -> !isLikelySameTrack(seedTrack, track))
                        .filter(track -> !wasRecentlyPlayed(guildId, track))
                        .max(Comparator.comparingInt(track -> scoreAutoplayCandidate(seedTrack, track)))
                        .orElse(null);
                if (candidate == null) {
                    candidate = playlist.getTracks().stream()
                            .filter(track -> !isFailedYoutubeCandidate(track))
                            .filter(track -> !isLikelySameTrack(seedTrack, track))
                            .max(Comparator.comparingInt(track -> scoreAutoplayCandidate(seedTrack, track)))
                            .orElse(null);
                    if (candidate == null) {
                        if (tryFallback()) {
                            return;
                        }
                        noCandidate();
                        return;
                    }
                }
                queueAutoplayTrack(guildId, guildMusicManager, candidate, generation, request);
            }

            @Override
            public void noMatches() {
                if (!isAutoplayRequestCurrent(guildId, guildMusicManager, generation)) {
                    request.cancel(false);
                    return;
                }
                if (tryFallback()) {
                    return;
                }
                noCandidate();
            }

            @Override
            public void loadFailed(FriendlyException exception) {
                if (!isAutoplayRequestCurrent(guildId, guildMusicManager, generation)) {
                    request.cancel(false);
                    return;
                }
                YoutubeFailureReport youtubeFailure = YOUTUBE_FAILURE_CLASSIFIER.classify(exception);
                reportYoutubeObservation(guildId, extractYouTubeVideoId(identifier), youtubeFailure, exception, request, Stage.METADATA);
                if (tryFallback()) {
                    return;
                }
                request.metadata(Backend.YOUTUBE_SOURCE, false);
                request.failure();
                logYoutubeFailure(
                        "autoplay-load",
                        guildId,
                        extractYouTubeVideoId(identifier),
                        "-",
                        youtubeFailure,
                        exception,
                        request.id()
                );
                setAutoplayNotice(guildId, "LOAD_FAILED:" + youtubeFailure.errorKey());
            }

            private boolean tryFallback() {
                if (fallbackQuery == null || fallbackQuery.isBlank()) {
                    return false;
                }
                request.fallback();
                loadAutoplayCandidate(
                        guildId,
                        guildMusicManager,
                        seedTrack,
                        YT_SEARCH_PREFIX + fallbackQuery,
                        null,
                        generation,
                        progress
                );
                return true;
            }

            private void noCandidate() {
                request.metadata(Backend.YOUTUBE_SOURCE, false);
                request.failure();
                setAutoplayNotice(guildId, "NO_MATCH");
            }
        });
    }

    private boolean isAutoplayRequestCurrent(long guildId, GuildMusicManager manager, long generation) {
        return autoplayEnabledChecker.test(guildId)
                && manager.isConnected()
                && manager.getScheduler().isIdle(generation);
    }

    private void queueAutoplayTrack(long guildId, GuildMusicManager guildMusicManager, AudioTrack track, long generation,
                                   Request request) {
        if (isFailedYoutubeCandidate(track)) {
            request.failure();
            setAutoplayNotice(guildId, "NO_MATCH");
            return;
        }
        YouTubePlaybackPrecheckResult precheck = precheckTrack(track, "youtube");
        if (!isAutoplayRequestCurrent(guildId, guildMusicManager, generation)) {
            request.cancel(false);
            return;
        }
        if (!precheck.allowsQueue()) {
            request.failure();
            setAutoplayNotice(guildId, "LOAD_FAILED:" + mapYouTubePrecheckFailure(precheck));
            return;
        }
        applyTrackMetadata(track, "autoplay", null, "AutoPlay");
        TrackLoadContext context = readContext(track);
        if (context != null && request.attach()) {
            track.setUserData(context.withRequestTrace(guildId, request.id(), "-", "AUTOPLAY").withObservation(request));
        }
        if (guildMusicManager.getScheduler().queueIfIdle(preparePlaybackTrack(track), generation)) {
            clearAutoplayNotice(guildId);
        } else {
            request.cancel(false);
        }
    }

    private void setAutoplayNotice(long guildId, String message) {
        if (message == null || message.isBlank()) {
            autoplayNoticeByGuild.remove(guildId);
        } else {
            autoplayNoticeByGuild.put(guildId, message);
        }
        notifyStateChanged(guildId);
    }

    private boolean isLikelySameTrack(AudioTrack leftTrack, AudioTrack rightTrack) {
        if (leftTrack == null || rightTrack == null || leftTrack.getInfo() == null || rightTrack.getInfo() == null) {
            return false;
        }
        AudioTrackInfo left = leftTrack.getInfo();
        AudioTrackInfo right = rightTrack.getInfo();
        if (left.identifier != null && !left.identifier.isBlank() && left.identifier.equalsIgnoreCase(right.identifier)) {
            return true;
        }
        if (left.uri != null && !left.uri.isBlank() && left.uri.equalsIgnoreCase(right.uri)) {
            return true;
        }
        String leftTitle = left.title == null ? "" : left.title.trim();
        String rightTitle = right.title == null ? "" : right.title.trim();
        String leftAuthor = left.author == null ? "" : left.author.trim();
        String rightAuthor = right.author == null ? "" : right.author.trim();
        return !leftTitle.isBlank()
                && leftTitle.equalsIgnoreCase(rightTitle)
                && !leftAuthor.isBlank()
                && leftAuthor.equalsIgnoreCase(rightAuthor);
    }

    private boolean wasRecentlyPlayed(long guildId, AudioTrack candidateTrack) {
        MusicDataService.PlaybackEntry snapshot = snapshotTrack(candidateTrack);
        return musicDataService.wasRecentlyPlayed(guildId, snapshot, 10);
    }

    private int scoreAutoplayCandidate(AudioTrack seedTrack, AudioTrack candidateTrack) {
        if (seedTrack == null || candidateTrack == null || seedTrack.getInfo() == null || candidateTrack.getInfo() == null) {
            return Integer.MIN_VALUE;
        }
        AudioTrackInfo seed = seedTrack.getInfo();
        AudioTrackInfo candidate = candidateTrack.getInfo();
        int score = 0;

        String seedAuthor = normalizeComparableText(seed.author);
        String candidateAuthor = normalizeComparableText(candidate.author);
        if (!seedAuthor.isBlank() && !candidateAuthor.isBlank()) {
            if (seedAuthor.equals(candidateAuthor)) {
                score += 60;
            } else if (seedAuthor.contains(candidateAuthor) || candidateAuthor.contains(seedAuthor)) {
                score += 35;
            }
        }

        Set<String> seedTokens = comparableTokens(seed.title);
        Set<String> candidateTokens = comparableTokens(candidate.title);
        int overlap = 0;
        for (String token : seedTokens) {
            if (candidateTokens.contains(token)) {
                overlap++;
            }
        }
        score += Math.min(30, overlap * 6);

        String seedSource = normalizeComparableText(seed.uri);
        String candidateSource = normalizeComparableText(candidate.uri);
        if (!seedSource.isBlank() && !candidateSource.isBlank()) {
            if ((seedSource.contains("youtube") || seedSource.contains("youtu be"))
                    && (candidateSource.contains("youtube") || candidateSource.contains("youtu be"))) {
                score += 8;
            } else if (seedSource.contains("soundcloud") && candidateSource.contains("soundcloud")) {
                score += 8;
            }
        }

        long durationGap = Math.abs(Math.max(0L, seedTrack.getDuration()) - Math.max(0L, candidateTrack.getDuration()));
        if (durationGap <= 30_000L) {
            score += 8;
        } else if (durationGap <= 90_000L) {
            score += 4;
        }
        return score;
    }

    private String extractYouTubeVideoId(String uriText) {
        if (uriText == null || uriText.isBlank()) {
            return null;
        }
        if (YouTubePlaybackPrecheckService.isValidVideoId(uriText)) {
            return uriText.trim();
        }
        try {
            URI uri = URI.create(uriText.trim());
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
            if (host.contains("youtube.com")) {
                String query = uri.getRawQuery();
                if (query == null || query.isBlank()) {
                    return null;
                }
                for (String pair : query.split("&")) {
                    String[] keyValue = pair.split("=", 2);
                    if (keyValue.length == 2 && "v".equalsIgnoreCase(keyValue[0]) && !keyValue[1].isBlank()) {
                        return keyValue[1];
                    }
                }
                return null;
            }
            if (host.contains("youtu.be")) {
                String path = uri.getPath();
                if (path == null || path.isBlank()) {
                    return null;
                }
                String value = path.startsWith("/") ? path.substring(1) : path;
                int slash = value.indexOf('/');
                return slash >= 0 ? value.substring(0, slash) : value;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void resumeIfPaused(AudioPlayer player, long guildId) {
        if (player.isPaused()) {
            player.setPaused(false);
            notifyStateChanged(guildId);
        }
    }

    private String buildAutoplayQuery(AudioTrack endedTrack) {
        AudioTrackInfo info = endedTrack.getInfo();
        if (info == null) {
            return "";
        }
        String title = stripNoise(info.title);
        String author = stripNoise(info.author);
        String query = (author + " " + title).trim();
        return query.length() > 180 ? query.substring(0, 180) : query;
    }

    private void applyTrackMetadata(AudioTrack track, String sourceLabel, Long requesterId, String requesterName) {
        String inferredInput = track == null || track.getInfo() == null ? "" : track.getInfo().uri;
        applyTrackMetadata(track, sourceLabel, requesterId, requesterName, inferredInput, inferredInput);
    }

    private void applyTrackMetadata(AudioTrack track,
                                    String sourceLabel,
                                    Long requesterId,
                                    String requesterName,
                                    String originalInput,
                                    String loadIdentifier) {
        if (track == null) {
            return;
        }
        track.setUserData(new TrackLoadContext(
                originalInput,
                resolveRecoveryIdentifier(track, loadIdentifier),
                normalizeSourceLabel(sourceLabel),
                requesterId,
                requesterName,
                0
        ));
    }

    private TrackLoadContext readContext(AudioTrack track) {
        if (track == null) return null;
        Object userData = track.getUserData();
        if (userData instanceof TrackLoadContext context) {
            return context;
        }
        if (userData instanceof String legacySource) {
            String identifier = resolveRecoveryIdentifier(track, track.getIdentifier());
            return new TrackLoadContext(identifier, identifier, normalizeSourceLabel(legacySource), null, "", 0);
        }
        return null;
    }

    private String resolveRecoveryIdentifier(AudioTrack track, String fallback) {
        AudioSourceManager sourceManager = track == null ? null : track.getSourceManager();
        if (sourceManager != null
                && "bilibili".equalsIgnoreCase(sourceManager.getSourceName())
                && fallback != null
                && !fallback.isBlank()) {
            return fallback;
        }
        if (track != null && track.getIdentifier() != null && !track.getIdentifier().isBlank()) {
            return track.getIdentifier();
        }
        if (track != null && track.getInfo() != null && track.getInfo().uri != null && !track.getInfo().uri.isBlank()) {
            return track.getInfo().uri;
        }
        return fallback == null ? "" : fallback;
    }

    private String normalizeSourceLabel(String sourceLabel) {
        return sourceLabel == null || sourceLabel.isBlank() ? "youtube" : sourceLabel;
    }

    private MusicDataService.PlaybackEntry snapshotTrack(AudioTrack track) {
        if (track == null || track.getInfo() == null) {
            return null;
        }
        AudioTrackInfo info = track.getInfo();
        TrackLoadContext context = readContext(track);
        String source = context == null ? normalizeSourceLabel(null) : context.sourceName();
        Long requesterId = context == null ? null : context.requesterId();
        String requesterName = context == null ? "" : context.requesterName();
        return new MusicDataService.PlaybackEntry(
                Instant.now().toEpochMilli(),
                info.title,
                info.author,
                source,
                info.uri,
                resolveArtworkUrl(track),
                Math.max(0L, track.getDuration()),
                requesterId,
                requesterName
        );
    }

    private String resolveArtworkUrl(AudioTrack track) {
        if (track == null) {
            return null;
        }
        AudioTrackInfo info = track.getInfo();
        if (info != null && info.artworkUrl != null && !info.artworkUrl.isBlank()) {
            return info.artworkUrl;
        }
        if (info == null || info.uri == null || info.uri.isBlank()) {
            return null;
        }
        String videoId = extractYouTubeVideoId(info.uri);
        if (videoId != null && !videoId.isBlank()) {
            return "https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg";
        }
        return null;
    }

    private String playlistIdentifier(MusicDataService.PlaybackEntry entry) {
        if (entry == null) {
            return null;
        }
        String uri = entry.uri() == null ? "" : entry.uri().trim();
        if (!uri.isBlank()) {
            if (looksLikeYouTubeUrl(uri)) {
                return normalizeYouTubePlaybackUrl(uri);
            }
            return uri;
        }
        String query = (stripNoise(entry.author()) + " " + stripNoise(entry.title())).trim();
        if (query.isBlank()) {
            return null;
        }
        return YT_SEARCH_PREFIX + query;
    }

    private String normalizeComparableText(String value) {
        if (value == null) {
            return "";
        }
        return value.toLowerCase().replaceAll("[^\\p{IsAlphabetic}\\p{IsDigit}]+", " ").trim();
    }

    private Set<String> comparableTokens(String value) {
        String normalized = normalizeComparableText(stripNoise(value));
        if (normalized.isBlank()) {
            return Set.of();
        }
        return List.of(normalized.split("\\s+")).stream()
                .filter(token -> token.length() >= 2)
                .limit(12)
                .collect(Collectors.toSet());
    }

    private String stripNoise(String value) {
        if (value == null) {
            return "";
        }
        return value
                .replaceAll("(?i)\\b(official|audio|video|lyrics|lyric video|mv|hd|4k|visualizer)\\b", " ")
                .replaceAll("[\\[\\](){}|]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    static String normalizeRepeatedSpotifyUrl(String input) {
        if (input == null) {
            return "";
        }
        String trimmed = input.trim();
        Matcher urlStarts = SPOTIFY_URL_START_PATTERN.matcher(trimmed);
        if (!urlStarts.find() || urlStarts.start() != 0 || !urlStarts.find()) {
            return trimmed;
        }

        String firstUrl = trimmed.substring(0, urlStarts.start()).trim();
        String repeatedUrl = trimmed.substring(urlStarts.start()).trim();
        return isSameSpotifyResource(firstUrl, repeatedUrl) ? firstUrl : trimmed;
    }

    private static boolean isSameSpotifyResource(String firstUrl, String secondUrl) {
        Matcher firstResource = SPOTIFY_RESOURCE_PATTERN.matcher(firstUrl);
        Matcher secondResource = SPOTIFY_RESOURCE_PATTERN.matcher(secondUrl);
        return firstResource.find()
                && secondResource.find()
                && firstResource.group(1).equalsIgnoreCase(secondResource.group(1))
                && firstResource.group(2).equals(secondResource.group(2));
    }

    private ResolvedInput resolveInput(String input, AudioInputClassifier.Classification classification) {
        String trimmed = input.trim();
        if (YouTubePlaybackPrecheckService.isValidVideoId(trimmed)) {
            return new ResolvedInput("https://www.youtube.com/watch?v=" + trimmed, true, "youtube");
        }
        if (classification == null || classification.type() == AudioInputClassifier.AudioInputType.SEARCH_QUERY) {
            return new ResolvedInput(trimmed, false, "youtube");
        }
        if (isSpotifyClassification(classification.type())) {
            if (spotifySourceEnabled) {
                return new ResolvedInput(trimmed, true, "spotify");
            }
            if (classification.type() == AudioInputClassifier.AudioInputType.SPOTIFY_TRACK) {
                String keyword = resolveSpotifyToSearch(trimmed);
                if (!keyword.isBlank()) {
                    return new ResolvedInput(keyword, false, "spotify");
                }
            }
            // Avoid mismatched songs for playlists/albums/artists when Spotify source is unavailable.
            return new ResolvedInput(trimmed, true, "spotify");
        }
        if (classification.type() == AudioInputClassifier.AudioInputType.YOUTUBE_URL) {
            String normalized = normalizeYouTubePlaybackUrl(trimmed);
            if (isYouTubePlaylistUrl(normalized)) {
                return new ResolvedInput(normalized, true, "youtube");
            }
            String strictPlaylistUrl = toStrictYouTubePlaylistUrl(normalized);
            if (strictPlaylistUrl != null) {
                return new ResolvedInput(strictPlaylistUrl, true, "youtube");
            }
            return new ResolvedInput(normalized, true, "youtube");
        }
        if (classification.type() == AudioInputClassifier.AudioInputType.BILIBILI_URL) {
            return new ResolvedInput(trimmed, true, "bilibili");
        }
        if (classification.type() == AudioInputClassifier.AudioInputType.KNOWN_AUDIO_SERVICE_URL) {
            return new ResolvedInput(trimmed, true, detectKnownServiceSource(classification.uri()));
        }
        return new ResolvedInput(trimmed, true, "url");
    }

    private String normalizeYouTubePlaybackUrl(String url) {
        if (url == null || url.isBlank()) {
            return url;
        }
        if (isYouTubePlaylistUrl(url)) {
            return url;
        }
        try {
            String videoId = extractYouTubeVideoId(url);
            if (videoId == null || videoId.isBlank()) {
                return url;
            }
            return "https://www.youtube.com/watch?v=" + videoId;
        } catch (Exception ignored) {
            return url;
        }
    }

    private String resolveSpotifyToSearch(String spotifyUrl) {
        try {
            String encoded = URLEncoder.encode(spotifyUrl, StandardCharsets.UTF_8);
            URI uri = URI.create("https://open.spotify.com/oembed?url=" + encoded);
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .GET()
                    .timeout(Duration.ofSeconds(8))
                    .build();
            HttpResponse<String> response = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return "";
            }
            String body = response.body();
            String title = readJsonString(body, "title");
            String author = readJsonString(body, "author_name");
            String query = (title + " " + author).trim();
            return query.replace("Spotify", "").trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private String readJsonString(String json, String field) {
        Pattern pattern = Pattern.compile(String.format(JSON_FIELD_PATTERN_TEMPLATE.pattern(), Pattern.quote(field)));
        Matcher matcher = pattern.matcher(json);
        if (!matcher.find()) {
            return "";
        }
        return matcher.group(1)
                .replace("\\\"", "\"")
                .replace("\\n", " ")
                .trim();
    }

    private boolean looksLikeYouTubeUrl(String text) {
        return inputClassifier.classify(text).type() == AudioInputClassifier.AudioInputType.YOUTUBE_URL;
    }

    private boolean isYouTubePlaylistUrl(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String raw = text.trim();
        if (!raw.startsWith(STRICT_YOUTUBE_PLAYLIST_PREFIX)) {
            return false;
        }
        String listPart = raw.substring(STRICT_YOUTUBE_PLAYLIST_PREFIX.length());
        if (listPart.isBlank()) {
            return false;
        }
        int amp = listPart.indexOf('&');
        String listId = amp >= 0 ? listPart.substring(0, amp) : listPart;
        return !listId.isBlank();
    }

    private String toStrictYouTubePlaylistUrl(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String lower = text.toLowerCase();
        if (!lower.contains("youtube.com") || !lower.contains("list=") || lower.contains("/watch?")) {
            return null;
        }
        int listIndex = lower.indexOf("list=");
        if (listIndex < 0) {
            return null;
        }
        String listPart = text.substring(listIndex + 5);
        int amp = listPart.indexOf('&');
        String listId = amp >= 0 ? listPart.substring(0, amp) : listPart;
        if (listId.isBlank()) {
            return null;
        }
        return STRICT_YOUTUBE_PLAYLIST_PREFIX + listId;
    }

    private AudioTrack enqueuePlaylistTracksBatched(GuildMusicManager guildMusicManager,
                                                    List<AudioTrack> tracks,
                                                    String sourceLabel,
                                                    Long requesterId,
                                                    String requesterName,
                                                    String originalInput,
                                                    String loadIdentifier, LoadProgress progress) {
        if (tracks == null || tracks.isEmpty()) {
            return null;
        }
        AudioTrack firstQueued = null;
        for (int i = 0; i < tracks.size(); i += YOUTUBE_PLAYLIST_BATCH_SIZE) {
            int end = Math.min(i + YOUTUBE_PLAYLIST_BATCH_SIZE, tracks.size());
            for (int j = i; j < end; j++) {
                AudioTrack track = tracks.get(j);
                if (track == null) {
                    continue;
                }
                YouTubePlaybackPrecheckResult precheck = precheckTrack(track, sourceLabel);
                if (!precheck.allowsQueue()) {
                    continue;
                }
                AudioTrack[] queued = new AudioTrack[1];
                commitLoad(progress, () -> {
                    applyTrackMetadata(track, sourceLabel, requesterId, requesterName, originalInput, loadIdentifier);
                    queued[0] = queuePlaybackTrack(guildMusicManager, track, progress);
                    if (progress != null) progress.markQueued();
                });
                if (firstQueued == null) {
                    firstQueued = queued[0];
                }
            }
        }
        return firstQueued;
    }

    private AudioTrack queuePlaybackTrack(GuildMusicManager guildMusicManager, AudioTrack track, LoadProgress progress) {
        TrackLoadContext context = readContext(track);
        if (context != null) {
            context = context.withRequestTrace(guildMusicManager.getScheduler().getGuildId(),
                    progress == null || progress.context == null ? context.correlationId() : progress.context.requestId(),
                    progress == null || progress.context == null ? "-" : progress.context.batchId(),
                    (progress == null ? "USER_PLAY" : progress.source.split(" ", 2)[0])
                            + "_" + context.sourceName().toUpperCase(java.util.Locale.ROOT));
            if (progress != null && progress.observation != null) {
                var request = progress.observation;
                if (!request.attach()) {
                    request = request.nextTrack();
                    request.attach();
                }
                context = context.withObservation(request);
            }
            track.setUserData(context);
        }
        AudioTrack playbackTrack = preparePlaybackTrack(track);
        guildMusicManager.getScheduler().queue(playbackTrack, progress != null && progress.context != null);
        if (context != null) LOGGER.debug("event=MUSIC_REQUEST guildId={} requestId={} batchId={} correlationId={} trackId={} "
                        + "videoId={} source={} stage=QUEUE_COMMIT backend={} requestCount=0 result=QUEUED",
                context.guildId(), context.requestId(), context.batchId(), context.correlationId(),
                context.observation() == null ? "-" : context.observation().trackId(), youtubeVideoId(track),
                context.requestSource(), youtubePlaybackTrackFactory.backend());
        return playbackTrack;
    }

    private void commitLoad(LoadProgress progress, Runnable action) {
        if (progress == null) action.run();
        else progress.commit.accept(action);
    }

    private AudioTrack preparePlaybackTrack(AudioTrack track) {
        if (track == null) {
            return null;
        }
        if (!requiresYoutubePlayback(track)) return track;
        return youtubePlaybackTrackFactory.prepare(youtubeVideoId(track), track);
    }

    void cacheYoutubePlaylistTracks(String sourceUrl, List<AudioTrack> tracks) {
        String key = normalizeYouTubePlaylistCacheKey(sourceUrl);
        if (key == null || tracks == null || tracks.isEmpty() || tracks.size() > MAX_CACHED_PLAYLIST_TRACKS) {
            return;
        }
        List<AudioTrack> clones = tracks.stream()
                .map(AudioTrack::makeClone)
                .toList();
        synchronized (youtubePlaylistCache) {
            youtubePlaylistCache.put(key, new CachedPlaylistTracks(System.currentTimeMillis() + YOUTUBE_PLAYLIST_CACHE_TTL_MS, clones));
            int retained = youtubePlaylistCache.values().stream().mapToInt(entry -> entry.tracks.size()).sum();
            while (retained > MAX_CACHED_PLAYLIST_TRACKS) {
                retained -= youtubePlaylistCache.pollFirstEntry().getValue().tracks.size();
            }
        }
    }

    List<AudioTrack> getCachedYoutubePlaylistTracks(String sourceUrl) {
        String key = normalizeYouTubePlaylistCacheKey(sourceUrl);
        if (key == null) {
            return List.of();
        }
        CachedPlaylistTracks cached;
        synchronized (youtubePlaylistCache) {
            cached = youtubePlaylistCache.get(key);
            if (cached == null) return List.of();
            if (cached.expiresAtMs <= System.currentTimeMillis()) {
                youtubePlaylistCache.remove(key);
                return List.of();
            }
        }
        return cached.tracks.stream().map(AudioTrack::makeClone).toList();
    }

    private String normalizeYouTubePlaylistCacheKey(String url) {
        if (!isYouTubePlaylistUrl(url)) {
            return null;
        }
        String raw = url.trim();
        String listPart = raw.substring(STRICT_YOUTUBE_PLAYLIST_PREFIX.length());
        int amp = listPart.indexOf('&');
        String listId = amp >= 0 ? listPart.substring(0, amp) : listPart;
        return listId.isBlank() ? null : listId;
    }

    private static class CachedPlaylistTracks {
        private final long expiresAtMs;
        private final List<AudioTrack> tracks;

        private CachedPlaylistTracks(long expiresAtMs, List<AudioTrack> tracks) {
            this.expiresAtMs = expiresAtMs;
            this.tracks = tracks == null ? Collections.emptyList() : tracks;
        }
    }

    private boolean looksLikeSpotifyUrl(String text) {
        return isSpotifyClassification(inputClassifier.classify(text).type());
    }

    private boolean looksLikeSpotifyOrShareUrl(String text) {
        if (text == null) {
            return false;
        }
        return looksLikeSpotifyUrl(text) || hasExactHost(text, "spotify.link", "spotify.app.link");
    }

    private boolean isSpotifyJamLink(String text) {
        if (text == null) {
            return false;
        }
        if (hasExactHost(text, "spotify.link", "spotify.app.link")) {
            return true;
        }
        URI uri = parseHttpUri(text);
        return uri != null
                && hasExactHost(uri, "open.spotify.com", "www.open.spotify.com")
                && uri.getPath() != null
                && uri.getPath().toLowerCase().contains("/socialsession/");
    }

    private boolean isSpotifyProfileLink(String text) {
        if (text == null) {
            return false;
        }
        URI uri = parseHttpUri(text);
        if (uri == null || !hasExactHost(uri, "open.spotify.com", "www.open.spotify.com")) {
            return false;
        }
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase();
        return path.contains("/account/profile") || path.contains("/user/");
    }

    private boolean isSpotifyClassification(AudioInputClassifier.AudioInputType type) {
        return type == AudioInputClassifier.AudioInputType.SPOTIFY_TRACK
                || type == AudioInputClassifier.AudioInputType.SPOTIFY_ALBUM
                || type == AudioInputClassifier.AudioInputType.SPOTIFY_PLAYLIST
                || type == AudioInputClassifier.AudioInputType.SPOTIFY_ARTIST
                || type == AudioInputClassifier.AudioInputType.SPOTIFY_EPISODE
                || type == AudioInputClassifier.AudioInputType.SPOTIFY_SHOW;
    }

    private String detectKnownServiceSource(URI uri) {
        if (uri == null || uri.getHost() == null) {
            return "url";
        }
        String host = uri.getHost().toLowerCase();
        if (host.equals("soundcloud.com") || host.endsWith(".soundcloud.com")) {
            return "soundcloud";
        }
        if (host.equals("bandcamp.com") || host.endsWith(".bandcamp.com")) {
            return "bandcamp";
        }
        return host;
    }

    private boolean hasExactHost(String text, String... hosts) {
        URI uri = parseHttpUri(text);
        return uri != null && hasExactHost(uri, hosts);
    }

    private boolean hasExactHost(URI uri, String... hosts) {
        if (uri == null || uri.getHost() == null) {
            return false;
        }
        String actual = uri.getHost().toLowerCase();
        return Arrays.stream(hosts).anyMatch(host -> actual.equals(host));
    }

    private URI parseHttpUri(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(text.trim());
            String scheme = uri.getScheme();
            return scheme != null
                    && ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    ? uri
                    : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static Map<YoutubeFailureCategory, LongAdder> createYoutubeFailureCounters() {
        Map<YoutubeFailureCategory, LongAdder> counters = new EnumMap<>(YoutubeFailureCategory.class);
        for (YoutubeFailureCategory category : YoutubeFailureCategory.values()) {
            counters.put(category, new LongAdder());
        }
        return counters;
    }

    private record YoutubeAuthRuntime(
            MusicConfig.Youtube.AuthMode mode,
            boolean strict,
            String poToken,
            String visitorData,
            String oauthRefreshToken
    ) {
        private static YoutubeAuthRuntime none(boolean strict) {
            return new YoutubeAuthRuntime(MusicConfig.Youtube.AuthMode.NONE, strict, null, null, null);
        }
    }

    private static class ResolvedInput {
        private final String identifier;
        private final boolean isUrl;
        private final String sourceLabel;

        private ResolvedInput(String identifier, boolean isUrl, String sourceLabel) {
            this.identifier = identifier;
            this.isUrl = isUrl;
            this.sourceLabel = sourceLabel;
        }
    }

}



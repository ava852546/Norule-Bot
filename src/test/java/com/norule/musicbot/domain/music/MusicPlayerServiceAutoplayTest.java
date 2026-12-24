package com.norule.musicbot.domain.music;

import com.norule.musicbot.config.domain.MusicConfig;
import com.norule.musicbot.gateway.bilibili.BilibiliAudioSourceAdapter;
import com.norule.musicbot.gateway.youtube.YouTubePlaybackRuntimeFactory;
import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackEndReason;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import com.sedmelluq.discord.lavaplayer.track.BasicAudioPlaylist;
import dev.lavalink.youtube.YoutubeAudioSourceManager;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.managers.AudioManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MusicPlayerServiceAutoplayTest {
    @ParameterizedTest
    @EnumSource(value = YoutubeFailureCategory.class, names = {"BOT_DETECTED", "HTTP_RATE_LIMITED", "COMPANION_AUTH_FAILED", "COMPANION_BAD_REQUEST"})
    void companionBotStormStopsAfterFirstFailurePreservesQueueAndBoundsPanelStateEvents(YoutubeFailureCategory category) {
        AudioTrack failed = startSeed();
        for (int i = 0; i < 500; i++) manager.getScheduler().queue(track("queued" + i, "Queued " + i), true);
        var changes = new java.util.concurrent.atomic.AtomicInteger();
        var notices = new java.util.concurrent.atomic.AtomicInteger();
        service.addStateChangeListener((id, reason) -> changes.incrementAndGet());
        service.setPlaybackFailureListener((id, failure) -> notices.incrementAndGet());
        var failure = new FriendlyException("fixture", FriendlyException.Severity.COMMON,
                new YouTubePlaybackException(category, "fixture"));
        manager.getScheduler().onTrackException(manager.getPlayer(), failed, failure);
        manager.getScheduler().onTrackEnd(manager.getPlayer(), failed, AudioTrackEndReason.LOAD_FAILED);
        int settledChanges = changes.get();
        for (int i = 0; i < 100; i++) manager.getScheduler().onTrackException(manager.getPlayer(), failed, failure);
        assertNull(current);
        assertEquals(500, manager.getScheduler().previewQueue(10).total());
        assertEquals(1, notices.get());
        assertEquals(settledChanges, changes.get());
        assertTrue(settledChanges <= 4);
        assertTrue(loads.isEmpty());
    }
    private static final long GUILD_ID = 123L;
    @TempDir
    Path tempDir;
    private MusicPlayerService service;
    private AudioPlayerManager realManager;
    private YoutubeAudioSourceManager source;
    private Guild guild;
    private GuildMusicManager manager;
    private AudioTrack current;
    private Object sendingHandler;
    private int playerDestructions;
    private boolean detached;
    private boolean connected = true;
    private boolean autoplay = true;
    private volatile boolean youtubeAvailable = true;
    private volatile java.util.concurrent.CountDownLatch availabilityChecked;
    private final List<String> searches = new ArrayList<>();
    private final List<AudioLoadResultHandler> loads = new ArrayList<>();
    private final java.util.concurrent.BlockingQueue<AudioLoadResultHandler> submittedLoads = new java.util.concurrent.LinkedBlockingQueue<>();

    @BeforeEach
    void setUp() throws Exception {
        MusicConfig config = MusicConfig.defaultValues();
        CipherPolicy policy = new CipherPolicy(false);
        YouTubePlaybackTrackFactory tracks = new YouTubePlaybackTrackFactory() {
            @Override public AudioTrack prepare(String id, AudioTrack track) { return track; }
            @Override public boolean available(long guildId) { var checked = availabilityChecked; if (checked != null) checked.countDown(); return youtubeAvailable; }
        };
        service = new MusicPlayerService(tempDir, ignored -> 100, ignored -> 365, ignored -> 100,
                config, tempDir.resolve("music.db"), SpotifyPlaylistInspector.noOp(), tracks,
                new BilibiliAudioSourceAdapter(config.getBilibili()), policy,
                auth -> YouTubePlaybackRuntimeFactory.createSource(config.getCipher(), policy, auth, tracks));
        service.setAutoplayEnabledChecker(ignored -> autoplay);
        var managerField = MusicPlayerService.class.getDeclaredField("playerManager");
        managerField.setAccessible(true);
        realManager = (AudioPlayerManager) managerField.get(service);
        source = (YoutubeAudioSourceManager) realManager.getSourceManagers().stream()
                .filter(value -> "youtube".equals(value.getSourceName())).findFirst().orElseThrow();
        AudioPlayer player = (AudioPlayer) Proxy.newProxyInstance(AudioPlayer.class.getClassLoader(),
                new Class<?>[] {AudioPlayer.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "startTrack" -> {
                        if ((boolean) args[1] && current != null) yield false;
                        current = (AudioTrack) args[0];
                        yield true;
                    }
                    case "getPlayingTrack" -> current;
                    case "stopTrack" -> { current = null; yield null; }
                    case "destroy" -> { current = null; playerDestructions++; yield null; }
                    case "removeListener" -> null;
                    case "isPaused" -> false;
                    case "setVolume", "setFilterFactory", "addListener", "setPaused" -> null;
                    default -> throw new AssertionError("Unexpected player call: " + method.getName());
                });
        AudioPlayerManager capturingManager = (AudioPlayerManager) Proxy.newProxyInstance(
                AudioPlayerManager.class.getClassLoader(), new Class<?>[] {AudioPlayerManager.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("createPlayer")) return player;
                    if (method.getName().equals("loadItemOrdered")) {
                        searches.add((String) args[1]);
                        loads.add((AudioLoadResultHandler) args[2]);
                        submittedLoads.add((AudioLoadResultHandler) args[2]);
                        return CompletableFuture.completedFuture(null);
                    }
                    if (method.getName().equals("loadItem")) {
                        searches.add((String) args[0]);
                        loads.add((AudioLoadResultHandler) args[1]);
                        submittedLoads.add((AudioLoadResultHandler) args[1]);
                        return CompletableFuture.completedFuture(null);
                    }
                    return method.invoke(realManager, args);
                });
        managerField.set(service, capturingManager);
        AudioChannelUnion voice = (AudioChannelUnion) Proxy.newProxyInstance(AudioChannelUnion.class.getClassLoader(),
                new Class<?>[] {AudioChannelUnion.class}, (proxy, method, args) -> null);
        AudioManager audio = (AudioManager) Proxy.newProxyInstance(AudioManager.class.getClassLoader(),
                new Class<?>[] {AudioManager.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getConnectedChannel" -> connected ? voice : null;
                    case "closeAudioConnection" -> { connected = false; yield null; }
                    case "setSendingHandler" -> { sendingHandler = args[0]; yield null; }
                    case "getSendingHandler" -> sendingHandler;
                    default -> throw new AssertionError("Unexpected audio call: " + method.getName());
                });
        guild = (Guild) Proxy.newProxyInstance(Guild.class.getClassLoader(), new Class<?>[] {Guild.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isDetached" -> detached;
                    case "getIdLong" -> GUILD_ID;
                    case "getAudioManager" -> audio;
                    default -> throw new AssertionError("Unexpected guild call: " + method.getName());
                });
        manager = service.getGuildMusicManager(guild);
    }

    @Test void idlePanelReadsDoNotAllocatePlayersAndRetiredPlayerIsRecreatedOnce() throws Exception {
        connected = false;
        long now = System.currentTimeMillis();
        service.cleanupTransientCaches(now);
        service.cleanupTransientCaches(now + 600_000);
        assertEquals(1, playerDestructions);
        assertEquals(0, service.musicResources().players());
        for (long id = 1; id <= 500; id++) {
            long guildId = id;
            Guild idle = (Guild) Proxy.newProxyInstance(Guild.class.getClassLoader(), new Class<?>[]{Guild.class},
                    (proxy, method, args) -> {
                        if ("getIdLong".equals(method.getName())) return guildId;
                        throw new AssertionError("Unexpected idle panel access " + method.getName());
                    });
            assertNull(service.getCurrentTitle(idle));
            assertFalse(service.isPaused(idle));
            assertEquals("OFF", service.getRepeatMode(idle));
            assertEquals(0, service.getQueuePreview(idle, 5).total());
            assertTrue(service.getQueueSnapshot(idle).isEmpty());
        }
        assertEquals(0, service.musicResources().players());
        connected = true;
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var calls = java.util.stream.IntStream.range(0, 32)
                    .mapToObj(i -> workers.submit(() -> service.getGuildMusicManager(guild))).toList();
            manager = calls.getFirst().get();
            for (var call : calls) assertSame(manager, call.get());
        }
        assertEquals(1, service.musicResources().players());
        assertSame(startSeed(), current);
    }

    @Test void cleanupRetainsDisconnectedPlayerWithPendingLoadOrQueue() {
        connected = false;
        long now = System.currentTimeMillis();
        service.queueTrackByIdentifier(guild, "https://www.youtube.com/watch?v=xfuIlmywvXI", "youtube", ignored -> {});
        service.cleanupTransientCaches(now);
        service.cleanupTransientCaches(now + 600_000);
        assertEquals(0, playerDestructions);
        loads.getLast().trackLoaded(track("first______", "First"));
        manager.getScheduler().queue(track("second_____", "Second"));
        service.cleanupTransientCaches(now + 1_200_000);
        service.cleanupTransientCaches(now + 1_800_000);
        assertEquals(0, playerDestructions);
        assertEquals(1, manager.getScheduler().queueSize());
    }

    @Test
    void guildDepartureReleasesPlayerAndIgnoresOldLoadAfterRejoin() {
        var messages = new ArrayList<String>();
        var song = track("late_______", "Late song");
        service.queueTrackByIdentifier(guild, song.getInfo().uri, "youtube", messages::add);
        var late = loads.getLast();
        service.rememberCommandChannel(GUILD_ID, 42L);
        service.releaseGuild(GUILD_ID);
        service.releaseGuild(GUILD_ID);
        assertEquals(1, playerDestructions);
        assertNull(sendingHandler);
        assertNull(service.getLastCommandChannelId(GUILD_ID));
        assertEquals("UNINITIALIZED", service.diagnosticPlayback(GUILD_ID).state());
        detached = true;
        org.junit.jupiter.api.Assertions.assertThrows(net.dv8tion.jda.api.exceptions.DetachedEntityException.class,
                () -> service.getGuildMusicManager(guild));
        detached = false;
        var fresh = service.getGuildMusicManager(guild);
        org.junit.jupiter.api.Assertions.assertNotSame(manager, fresh);
        assertSame(fresh.getSendHandler(), sendingHandler);
        late.trackLoaded(song);
        assertTrue(messages.isEmpty());
        assertNull(current);
        assertTrue(fresh.getScheduler().snapshotQueue().isEmpty());
    }

    @Test
    void playlistCacheEvictsByTotalTracksAndStillExpiresRecentEntries() {
        String prefix = "https://www.youtube.com/playlist?list=";
        AudioTrack song = track("fixture____", "Cached song");
        var tracks = java.util.Collections.nCopies(1024, song);
        service.cacheYoutubePlaylistTracks(prefix + "A", tracks);
        service.cacheYoutubePlaylistTracks(prefix + "B", tracks);
        var hit = service.getCachedYoutubePlaylistTracks(prefix + "A");
        assertEquals(1024, hit.size());
        org.junit.jupiter.api.Assertions.assertNotSame(song, hit.getFirst());
        service.cacheYoutubePlaylistTracks(prefix + "C", List.of(song));
        assertTrue(service.getCachedYoutubePlaylistTracks(prefix + "B").isEmpty());
        assertEquals(1024, service.getCachedYoutubePlaylistTracks(prefix + "A").size());
        service.cacheYoutubePlaylistTracks(prefix + "oversized", java.util.Collections.nCopies(2049, song));
        assertTrue(service.getCachedYoutubePlaylistTracks(prefix + "oversized").isEmpty());
        service.cleanupTransientCaches(System.currentTimeMillis() + java.time.Duration.ofHours(1).toMillis());
        assertTrue(service.getCachedYoutubePlaylistTracks(prefix + "A").isEmpty());
        assertTrue(service.getCachedYoutubePlaylistTracks(prefix + "C").isEmpty());
    }

    @AfterEach
    void tearDown() {
        if (service != null) service.shutdown();
        if (realManager != null) realManager.shutdown();
    }

    @ParameterizedTest
    @EnumSource(value = YoutubeFailureCategory.class, names = {"BOT_DETECTED", "LOGIN_REQUIRED", "HTTP_RATE_LIMITED"})
    void sourceAccessRestrictionPreservesRemainingQueueWithoutReloadOrAutoplay(YoutubeFailureCategory category) {
        AudioTrack failed = startSeed();
        AudioTrack next = track("next_______", "Next song");
        manager.getScheduler().queue(next);
        var failure = new FriendlyException("fixture", FriendlyException.Severity.COMMON,
                new YouTubePlaybackException(category, "fixture", null, null, YouTubePlaybackBackend.YOUTUBE_SOURCE));
        manager.getScheduler().onTrackException(manager.getPlayer(), failed, failure);
        manager.getScheduler().onTrackException(manager.getPlayer(), failed, failure);
        manager.getScheduler().onTrackEnd(manager.getPlayer(), failed, AudioTrackEndReason.LOAD_FAILED);
        assertNull(current);
        assertEquals(List.of(next), manager.getScheduler().snapshotQueue());
        assertTrue(loads.isEmpty());
        assertTrue(searches.isEmpty());
        assertFalse(service.isPlaybackTransitioning(guild));
    }

    @Test
    void companionAccessFailureKeepsExistingSkipBehavior() {
        AudioTrack failed = startSeed();
        AudioTrack next = track("next_______", "Next song");
        manager.getScheduler().queue(next);
        var failure = new FriendlyException("fixture", FriendlyException.Severity.COMMON,
                new YouTubePlaybackException(YoutubeFailureCategory.LOGIN_REQUIRED, "fixture", null, null,
                        YouTubePlaybackBackend.COMPANION));
        manager.getScheduler().onTrackException(manager.getPlayer(), failed, failure);
        assertSame(next, current);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {25, 41, 96})
    void bilibiliPlaylistActuallyQueuesTracksInOrderWhileCurrentTrackContinues(int trackCount) throws Exception {
        AudioTrack seed = startSeed();
        saveBilibiliPlaylist(trackCount);
        var events = new java.util.concurrent.CopyOnWriteArrayList<MusicStateChange>();
        var removeListener = service.addStateChangeListener((id, event) -> events.add(event));
        var idleNotification = new CompletableFuture<Void>();
        service.setGuildStateListener(123, () -> {
            if (!service.isPlaybackTransitioning(guild)) idleNotification.complete(null);
        });
        var submission = service.loadPlaylistAsync(guild, "Batch", 1L, "fixture", null);
        assertEquals(com.norule.musicbot.service.music.PlaylistLoadCoordinator.Status.ACCEPTED, submission.status());
        assertTrue(service.isPlaylistLoading(GUILD_ID));
        assertEquals(com.norule.musicbot.service.music.PlaylistLoadCoordinator.Status.DUPLICATE,
                service.loadPlaylistAsync(guild, "batch", 1L, "fixture", "Playlist").status());
        for (int i = 0; i < trackCount; i++) {
            AudioLoadResultHandler callback = submittedLoads.poll(5, java.util.concurrent.TimeUnit.SECONDS);
            org.junit.jupiter.api.Assertions.assertNotNull(callback);
            assertTrue(submittedLoads.isEmpty(), "Only one entry may be outstanding per batch");
            callback.trackLoaded(track(String.format("song%07d", i), "Song " + i));
        }
        var result = submission.completion().toCompletableFuture().get(5, java.util.concurrent.TimeUnit.SECONDS);
        idleNotification.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(trackCount, result.loaded()); assertEquals(trackCount, result.queued()); assertEquals(0, result.failed());
        assertSame(seed, current);
        assertEquals(java.util.stream.IntStream.range(0, trackCount).mapToObj(i -> "Song " + i).toList(),
                manager.getScheduler().snapshotQueue().stream().map(t -> t.getInfo().title).toList());
        assertTrue(!service.isPlaybackTransitioning(guild));
        assertTrue(!service.isPlaylistLoading(GUILD_ID));
        removeListener.run();
        assertTrue(events.contains(MusicStateChange.BATCH_PROGRESS));
        assertTrue(events.contains(MusicStateChange.BATCH_COMPLETE));
        assertFalse(events.contains(MusicStateChange.STATE_CHANGED), "Entry begin/end must retain their batch origin");
        assertFalse(events.contains(MusicStateChange.QUEUE_CHANGED), "Batch commits must not masquerade as manual queue operations");
    }

    @Test
    void batchPendingSuppressesAutoplayAndStopsFenceLateBilibiliCallbacks() throws Exception {
        AudioTrack seed = startSeed();
        saveBilibiliPlaylist(25);
        var submission = service.loadPlaylistAsync(guild, "Batch", 1L, "fixture", null);
        AudioLoadResultHandler callback = submittedLoads.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        org.junit.jupiter.api.Assertions.assertNotNull(callback);
        finish(seed);
        assertTrue(submittedLoads.isEmpty(), "Pending playlist must not launch a recommendation");
        service.stop(guild);
        callback.trackLoaded(track("late_______", "Late song"));
        var result = submission.completion().toCompletableFuture().get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(25, result.cancelled());
        assertEquals(0, result.queued());
        org.junit.jupiter.api.Assertions.assertNull(current);
        assertTrue(manager.getScheduler().snapshotQueue().isEmpty());
        assertTrue(!service.isPlaybackTransitioning(guild));
    }

    @Test
    void batchCountersSeparateMetadataLoadedFromFailedPrecheckOrNoMatch() throws Exception {
        saveBilibiliPlaylist(3);
        var submission = service.loadPlaylistAsync(guild, "Batch", 1L, "fixture", null);
        submittedLoads.poll(5, java.util.concurrent.TimeUnit.SECONDS).trackLoaded(track("good_______", "LOAD_FAILED:title is still a song"));
        submittedLoads.poll(5, java.util.concurrent.TimeUnit.SECONDS).noMatches();
        submittedLoads.poll(5, java.util.concurrent.TimeUnit.SECONDS).loadFailed(
                new FriendlyException("unavailable", FriendlyException.Severity.COMMON,
                        new com.norule.musicbot.domain.music.bilibili.BilibiliRequestException(
                                com.norule.musicbot.domain.music.bilibili.BilibiliFailureCategory.BILIBILI_ACCESS_DENIED,
                                com.norule.musicbot.domain.music.bilibili.BilibiliFailureStage.METADATA, 403, "unavailable")));
        var result = submission.completion().toCompletableFuture().get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(1, result.loaded()); assertEquals(1, result.queued()); assertEquals(2, result.failed());
    }

    @Test void cooldownKeepsYoutubePlaylistPendingUntilCancelled() throws Exception {
        saveYoutubePlaylist(false);
        youtubeAvailable = false;
        availabilityChecked = new java.util.concurrent.CountDownLatch(1);
        var batch = service.loadPlaylistAsync(guild, "Batch", 1L, "fixture", null);
        assertTrue(availabilityChecked.await(5, java.util.concurrent.TimeUnit.SECONDS));
        org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.TimeoutException.class, () -> batch.completion().toCompletableFuture().get(200, java.util.concurrent.TimeUnit.MILLISECONDS));
        assertTrue(submittedLoads.isEmpty());
        service.cancelLoads(GUILD_ID);
        var result = batch.completion().toCompletableFuture().get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(100, result.cancelled());
        assertEquals(0, result.submitted());
        youtubeAvailable = true;
        var next = service.loadPlaylistAsync(guild, "Batch", 1L, "fixture", null);
        assertEquals("ACCEPTED", next.status().name());
        service.cancelLoads(GUILD_ID);
    }

    @Test void batchRetainsSuccessAndLoadsOtherSourcesAfterBotDetection() throws Exception {
        startSeed();
        saveYoutubePlaylist(true);
        var batch = service.loadPlaylistAsync(guild, "Batch", 1L, "fixture", null);
        var timeout = java.util.concurrent.TimeUnit.SECONDS;
        submittedLoads.poll(5, timeout).trackLoaded(track("first______", "First"));
        submittedLoads.poll(5, timeout).loadFailed(new FriendlyException("fixture", FriendlyException.Severity.COMMON,
                new YouTubePlaybackException(YoutubeFailureCategory.BOT_DETECTED, "challenge", 200, null)));
        var remaining = submittedLoads.poll(5, timeout);
        assertTrue(searches.getLast().contains("soundcloud.com"));
        remaining.trackLoaded(track("other______", "Other"));
        var result = batch.completion().toCompletableFuture().get(5, timeout);
        assertEquals(3, result.submitted());
        assertEquals(2, result.queued());
        assertEquals(2, manager.getScheduler().queueSize());
        assertEquals(1, result.failed());
        assertEquals(97, result.skipped());
        assertEquals(0, result.pending());
        assertEquals("PARTIAL_SUCCESS", result.state().name());
        assertEquals("YOUTUBE_BOT_DETECTED", result.errorKey());
    }

    private void saveYoutubePlaylist(boolean mixed) throws Exception {
        var field = MusicPlayerService.class.getDeclaredField("musicDataService");
        field.setAccessible(true);
        var data = (MusicDataService) field.get(service);
        var entries = java.util.stream.IntStream.range(0, 100).mapToObj(i -> {
            boolean other = mixed && i == 99;
            return new MusicDataService.PlaybackEntry(0, "Song " + i, "fixture", other ? "soundcloud" : "youtube",
                    other ? "https://soundcloud.com/fixture/song" : "https://www.youtube.com/watch?v=xfuIlmywv" + String.format("%02d", i),
                    "", 180_000, 1L, "fixture");
        }).toList();
        assertEquals(MusicDataService.PlaylistMutationStatus.SUCCESS, data.savePlaylist(123, "Batch", entries, 1L, "fixture").status());
    }

    private void saveBilibiliPlaylist(int count) throws Exception {
        var field = MusicPlayerService.class.getDeclaredField("musicDataService");
        field.setAccessible(true);
        var data = (MusicDataService) field.get(service);
        var entries = java.util.stream.IntStream.range(0, count).mapToObj(i -> new MusicDataService.PlaybackEntry(
                0, "Song " + i, "fixture", "bilibili", "https://www.bilibili.com/video/BV1Na4Q64Eos/?p=" + (i + 1),
                "", 180_000, 1L, "fixture")).toList();
        assertEquals(MusicDataService.PlaylistMutationStatus.SUCCESS, data.savePlaylist(123, "Batch", entries, 1L, "fixture").status());
    }

    @Test
    void overlappingPlaylistCompletionsRetainExistingJobEvidenceUntilLastJob() throws Exception {
        startSeed();
        var field = MusicPlayerService.class.getDeclaredField("musicDataService");
        field.setAccessible(true);
        var data = (MusicDataService) field.get(service);
        // Use independent fake YouTube metadata loads; the Bilibili admission queue intentionally
        // allows only one outstanding request per guild and must not be bypassed by this test.
        var entries = java.util.stream.IntStream.range(0, 2).mapToObj(i -> new MusicDataService.PlaybackEntry(
                0, "Song " + i, "fixture", "youtube", "https://www.youtube.com/watch?v=abcdefghij" + i,
                "", 180_000, 1L, "fixture")).toList();
        assertEquals(MusicDataService.PlaylistMutationStatus.SUCCESS,
                data.savePlaylist(123, "Batch", entries, 1L, "fixture").status());
        assertEquals(MusicDataService.PlaylistMutationStatus.SUCCESS,
                data.savePlaylist(123, "Other batch", data.getPlaylistTracks(123, "Batch"), 1L, "fixture").status());
        var pendingAtCompletion = new java.util.concurrent.CopyOnWriteArrayList<Boolean>();
        var completedEvents = new java.util.concurrent.CountDownLatch(2);
        var remove = service.addStateChangeListener((id, change) -> {
            if (change == MusicStateChange.BATCH_COMPLETE) {
                pendingAtCompletion.add(service.isPlaylistLoading(id));
                completedEvents.countDown();
            }
        });
        var first = service.loadPlaylistAsync(guild, "Batch", 1L, "fixture", null);
        var other = service.loadPlaylistAsync(guild, "Other batch", 1L, "fixture", null);
        // First entries of both jobs are in flight. Finish one job while holding the other.
        var callbackA = submittedLoads.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        var callbackB = submittedLoads.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        assertNotNull(callbackA); assertNotNull(callbackB);
        callbackA.trackLoaded(track("first______", "First"));
        var secondA = submittedLoads.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        assertNotNull(secondA);
        secondA.trackLoaded(track("second_____", "Second"));
        first.completion().toCompletableFuture().get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(service.isPlaylistLoading(GUILD_ID));
        callbackB.trackLoaded(track("third______", "Third"));
        var secondB = submittedLoads.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        assertNotNull(secondB);
        secondB.noMatches(); // Partial failure still completes the last job.
        other.completion().toCompletableFuture().get(5, java.util.concurrent.TimeUnit.SECONDS);
        // Wait for dependent completion callbacks rather than assuming future callback ordering.
        assertTrue(completedEvents.await(5, java.util.concurrent.TimeUnit.SECONDS));
        remove.run();
        assertEquals(List.of(true, false), pendingAtCompletion);
        assertEquals(3, service.getQueueSnapshot(guild).size());
    }

    @Test
    void failedBatchResumesDeferredRecommendationAfterAllEntriesFinish() throws Exception {
        AudioTrack seed = startSeed();
        saveBilibiliPlaylist(2);
        var submission = service.loadPlaylistAsync(guild, "Batch", 1L, "fixture", null);
        AudioLoadResultHandler first = submittedLoads.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        org.junit.jupiter.api.Assertions.assertNotNull(first);
        finish(seed);
        first.noMatches();
        submittedLoads.poll(5, java.util.concurrent.TimeUnit.SECONDS).noMatches();
        var result = submission.completion().toCompletableFuture().get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(2, result.failed());
        AudioLoadResultHandler recommendation = submittedLoads.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        org.junit.jupiter.api.Assertions.assertNotNull(recommendation);
        assertTrue(searches.getLast().startsWith("ytsearch:"));
        recommendation.trackLoaded(track("new________", "New recommendation"));
        assertEquals("New recommendation", current.getInfo().title);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void finishedLastTrackStartsADifferentRecommendation(boolean withHistory) {
        AudioTrack seed = startSeed();
        if (withHistory) manager.getScheduler().onTrackStart(manager.getPlayer(), seed);
        finish(seed);
        AudioTrack recommendation = track("next_______", "Another song");
        loads.getFirst().playlistLoaded(playlist(seed.makeClone(), recommendation));

        assertSame(recommendation, current);
        assertEquals("autoplay", current.getUserData(TrackLoadContext.class).sourceName());
        assertNull(service.getAutoplayNotice(GUILD_ID));
    }

    @Test
    void skippingLastTrackRequestsRecommendationOnceEvenWithLateEndEvent() {
        AudioTrack seed = startSeed();
        service.skip(guild);
        manager.getScheduler().onTrackEnd(manager.getPlayer(), seed, AudioTrackEndReason.FINISHED);

        assertEquals(1, loads.size());
        AudioTrack recommendation = track("next_______", "Another song");
        loads.getFirst().trackLoaded(recommendation);
        assertSame(recommendation, current);
    }

    @ParameterizedTest
    @ValueSource(strings = {"same-track", "same-playlist", "empty-playlist", "no-matches", "load-failed"})
    void unusableSearchFallsBackToArtistOnce(String result) {
        AudioTrack seed = startSeed();
        finish(seed);
        AudioLoadResultHandler load = loads.getFirst();
        switch (result) {
            case "same-track" -> load.trackLoaded(seed.makeClone());
            case "same-playlist" -> load.playlistLoaded(playlist(seed.makeClone()));
            case "empty-playlist" -> load.playlistLoaded(playlist());
            case "no-matches" -> load.noMatches();
            case "load-failed" -> load.loadFailed(new FriendlyException("fixture", FriendlyException.Severity.COMMON, null));
            default -> throw new AssertionError(result);
        }

        assertEquals(List.of("ytsearch:Fixture Artist Seed song", "ytsearch:Fixture Artist"), searches);
        loads.getLast().noMatches();
        assertEquals(2, loads.size(), "Fallback must be bounded");
        assertEquals("NO_MATCH", service.getAutoplayNotice(GUILD_ID));
    }

    @Test
    void artistFallbackCanStartAnotherSong() {
        AudioTrack seed = startSeed();
        finish(seed);
        loads.getFirst().playlistLoaded(playlist(seed.makeClone()));
        assertEquals(2, loads.size());
        AudioTrack recommendation = track("next_______", "Another song");
        loads.getLast().playlistLoaded(playlist(seed.makeClone(), recommendation));
        assertSame(recommendation, current);
    }

    @ParameterizedTest
    @ValueSource(strings = {"stop", "leave", "disconnect", "disable", "manual-track", "new-playback-finished", "skip-pending"})
    void staleRecommendationCannotStartOrJoinQueue(String action) {
        AudioTrack seed = startSeed();
        finish(seed);
        AudioLoadResultHandler pending = loads.getFirst();
        switch (action) {
            case "stop" -> service.stop(guild);
            case "leave" -> service.leaveChannel(guild);
            case "disconnect" -> connected = false;
            case "disable" -> autoplay = false;
            case "manual-track" -> manager.getScheduler().queue(track("manual_____", "Manual song"));
            case "new-playback-finished" -> {
                AudioTrack manual = track("manual_____", "Manual song");
                manager.getScheduler().queue(manual);
                finish(manual);
            }
            case "skip-pending" -> service.skip(guild);
            default -> throw new AssertionError(action);
        }
        AudioTrack expected = current;
        int expectedLoads = loads.size();
        pending.playlistLoaded(playlist(track("next_______", "Another song")));
        pending.trackLoaded(track("next_______", "Another song"));
        pending.noMatches();
        pending.loadFailed(new FriendlyException("stale", FriendlyException.Severity.COMMON, null));

        assertSame(expected, current);
        assertTrue(manager.getScheduler().snapshotQueue().isEmpty());
        assertEquals(expectedLoads, loads.size());
        assertNull(service.getAutoplayNotice(GUILD_ID));
    }

    @ParameterizedTest
    @ValueSource(strings = {"finish", "skip"})
    void existingQueueTakesPriority(String action) {
        AudioTrack seed = startSeed();
        AudioTrack queued = track("queued_____", "Queued song");
        manager.getScheduler().queue(queued);
        if (action.equals("finish")) finish(seed);
        else service.skip(guild);
        assertSame(queued, current);
        assertTrue(loads.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "disconnected", "stop", "single-repeat", "queue-repeat", "failed-recovery"})
    void doesNotRequestAutoplayOutsideNormalQueueExhaustion(String action) {
        AudioTrack seed = startSeed();
        switch (action) {
            case "disabled" -> { autoplay = false; finish(seed); }
            case "disconnected" -> { connected = false; finish(seed); }
            case "stop" -> {
                service.stop(guild);
                manager.getScheduler().onTrackEnd(manager.getPlayer(), seed, AudioTrackEndReason.STOPPED);
            }
            case "single-repeat" -> { manager.getScheduler().setRepeatMode("SINGLE"); finish(seed); }
            case "queue-repeat" -> { manager.getScheduler().setRepeatMode("ALL"); finish(seed); }
            case "failed-recovery" -> manager.getScheduler().skipIfCurrent(seed, manager.getScheduler().getPlaybackGeneration());
            default -> throw new AssertionError(action);
        }
        assertTrue(loads.isEmpty());
    }

    @Test
    void idleSubscriberDoesNotReplacePanelSubscriberAndCanUnsubscribe() {
        var panel = new ArrayList<MusicStateChange>();
        var idle = new ArrayList<MusicStateChange>();
        service.setGuildStateChangeListener(GUILD_ID, panel::add);
        Runnable unsubscribe = service.addStateChangeListener((id, change) -> idle.add(change));
        service.togglePause(guild);
        assertEquals(List.of(MusicStateChange.PAUSE), panel);
        assertEquals(panel, idle);
        unsubscribe.run();
        service.togglePause(guild);
        assertEquals(2, panel.size());
        assertEquals(1, idle.size());
    }

    @Test
    void pendingOrdinaryLoadsProtectIdleUntilEveryCallbackCompletes() {
        service.queueTrackByIdentifier(guild, "ytsearch:first", "youtube", ignored -> {});
        service.queueTrackByIdentifier(guild, "ytsearch:second", "youtube", ignored -> {});
        assertTrue(service.isPlaybackTransitioning(guild));
        loads.get(0).noMatches();
        assertTrue(service.isPlaybackTransitioning(guild));
        loads.get(1).loadFailed(new FriendlyException("fixture", FriendlyException.Severity.COMMON, null));
        assertTrue(!service.isPlaybackTransitioning(guild));
    }

    @Test
    void stopInvalidatesPendingLoadsSoLateResultsCannotRestartPlayback() {
        service.queueTrackByIdentifier(guild, "ytsearch:first", "youtube", ignored -> {});
        assertTrue(service.isPlaybackTransitioning(guild));
        service.stop(guild);
        assertTrue(!service.isPlaybackTransitioning(guild));
        loads.getFirst().trackLoaded(track("late_______", "Late result"));
        assertNull(current);
        assertTrue(service.getQueueSnapshot(guild).isEmpty());
    }

    @Test
    void autoplayFallbackRemainsProtectedUntilItFinishes() {
        finish(startSeed());
        assertTrue(service.isPlaybackTransitioning(guild));
        loads.getFirst().noMatches();
        assertTrue(service.isPlaybackTransitioning(guild));
        loads.getLast().noMatches();
        assertTrue(!service.isPlaybackTransitioning(guild));
    }

    @Test
    void permanentFailureIsSummarizedOnceWithoutRecoveryOrDuplicateEndNotifications() {
        autoplay = false;
        var seed = startSeed();
        var context = new TrackLoadContext(seed.getIdentifier(), seed.getIdentifier(), "youtube", 1L, "fixture", 0);
        seed.setUserData(context);
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(MusicPlayerService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start(); logger.addAppender(appender);
        try {
            var failure = new FriendlyException("restricted", FriendlyException.Severity.COMMON,
                    new YouTubePlaybackException(YoutubeFailureCategory.VIDEO_PRIVATE, "private"));
            manager.getScheduler().onTrackException(manager.getPlayer(), seed, failure);
            manager.getScheduler().onTrackException(manager.getPlayer(), seed, failure);
            var summaries = appender.list.stream().map(event -> event.getFormattedMessage())
                    .filter(message -> message.startsWith("event=YOUTUBE_PLAYBACK_FAILED")).toList();
            assertEquals(1, summaries.size());
            assertTrue(summaries.getFirst().contains("correlationId=" + context.correlationId()));
            assertTrue(summaries.getFirst().contains("failureCategory=VIDEO_PRIVATE"));
            assertTrue(appender.list.stream().filter(event -> event.getFormattedMessage()
                    .startsWith("event=YOUTUBE_PLAYBACK_FAILED"))
                    .allMatch(event -> event.getLevel() == ch.qos.logback.classic.Level.INFO));
            assertTrue(loads.isEmpty());
        } finally { logger.detachAppender(appender); appender.stop(); }
    }

    @Test
    void recoverableAttemptIsNotFinalFailureUntilBudgetIsExhausted() throws Exception {
        autoplay = false;
        var recoveryField = MusicPlayerService.class.getDeclaredField("trackRecoveryService");
        recoveryField.setAccessible(true);
        ((TrackRecoveryService) recoveryField.get(service)).updateConfig(true, 1, 0);
        var seed = startSeed();
        var context = new TrackLoadContext(seed.getIdentifier(), seed.getIdentifier(), "youtube", 1L, "fixture", 0);
        seed.setUserData(context);
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(MusicPlayerService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start(); logger.addAppender(appender);
        try {
            var failure = new FriendlyException("timeout", FriendlyException.Severity.SUSPICIOUS,
                    new YouTubePlaybackException(YoutubeFailureCategory.COMPANION_TIMEOUT, "timeout"));
            manager.getScheduler().onTrackException(manager.getPlayer(), seed, failure);
            assertEquals(0, appender.list.stream().filter(event -> event.getFormattedMessage()
                    .startsWith("event=YOUTUBE_PLAYBACK_FAILED")).count());
            assertEquals(1, loads.size());
            var replacement = track("next_______", "Replacement");
            loads.getFirst().trackLoaded(replacement);
            manager.getScheduler().onTrackException(manager.getPlayer(), replacement, failure);
            var summaries = appender.list.stream().map(event -> event.getFormattedMessage())
                    .filter(message -> message.startsWith("event=YOUTUBE_PLAYBACK_FAILED")).toList();
            assertEquals(1, summaries.size());
            assertTrue(summaries.getFirst().contains("retryCount=1"));
            assertTrue(summaries.getFirst().contains("correlationId=" + context.correlationId()));
            assertEquals(1, loads.size());
        } finally { logger.detachAppender(appender); appender.stop(); }
    }

    @ParameterizedTest
    @EnumSource(value = YoutubeFailureCategory.class, names = {
            "VIDEO_AGE_RESTRICTED", "VIDEO_PRIVATE", "VIDEO_UNAVAILABLE", "REGION_RESTRICTED"})
    void permanentCandidatesAreExcludedAcrossRequestsAndExpire(YoutubeFailureCategory category) {
        AudioTrack failed = track("blocked____", "Blocked song");
        manager.getScheduler().queue(failed);
        failTrack(failed, category);
        assertTrue(loads.isEmpty(), "Permanent failures must not recover or start another autoplay loop");

        finish(startSeed());
        loads.getLast().playlistLoaded(playlist(failed.makeClone()));
        assertEquals(2, loads.size(), "Excluded playlist must use the bounded artist fallback");
        loads.getLast().trackLoaded(failed.makeClone());
        assertNull(current, "Single-track fallback must also exclude the failed video");
        assertEquals("NO_MATCH", service.getAutoplayNotice(GUILD_ID));

        service.cleanupTransientCaches(System.currentTimeMillis() + 31 * 60_000L);
        finish(startSeed());
        AudioTrack availableAgain = failed.makeClone();
        loads.getLast().playlistLoaded(playlist(availableAgain));
        assertSame(availableAgain, current);
    }

    @Test
    void permanentCandidateDoesNotBlockManualRequestsOrTheirFailureReason() {
        AudioTrack failed = track("blocked____", "Blocked song");
        manager.getScheduler().queue(failed);
        failTrack(failed, YoutubeFailureCategory.VIDEO_AGE_RESTRICTED);
        var messages = new ArrayList<String>();
        service.queueTrackByIdentifier(guild, failed.getInfo().uri, "youtube", messages::add);
        assertEquals(1, loads.size(), "An explicit request must still reach the backend");
        loads.getLast().loadFailed(new FriendlyException("restricted", FriendlyException.Severity.COMMON,
                new YouTubePlaybackException(YoutubeFailureCategory.VIDEO_AGE_RESTRICTED, "restricted")));
        assertEquals(List.of("LOAD_FAILED:YOUTUBE_VIDEO_AGE_RESTRICTED"), messages);
    }

    @Test
    void excludedTopCandidateDoesNotHidePlayableAlternative() {
        AudioTrack failed = track("blocked____", "Seed song alternative");
        manager.getScheduler().queue(failed);
        failTrack(failed, YoutubeFailureCategory.VIDEO_PRIVATE);
        finish(startSeed());
        AudioTrack playable = track("next_______", "Another song");
        loads.getLast().playlistLoaded(playlist(failed.makeClone(), playable));
        assertSame(playable, current);
    }

    @Test
    void transientFailureDoesNotExcludeCandidate() throws Exception {
        var field = MusicPlayerService.class.getDeclaredField("trackRecoveryService");
        field.setAccessible(true);
        ((TrackRecoveryService) field.get(service)).updateConfig(false, 0, 0);
        AudioTrack failed = track("blocked____", "Another song");
        manager.getScheduler().queue(failed);
        failTrack(failed, YoutubeFailureCategory.COMPANION_TIMEOUT);
        finish(startSeed());
        AudioTrack candidate = failed.makeClone();
        loads.getLast().trackLoaded(candidate);
        assertSame(candidate, current);
    }

    @Test
    void searchCandidatesExcludeKnownFailuresBeforeApplyingLimit() {
        AudioTrack failed = track("blocked____", "Blocked song");
        manager.getScheduler().queue(failed);
        failTrack(failed, YoutubeFailureCategory.REGION_RESTRICTED);
        var results = new ArrayList<List<AudioTrack>>();
        service.searchTopTracks("fixture", 1, results::add, error -> { throw new AssertionError(error); });
        AudioTrack playable = track("next_______", "Playable song");
        loads.getLast().playlistLoaded(playlist(failed.makeClone(), playable));
        assertEquals(List.of(List.of(playable)), results);
        service.searchTopTracks("fixture", 1, results::add, error -> { throw new AssertionError(error); });
        loads.getLast().trackLoaded(failed.makeClone());
        assertEquals(List.of(), results.getLast());
    }

    @ParameterizedTest
    @ValueSource(strings = {"blocked____", "https://youtu.be/blocked____", "https://www.youtube.com/watch?v=blocked____"})
    void metadataFailureAlsoExcludesLaterRecommendations(String identifier) {
        var messages = new ArrayList<String>();
        service.queueTrackByIdentifier(guild, identifier, "youtube", messages::add);
        loads.getLast().loadFailed(new FriendlyException("private", FriendlyException.Severity.COMMON,
                new YouTubePlaybackException(YoutubeFailureCategory.VIDEO_PRIVATE, "private")));
        assertEquals(List.of("LOAD_FAILED:YOUTUBE_VIDEO_PRIVATE"), messages);
        finish(startSeed());
        loads.getLast().trackLoaded(track("blocked____", "Blocked song"));
        loads.getLast().noMatches();
        assertNull(current);
        assertEquals("NO_MATCH", service.getAutoplayNotice(GUILD_ID));
    }

    private void failTrack(AudioTrack track, YoutubeFailureCategory category) {
        manager.getScheduler().onTrackException(manager.getPlayer(), track,
                new FriendlyException("fixture", FriendlyException.Severity.COMMON,
                        new YouTubePlaybackException(category, "fixture")));
    }

    private AudioTrack startSeed() {
        AudioTrack seed = track("seed_______", "Seed song");
        manager.getScheduler().queue(seed);
        return seed;
    }

    private void finish(AudioTrack track) {
        current = null;
        manager.getScheduler().onTrackEnd(manager.getPlayer(), track, AudioTrackEndReason.FINISHED);
    }

    private AudioTrack track(String id, String title) {
        return source.buildAudioTrack(new AudioTrackInfo(title, "Fixture Artist", 180_000L,
                id, false, "https://www.youtube.com/watch?v=" + id));
    }

    private BasicAudioPlaylist playlist(AudioTrack... tracks) {
        return new BasicAudioPlaylist("fixture", List.of(tracks), null, true);
    }
}

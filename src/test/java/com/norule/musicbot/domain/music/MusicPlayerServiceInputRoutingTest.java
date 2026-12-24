package com.norule.musicbot.domain.music;

import com.norule.musicbot.config.domain.MusicConfig;
import com.norule.musicbot.gateway.bilibili.BilibiliAudioSourceAdapter;
import com.norule.musicbot.gateway.youtube.YouTubePlaybackRuntimeFactory;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.managers.AudioManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MusicPlayerServiceInputRoutingTest {
    @Test
    void diagnosticsNeverInitializePlayerOrClaimRestartedPlaybackIsActive() throws Exception {
        assertEquals("UNINITIALIZED", service.diagnosticPlayback(123).state());
        assertEquals("UNINITIALIZED", service.diagnosticPlayback(456).state());
        var field = MusicPlayerService.class.getDeclaredField("musicManagers");
        field.setAccessible(true);
        assertTrue(((java.util.Map<?, ?>) field.get(service)).isEmpty());
        assertTrue(identifiers.isEmpty());
    }

    @Test
    void musicResourcesKeepIdleGuildsAndIsolateOneBadGuildDuringConcurrentSampling() throws Exception {
        var field = MusicPlayerService.class.getDeclaredField("musicManagers");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var managers = (java.util.Map<Long, GuildMusicManager>) field.get(service);
        assertEquals(0, service.musicResources().players());
        assertTrue(managers.isEmpty());
        var current = new java.util.concurrent.atomic.AtomicReference<com.sedmelluq.discord.lavaplayer.track.AudioTrack>();
        var playing = monitorTrack(null, com.sedmelluq.discord.lavaplayer.track.AudioTrackState.PLAYING);
        var loading = monitorTrack("legacy", com.sedmelluq.discord.lavaplayer.track.AudioTrackState.LOADING);
        var badMetadataType = monitorTrack(123, com.sedmelluq.discord.lavaplayer.track.AudioTrackState.PLAYING);
        current.set(playing);
        for (long id = 1; id <= 1_000; id++) {
            boolean active = id <= 100;
            boolean paused = id == 1;
            boolean broken = id == 1_000;
            var audio = monitorPlayer(active ? current::get : () -> null, paused);
            var manager = new GuildMusicManager(audio, null, null, null, null, null, null, () -> {
                if (broken) throw new IllegalStateException("fixture unavailable");
                return active;
            });
            managers.put(id, manager);
        }
        var snapshot = service.musicResources();
        assertEquals(1_000, snapshot.players());
        assertEquals(99, snapshot.playing());
        assertEquals(1, snapshot.paused());
        assertEquals(899, snapshot.idle());
        assertEquals(1, snapshot.failedGuilds());
        assertEquals(1_000, snapshot.firstFailure().guildId());
        var scheduler = managers.get(2L).getScheduler();
        scheduler.queue(loading);
        assertEquals(1, service.musicResources().loading());
        scheduler.queue(badMetadataType);
        assertEquals(99, service.musicResources().playing());

        try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var removed = managers.get(500L);
            var task = executor.submit(() -> {
                for (int i = 0; i < 5_000; i++) {
                    current.set(i % 2 == 0 ? loading : null);
                    managers.remove(500L);
                    managers.put(500L, removed);
                }
            });
            for (int i = 0; i < 40; i++) {
                var sample = service.musicResources();
                assertEquals(sample.players(), sample.idle() + sample.playing() + sample.paused()
                        + sample.loading() + sample.recovering() + sample.failedGuilds());
            }
            task.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            managers.clear();
        }
    }

    private static AudioPlayerManager monitorPlayer(
            java.util.function.Supplier<com.sedmelluq.discord.lavaplayer.track.AudioTrack> current, boolean paused) {
        var scheduled = new java.util.concurrent.atomic.AtomicReference<com.sedmelluq.discord.lavaplayer.track.AudioTrack>();
        Class<?> player = com.sedmelluq.discord.lavaplayer.player.AudioPlayer.class;
        var instance = Proxy.newProxyInstance(player.getClassLoader(), new Class<?>[]{player},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPlayingTrack" -> scheduled.get() == null ? current.get() : scheduled.get();
                    case "isPaused" -> paused;
                    case "startTrack" -> {
                        scheduled.set((com.sedmelluq.discord.lavaplayer.track.AudioTrack) args[0]);
                        yield true;
                    }
                    default -> null;
                });
        return (AudioPlayerManager) Proxy.newProxyInstance(AudioPlayerManager.class.getClassLoader(),
                new Class<?>[]{AudioPlayerManager.class}, (proxy, method, args) -> instance);
    }

    private static com.sedmelluq.discord.lavaplayer.track.AudioTrack monitorTrack(
            Object userData, com.sedmelluq.discord.lavaplayer.track.AudioTrackState state) {
        Class<com.sedmelluq.discord.lavaplayer.track.AudioTrack> type = com.sedmelluq.discord.lavaplayer.track.AudioTrack.class;
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) ->
                switch (method.getName()) {
                    case "getUserData" -> userData;
                    case "getState" -> state;
                    default -> null;
                }));
    }

    @Test
    void classifiesStoredPlaylistMediaIndependentlyOfDisplayLabelAndBackend() {
        assertEquals(MusicPlaybackMetrics.Source.YOUTUBE, service.requestSource("播放清單", "https://youtu.be/dQw4w9WgXcQ"));
        assertEquals(MusicPlaybackMetrics.Source.SPOTIFY, service.requestSource("spotify", "https://youtu.be/dQw4w9WgXcQ"));
        assertEquals(MusicPlaybackMetrics.Source.BILIBILI, service.requestSource("播放清單", "https://b23.tv/1DvRnBr"));
    }
    @TempDir
    Path tempDir;
    private MusicPlayerService service;
    private AudioPlayerManager realManager;
    private Guild guild;
    private final List<String> identifiers = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        MusicConfig config = MusicConfig.defaultValues();
        CipherPolicy policy = new CipherPolicy(false);
        YouTubePlaybackTrackFactory tracks = YouTubePlaybackTrackFactory.youtubeSource();
        service = new MusicPlayerService(tempDir, ignored -> 100, ignored -> 365, ignored -> 100,
                config, tempDir.resolve("music.db"), SpotifyPlaylistInspector.noOp(), tracks,
                new BilibiliAudioSourceAdapter(config.getBilibili()), policy,
                auth -> YouTubePlaybackRuntimeFactory.createSource(config.getCipher(), policy, auth, tracks));
        var managerField = MusicPlayerService.class.getDeclaredField("playerManager");
        managerField.setAccessible(true);
        realManager = (AudioPlayerManager) managerField.get(service);
        // Intercept the final load boundary: exercise real routing/validation without platform requests.
        AudioPlayerManager capturingManager = (AudioPlayerManager) Proxy.newProxyInstance(
                AudioPlayerManager.class.getClassLoader(), new Class<?>[] {AudioPlayerManager.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("loadItemOrdered")) {
                        identifiers.add((String) args[1]);
                        return CompletableFuture.completedFuture(null);
                    }
                    if (method.getName().equals("loadItem")) {
                        identifiers.add((String) args[0]);
                        return CompletableFuture.completedFuture(null);
                    }
                    return method.invoke(realManager, args);
                });
        managerField.set(service, capturingManager);
        AudioManager audio = (AudioManager) Proxy.newProxyInstance(
                AudioManager.class.getClassLoader(), new Class<?>[] {AudioManager.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("setSendingHandler") || method.getName().equals("getConnectedChannel")) {
                        return null;
                    }
                    throw new AssertionError("Unexpected audio call: " + method.getName());
                });
        guild = (Guild) Proxy.newProxyInstance(Guild.class.getClassLoader(), new Class<?>[] {Guild.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getIdLong" -> 123L;
                    case "isDetached" -> false;
                    case "getAudioManager" -> audio;
                    default -> throw new AssertionError("Unexpected guild call: " + method.getName());
                });
    }

    @AfterEach
    void tearDown() {
        if (realManager != null) {
            realManager.shutdown();
        }
    }

    @Test
    void sharedPlaybackEntryLoadsOnlyFirstUrlAndKeepsSearchRouting() {
        String share = "\u5206\u4EAB\n[\u6B4C\u66F2](https://b23.tv/1DvRnBr) https://example.com/b";
        assertTrue(service.isUrlLikeInput(share));
        service.loadAndPlay(guild, response -> { }, share);
        assertEquals(List.of("https://b23.tv/1DvRnBr"), identifiers);

        String query = "\u5B8B\u51AC\u91CE \u8463\u5C0F\u59D0";
        assertFalse(service.isUrlLikeInput("  " + query + "  "));
        service.loadAndPlay(guild, response -> { }, "  " + query + "  ");
        service.searchTopTracks("  " + query + "  ", 10, result -> { }, error -> { });
        assertEquals(List.of("https://b23.tv/1DvRnBr", "ytsearch:" + query, "ytsearch:" + query), identifiers);
    }

    @Test
    void playlistInputUsesSameNormalizationBeforeLoading() {
        service.addTrackToPlaylistByInput(guild, "fixture", "share <https://b23.tv/1DvRnBr>",
                1L, "fixture", result -> { }, error -> { });
        assertEquals(List.of("https://b23.tv/1DvRnBr"), identifiers);
    }

    @Test
    void preservesSchemeCaseAndRawParametersAtPlaybackBoundary() {
        String url = "HTTP://b23.tv/1DvRnBr?z=x%26y&a=1&a=2#part%202";
        service.loadAndPlay(guild, response -> { }, "share <" + url + ">");
        assertEquals(List.of(url), identifiers);
    }

    @Test
    void extractedMalformedUrlAndDisabledDirectHttpStillFailValidation() {
        List<String> responses = new ArrayList<>();
        service.loadAndPlay(guild, responses::add, "share https://example.com/a?q=%ZZ https://b23.tv/1DvRnBr");
        service.loadAndPlay(guild, responses::add, "share https://127.0.0.1/song.mp3");
        assertEquals(2, responses.size());
        assertTrue(responses.stream().allMatch(response -> response.startsWith("LOAD_FAILED:")));
        assertTrue(identifiers.isEmpty());
    }

    @Test
    void emptyPlaylistInputAndSearchRetainEmptyResults() {
        for (String input : new String[] {null, "", " \t\n"}) {
            assertFalse(service.isUrlLikeInput(input));
            service.searchTopTracks(input, 10, results -> assertTrue(results.isEmpty()), error -> {
                throw new AssertionError(error);
            });
            service.addTrackToPlaylistByInput(guild, "fixture", input, 1L, "fixture",
                    result -> assertEquals(MusicDataService.PlaylistMutationStatus.EMPTY, result.status()),
                    error -> { throw new AssertionError(error); });
        }
        assertTrue(identifiers.isEmpty());
    }

    @Test
    void youtubePlaylistImportAndSearchRouting() throws Exception {
        var dataField = MusicPlayerService.class.getDeclaredField("musicDataService");
        dataField.setAccessible(true);
        var data = (MusicDataService) dataField.get(service);
        var seed = new MusicDataService.PlaybackEntry(0L, "seed", "artist", "youtube",
                "https://www.youtube.com/watch?v=AAAAAAAAAAA", null, 1000L, 1L, "fixture");
        assertEquals(MusicDataService.PlaylistMutationStatus.SUCCESS,
                data.savePlaylist(123L, "batch", List.of(seed), 1L, "fixture").status());
        assertEquals(MusicDataService.PlaylistMutationStatus.SUCCESS,
                data.savePlaylist(123L, "search", List.of(seed), 1L, "fixture").status());
        var source = (dev.lavalink.youtube.YoutubeAudioSourceManager) realManager.getSourceManagers().stream()
                .filter(value -> "youtube".equals(value.getSourceName())).findFirst().orElseThrow();
        var fixtureTracks = new ArrayList<com.sedmelluq.discord.lavaplayer.track.AudioTrack>();
        for (int i = 0; i < 102; i++) {
            String id = String.format("%011d", i);
            fixtureTracks
                    .add(source.buildAudioTrack(new com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo("song-" + i,
                            "artist", 180000L, id, false, "https://www.youtube.com/watch?v=" + id)));
        }
        var response = new java.util.concurrent.atomic.AtomicReference<com.sedmelluq.discord.lavaplayer.track.AudioPlaylist>(
                new com.sedmelluq.discord.lavaplayer.track.BasicAudioPlaylist("fixture", fixtureTracks, null, false));
        var managerField = MusicPlayerService.class.getDeclaredField("playerManager");
        managerField.setAccessible(true);
        var fake = (AudioPlayerManager) Proxy.newProxyInstance(AudioPlayerManager.class.getClassLoader(),
                new Class<?>[] { AudioPlayerManager.class }, (proxy, method, args) -> {
                    if (method.getName().equals("loadItem") || method.getName().equals("loadItemOrdered")) {
                        ((com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler) args[args.length - 1])
                                .playlistLoaded(response.get());
                        return CompletableFuture.completedFuture(null);
                    }
                    return method.invoke(realManager, args);
                });
        managerField.set(service, fake);
        var batchFuture = new CompletableFuture<MusicDataService.PlaylistTrackAddResult>();
        service.addTrackToPlaylistByInput(guild, "batch",
                "https://music.youtube.com/playlist?list=PL12345678901234567890123456789012", 1L, "fixture",
                batchFuture::complete, error -> batchFuture.completeExceptionally(new AssertionError(error)));
        var batch = batchFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(MusicDataService.PlaylistMutationStatus.SUCCESS, batch.status());
        assertEquals(99, batch.batchAdded());
        assertEquals(100, batch.trackCount());
        response.set(
                new com.sedmelluq.discord.lavaplayer.track.BasicAudioPlaylist("search", fixtureTracks, null, true));
        var searchFuture = new CompletableFuture<MusicDataService.PlaylistTrackAddResult>();
        service.addTrackToPlaylistByInput(guild, "search", "J-pop", 1L, "fixture", searchFuture::complete,
                error -> searchFuture.completeExceptionally(new AssertionError(error)));
        var search = searchFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(MusicDataService.PlaylistMutationStatus.SUCCESS, search.status());
        assertEquals(2, search.trackCount());

    }
@Test
void playlistQueueLimitCapsAtHundred() throws Exception {
    var config = new MusicConfig(false, 5, false, null, null, 100, 365, 200, null, null, null, null, null);
    var apply = MusicPlayerService.class.getDeclaredMethod("applyGlobalMusicConfig", MusicConfig.class);
    apply.setAccessible(true);
    apply.invoke(service, config);
    var field = MusicPlayerService.class.getDeclaredField("playlistTrackLimit");
    field.setAccessible(true);
    assertEquals(100, field.getInt(service));
    
}
}

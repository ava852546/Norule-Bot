package com.norule.musicbot.discord.bot.gateway.panel;

import com.norule.musicbot.ShortUrlService;
import com.norule.musicbot.config.BotConfig;
import com.norule.musicbot.config.GuildSettingsService;
import com.norule.musicbot.config.domain.MusicConfig;
import com.norule.musicbot.config.domain.RuntimeConfigSnapshot;
import com.norule.musicbot.discord.bot.app.MusicCommandService;
import com.norule.musicbot.domain.music.CipherPolicy;
import com.norule.musicbot.domain.music.MusicPanelMode;
import com.norule.musicbot.domain.music.MusicPlayerService;
import com.norule.musicbot.domain.music.YouTubePlaybackTrackFactory;
import com.norule.musicbot.gateway.youtube.YouTubePlaybackRuntimeFactory;
import com.norule.musicbot.service.music.MusicCommandChannelProvisioningService;
import com.norule.musicbot.service.music.MusicPanelBindingService;
import com.norule.musicbot.shorturl.SqliteShortUrlRepository;
import com.norule.musicbot.storage.sqlite.MusicCommandChannelProvisioningSqliteRepository;
import com.norule.musicbot.storage.sqlite.MusicPanelSqliteRepository;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import com.norule.musicbot.web.TestHttpExchange;
import com.norule.musicbot.web.infra.WebControlServer;
import com.norule.musicbot.web.infra.WebSettings;
import com.norule.musicbot.web.service.GuildSettingsWebService;
import com.norule.musicbot.web.session.WebSessionManager;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.tree.MessageComponentTree;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.managers.AudioManager;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Response;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the real refresh service, coordinator, renderer and durable bindings against delayed Discord actions. */
class MusicPanelLifecycleTest {
    @Test
    void legacyMissingEmbedPermissionRejectsBeforeAnyPanelSendOrDeletion() {
        unsubscribe.run();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withPanelMode(MusicPanelMode.LEGACY)));
        discord.deniedPermission = Permission.MESSAGE_EMBED_LINKS;
        var source = discord.channels.get(20L);
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(MusicPanelRefreshService.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            for (int i = 0; i < 20; i++) {
                assertThrows(IllegalStateException.class, () -> panels.validatePlayTarget(discord.guild, source, "/play"));
            }
            assertEquals(1, logs.list.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                    && e.getFormattedMessage().contains("MUSIC_PANEL_TARGET_RESOLUTION_FAILED")).count());
            discord.deniedPermission = null;
            panels.validatePlayTarget(discord.guild, source, "/play");
            assertEquals(1, logs.list.stream().filter(e -> e.getFormattedMessage().contains("event=PERMISSION_RESTORED")).count());
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
        assertTrue(discord.creates.isEmpty());
        assertTrue(discord.deletes.isEmpty());
    }

    @TempDir Path directory;
    final MusicPanelRefreshCoordinatorTest.ManualScheduler scheduler = new MusicPanelRefreshCoordinatorTest.ManualScheduler();
    final Discord discord = new Discord();
    final MusicPanelStateStore store = new MusicPanelStateStore();
    GuildSettingsService settings;
    MusicPlayerService music;
    MusicCommandService owner;
    MusicPanelRefreshService panels;
    MusicPanelModeResolver modes;
    MusicPanelSqliteRepository bindings;
    Runnable unsubscribe;
    boolean simulatedLoads;
    boolean simulatedProgress;
    boolean simulatedStream;
    boolean simulatedPaused;
    boolean simulatedPlaylist;
    int queuePreviewReads;
    long progressPosition;
    com.norule.musicbot.discord.bot.gateway.DiscordBackgroundRestQueue progressQueue;
    Consumer<String> loaded;
    int loadCalls;
    java.util.concurrent.Executor interactionExecutor = Runnable::run;
    MusicPanelController routedPanel;
    com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackCommandHandler routedPlayback;
    final com.sedmelluq.discord.lavaplayer.track.AudioTrack searchTrack = proxy(
            com.sedmelluq.discord.lavaplayer.track.AudioTrack.class, (o, m, a) -> switch (m.getName()) {
                case "getInfo" -> new com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo(
                        "Test track", "Artist", 60_000, "track-id", simulatedStream, "https://youtu.be/test-track1");
                case "getDuration" -> simulatedProgress ? 1_200_000L : 60_000L;
                case "getPosition" -> progressPosition;
                default -> null;
            });

    @BeforeEach
    void setup() {
        var defaults = new BotConfig("", null, "&", false, null, null, null, null, "en", 0, 0,
                null, null, null, null, null, null, null, null, null, null, null, null, null);
        settings = new GuildSettingsService(directory.resolve("guilds"), defaults);
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(10L)));
        var policy = new CipherPolicy(false);
        var config = MusicConfig.defaultValues();
        music = new MusicPlayerService(directory, id -> 100, id -> 365, id -> 100, config, policy,
                auth -> YouTubePlaybackRuntimeFactory.createSource(config.getCipher(), policy, auth, YouTubePlaybackTrackFactory.youtubeSource())) {
            @Override public boolean isPaused(Guild guild) {
                return simulatedPaused || super.isPaused(guild);
            }
            @Override public boolean isPlaylistLoading(long guildId) {
                return simulatedPlaylist || super.isPlaylistLoading(guildId);
            }
            @Override public com.norule.musicbot.domain.music.TrackScheduler.QueuePreview getQueuePreview(Guild guild, int limit) {
                queuePreviewReads++;
                return super.getQueuePreview(guild, limit);
            }
            @Override public com.sedmelluq.discord.lavaplayer.track.AudioTrack getCurrentTrack(Guild guild) {
                return simulatedProgress ? searchTrack : super.getCurrentTrack(guild);
            }
            @Override public void searchTopTracks(String query, int limit,
                    Consumer<List<com.sedmelluq.discord.lavaplayer.track.AudioTrack>> success, Consumer<String> failure) {
                if (!simulatedLoads) throw new AssertionError("Unexpected network search");
                success.accept(List.of(searchTrack));
            }
            @Override public void loadAndPlay(Guild guild, Consumer<String> reply, String input, Long userId, String userName,
                                              String requestSource) {
                if (!simulatedLoads) throw new AssertionError("Unexpected network load");
                loadCalls++; loaded = reply;
            }
            @Override public void queueTrackByIdentifier(Guild guild, String identifier, String source,
                    Consumer<String> reply, Long userId, String userName) {
                if (!simulatedLoads) throw new AssertionError("Unexpected network selection load");
                loadCalls++; loaded = reply;
            }
        };
        var database = new SqliteDatabase(directory.resolve("bindings.db"));
        owner = new MusicCommandService(music, RuntimeConfigSnapshot.from(defaults, directory), settings,
                new com.norule.musicbot.ModerationService(directory.resolve("moderation")), null,
                new ShortUrlService(new SqliteShortUrlRepository(directory.resolve("urls.db"))), null, null, null,
                new MusicCommandChannelProvisioningService(new MusicCommandChannelProvisioningSqliteRepository(database))) {
            @Override public com.norule.musicbot.discord.bot.gateway.DiscordBackgroundRestQueue backgroundRest() {
                return progressQueue == null ? super.backgroundRest() : progressQueue;
            }
            @Override public JDA currentJda() { return discord.jda; }
            @Override public java.util.concurrent.ScheduledExecutorService scheduler() { return scheduler; }
            @Override public java.util.concurrent.Executor interactionWorkers() { return interactionExecutor; }
            @Override public boolean isBotReadyForSlashCommands() { return true; }
            @Override public MusicPanelController musicPanelController() {
                return routedPanel == null ? super.musicPanelController() : routedPanel;
            }
            @Override public boolean isMusicCommandChannelAllowed(Guild guild, long channelId) {
                return musicPanelController().isCommandChannelAllowed(guild, channelId);
            }
            @Override public com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackCommandHandler playbackCommandHandler() {
                return routedPlayback == null ? super.playbackCommandHandler() : routedPlayback;
            }
            @Override public Map<Long, MusicPanelStateStore.PanelRef> panelRefs() { return store.panelRefs(); }
            @Override public void requestPanelRefresh(long guildId, RefreshReason reason) {
                if (panels != null) panels.requestRefresh(guildId, reason);
            }
        };
        owner.shutdown(); // Remove production timers/listener; tests drive the actual service with a virtual clock.
        bindings = new MusicPanelSqliteRepository(database);
        store.initializePersistence(new MusicPanelBindingService(bindings));
        modes = new MusicPanelModeResolver(settings);
        panels = new MusicPanelRefreshService(owner, store, new MusicPanelRenderer(owner, store), scheduler, 30_000, modes, scheduler::nanos,
                (channel, id, snapshot, background, diagnostics) -> channel.editMessageEmbedsById(id, snapshot.embed())
                        .setComponents(snapshot.components()));
        unsubscribe = settings.onMusicSettingsChanged(panels::settingsChanged);
    }

    @AfterEach
    void close() throws Exception {
        if (unsubscribe != null) unsubscribe.run();
        if (panels != null) panels.close();
        if (progressQueue != null) progressQueue.close();
        if (owner != null) owner.shutdown();
        scheduler.shutdownNow();
        if (music != null) {
            var field = MusicPlayerService.class.getDeclaredField("playerManager");
            field.setAccessible(true);
            ((AudioPlayerManager) field.get(music)).shutdown();
        }
    }

    void seed(long channel, long message) {
        discord.messages.put(message, discord.message(channel, message));
        store.activatePanelRef(1, new MusicPanelStateStore.PanelRef(channel, message), 0);
    }

    void drain() { scheduler.advance(3_000); }

    @ParameterizedTest
    @ValueSource(strings = {"play", "music-panel"})
    void realSlashFlowAcknowledgesBeforeDispatchingPlaybackOrPanelRecovery(String command) {
        simulatedLoads = true;
        discord.connected = true;
        routedPanel = new MusicPanelController(owner, null, panels::refreshPanel, panels, modes);
        routedPlayback = new com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackCommandHandler(
                owner, routedPanel, new com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackText(owner::i18nService));
        var work = new java.util.ArrayDeque<Runnable>();
        interactionExecutor = work::add;
        var interaction = new PlaybackInteraction("https://youtu.be/test-track1");
        interaction.command = command;
        interaction.incomingChannel = discord.channels.get(10L);
        interaction.delayAcks = true;
        var event = new net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent(discord.jda, 1, interaction.slash());
        var flow = new com.norule.musicbot.discord.bot.flow.SlashFlow(owner, new com.norule.musicbot.discord.gateway.InMemorySignals());
        flow.run(event);
        assertNotNull(interaction.ackCompleted);
        assertTrue(work.isEmpty());
        flow.run(event);
        interaction.ackCompleted.accept(interaction.hook);
        assertEquals(1, work.size());
        scheduler.advance(10_000);
        assertEquals(0, loadCalls);
        assertTrue(discord.creates.isEmpty());
        work.remove().run();
        drain();
        assertEquals("play".equals(command) ? 1 : 0, loadCalls);
        assertEquals("music-panel".equals(command) ? List.of(10L) : List.of(), discord.creates);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 10, 11, 96, 500})
    @SuppressWarnings("unchecked")
    void renderedQueueUsesOnlyTenMetadataRecordsAndPreservesAllTracks(int count) throws Exception {
        var player = proxy(com.sedmelluq.discord.lavaplayer.player.AudioPlayer.class, (o, m, a) -> switch (m.getName()) {
            case "getPlayingTrack" -> searchTrack;
            case "addListener" -> null;
            case "startTrack" -> false;
            case "isPaused" -> false;
            case "getVolume" -> 100;
            default -> null;
        });
        var manager = new com.norule.musicbot.domain.music.GuildMusicManager(
                proxy(AudioPlayerManager.class, (o, m, a) -> player), null, null, null, null, null, null, () -> true);
        for (int i = 0; i < count; i++) {
            int index = i;
            manager.getScheduler().queue(proxy(com.sedmelluq.discord.lavaplayer.track.AudioTrack.class, (o, m, a) -> {
                if (m.getName().equals("getInfo")) {
                    assertTrue(index < 10, "Undisplayed metadata must not be read");
                    return new com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo(
                            "Song-" + index + "x".repeat(180), "Artist".repeat(30), 60_000, "id-" + index, false, null);
                }
                return null;
            }), true);
        }
        var field = MusicPlayerService.class.getDeclaredField("musicManagers");
        field.setAccessible(true);
        ((Map<Long, com.norule.musicbot.domain.music.GuildMusicManager>) field.get(music)).put(1L, manager);
        var renderer = new MusicPanelRenderer(owner, store);
        for (String lang : List.of("zh-TW", "zh-CN", "en")) {
            var embed = renderer.panelEmbed(discord.guild, lang).build();
            var queue = embed.getFields().getFirst();
            assertTrue(embed.getDescription().contains("Test track"));
            assertTrue(queue.getName().endsWith("(" + count + ")"));
            for (int i = 0; i < Math.min(10, count); i++) assertTrue(queue.getValue().contains("Song-" + i));
            assertFalse(queue.getValue().contains("Song-10"));
            assertTrue(queue.getValue().length() <= 1024);
            if (count > 10) assertTrue(queue.getValue().endsWith(owner.musicText(lang, "panel_more_tracks",
                    Map.of("count", String.valueOf(count - 10)))));
        }
        assertEquals(count, music.getQueueSnapshot(discord.guild).size());
    }

    @Test
    void batchOriginDefersButManualStateAndCompletionStillFlushThroughSameWriter() {
        seed(10, 100);
        simulatedPlaylist = true;
        for (int i = 0; i < 96; i++) {
            panels.requestRefresh(1, RefreshReason.BATCH_PROGRESS);
            scheduler.advance(500);
        }
        assertTrue(discord.editResults.isEmpty());
        assertEquals(0, scheduler.pending());
        panels.requestRefresh(1, RefreshReason.STATE_CHANGED); // Actual stop/speed/leave remains foreground.
        drain();
        assertEquals(1, discord.editResults.size());
        panels.requestRefresh(1, RefreshReason.BATCH_COMPLETE); // Another job still exists.
        drain();
        assertEquals(1, discord.editResults.size());
        simulatedPlaylist = false;
        panels.requestRefresh(1, RefreshReason.BATCH_COMPLETE);
        drain(); // Identical final payload is skipped.
        assertEquals(1, discord.editResults.size());
    }

    @Test
    void periodicFrozenAndSubsecondProgressSkipsPatchButVisibleSecondsUpdate() {
        panels.close();
        progressQueue = new com.norule.musicbot.discord.bot.gateway.DiscordBackgroundRestQueue(scheduler, scheduler::nanos);
        panels = new MusicPanelRefreshService(owner, store, new MusicPanelRenderer(owner, store), scheduler, 8_000, modes,
                scheduler::nanos, (channel, id, snapshot, background, diagnostics) ->
                        channel.editMessageEmbedsById(id, snapshot.embed()).setComponents(snapshot.components()));
        seed(10, 100);
        simulatedProgress = true;
        discord.connected = true;
        for (long position : new long[]{50_000, 50_000, 50_100, 50_900, 51_000}) {
            progressPosition = position;
            store.markRefreshed(1, store.getPanelRef(1), 0);
            panels.refreshPanelPeriodic(1);
            drain();
            scheduler.advance(1_000); // Run background admission scheduled by the coordinator drain.
        }
        assertEquals(2, discord.editResults.size(), "Only visible progress changes should PATCH");
    }

    @ParameterizedTest
    @ValueSource(strings = {"live", "paused", "disconnected", "idle"})
    void periodicSweepDoesNotRefreshWithoutVisibleProgress(String state) {
        seed(10, 100);
        simulatedProgress = !"idle".equals(state);
        simulatedStream = "live".equals(state);
        simulatedPaused = "paused".equals(state);
        discord.connected = !"disconnected".equals(state);
        store.markRefreshed(1, store.getPanelRef(1), 0);
        panels.refreshPanelPeriodic(1);
        drain();
        assertTrue(discord.editResults.isEmpty());
        assertEquals(0, queuePreviewReads, "Inactive progress must not even render a payload");
    }

    @Test
    void progressWithDirtyBatchRendersOnlyAfterAdmissionAndDeduplicatesLatestPayload() {
        panels.close();
        progressQueue = new com.norule.musicbot.discord.bot.gateway.DiscordBackgroundRestQueue(scheduler, scheduler::nanos);
        var delivered = new ArrayList<MusicPanelSnapshot>();
        panels = new MusicPanelRefreshService(owner, store, new MusicPanelRenderer(owner, store), scheduler, 8_000, modes,
                scheduler::nanos, (channel, id, snapshot, background, diagnostics) -> {
            delivered.add(snapshot);
            return channel.editMessageEmbedsById(id, snapshot.embed()).setComponents(snapshot.components());
        });
        seed(10, 100);
        simulatedProgress = true;
        simulatedPlaylist = true;
        discord.connected = true;
        progressQueue.pause(5_000);
        panels.requestRefresh(1, RefreshReason.BATCH_PROGRESS);
        store.markRefreshed(1, store.getPanelRef(1), 0);
        panels.refreshPanelPeriodic(1); // Dirty batch alone must not suppress the 8-second due check.
        scheduler.advance(1_000);
        assertEquals(0, queuePreviewReads, "No historical embed may be retained during admission wait");
        assertTrue(delivered.isEmpty());
        progressPosition = 50_000;
        scheduler.advance(5_000);
        assertEquals(1, queuePreviewReads);
        assertEquals(1, delivered.size());
        assertTrue(delivered.getFirst().embed().getDescription().contains("00:50"));
        panels.requestRefresh(1, RefreshReason.BATCH_PROGRESS);
        panels.requestRefresh(1, RefreshReason.PERIODIC_REFRESH);
        drain();
        assertEquals(1, delivered.size(), "Identical payload after admission must not PATCH");
    }

    @ParameterizedTest
    @EnumSource(MusicPanelMode.class)
    void unsetConfiguredChannelCanReplaceOldPanelWithoutUnboxingNull(MusicPanelMode configured) {
        unsubscribe.run();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(null).withPanelMode(configured)));
        seed(10, 100);
        var selection = modes.resolve(discord.guild);
        assertNull(selection.channelId());
        assertEquals(MusicPanelMode.LEGACY, selection.effective());
        var errors = new ArrayList<String>();
        panels.playQueued(discord.guild, discord.channels.get(20L), selection, errors::add);
        drain();
        assertTrue(errors.isEmpty(), errors.toString());
        assertEquals(List.of(20L), discord.creates);
        assertEquals(20, store.getPanelRef(1).channelId);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void legacyTextAndThreadTargetsSurviveCacheMissWithoutChangingSettings(boolean thread) {
        unsubscribe.run();
        settings.updateSettings(1, st -> st.withMusic(st.getMusic().withCommandChannelId(null)));
        GuildMessageChannel source = thread ? discord.channel(20, ThreadChannel.class) : discord.channels.get(20L);
        discord.channels.remove(20L);
        var errors = new ArrayList<String>();
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(MusicPanelRefreshService.class);
        var previousLevel = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            panels.validatePlayTarget(discord.guild, source, "/play");
            String diagnostic = logs.list.getLast().getFormattedMessage();
            for (String field : List.of("cacheHit=false", "interactionFallback=true", "isThread=" + thread,
                    "channelType=" + source.getType(), "viewAllowed=true", "sendAllowed=true", "embedAllowed=true")) {
                assertTrue(diagnostic.contains(field), diagnostic);
            }
        } finally {
            logger.detachAppender(logs);
            logger.setLevel(previousLevel);
            logs.stop();
        }
        panels.playQueuedInChannel(discord.guild, source, modes.resolve(discord.guild), "/play", errors::add);
        drain();
        assertTrue(errors.isEmpty(), errors.toString());
        assertEquals(List.of(20L), discord.creates);
        assertEquals(20, store.getPanelRef(1).channelId);
        assertNull(settings.getMusic(1).getCommandChannelId());
        assertEquals(MusicPanelMode.MODERN, settings.getMusic(1).getPanelMode());
        if (thread) assertTrue(discord.checkedPermissions.contains(Permission.MESSAGE_SEND_IN_THREADS));
        long oldMessage = store.getPanelRef(1).messageId;
        panels.playQueuedInChannel(discord.guild, source, modes.resolve(discord.guild), "/play", errors::add);
        drain();
        assertTrue(errors.isEmpty(), errors.toString());
        assertEquals(List.of(20L, 20L), discord.creates);
        assertEquals(List.of(oldMessage), discord.deletes);
        assertEquals(1, discord.messages.size(), "A cache miss must not leave duplicate managed panels");
    }

    @Test
    void cachedThreadCanReplaceAndRefreshOnlyItsManagedPanel() {
        unsubscribe.run();
        settings.updateSettings(1, st -> st.withMusic(st.getMusic().withCommandChannelId(null)));
        var thread = discord.channel(40, ThreadChannel.class);
        discord.threads.put(40L, thread);
        seed(40, 100);
        for (int i = 0; i < 20; i++) {
            panels.playQueuedInChannel(discord.guild, thread, modes.resolve(discord.guild), "/play", error -> fail(error));
        }
        drain();
        assertEquals(List.of(40L), discord.creates);
        assertEquals(List.of(100L), discord.deletes);
        panels.refreshPanel(1);
        drain();
        assertEquals(40, store.getPanelRef(1).channelId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"permission", "thread-permission", "locked-thread", "unsupported"})
    void invalidTargetsAreRejectedBeforeActualSlashLoad(String scenario) {
        simulatedLoads = true;
        discord.connected = true;
        unsubscribe.run();
        settings.updateSettings(1, st -> st.withMusic(st.getMusic().withCommandChannelId(null)));
        var interaction = new PlaybackInteraction("https://youtu.be/test-track1");
        if (scenario.equals("permission")) discord.denied = 20;
        else {
            interaction.incomingChannel = scenario.equals("unsupported")
                    ? discord.channel(20, net.dv8tion.jda.api.entities.channel.concrete.StageChannel.class)
                    : discord.channel(20, ThreadChannel.class);
            discord.channels.remove(20L);
            if (scenario.equals("thread-permission")) discord.denied = 20;
            if (scenario.equals("locked-thread")) discord.threadWritable = false;
        }
        var controller = new MusicPanelController(owner, null, panels::refreshPanel, panels, modes);
        var handler = new com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackCommandHandler(
                owner, controller, new com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackText(owner::i18nService));
        interaction.startPlay(handler);
        drain();
        assertEquals(0, loadCalls);
        assertTrue(discord.creates.isEmpty());
    }

    @Test
    void modernTargetDoesNotRequireAnInteractionChannel() {
        var errors = new ArrayList<String>();
        panels.playQueued(discord.guild, (Long) null, modes.resolve(discord.guild), "/play", errors::add);
        drain();
        assertTrue(errors.isEmpty());
        assertEquals(List.of(10L), discord.creates);
    }

    @Test
    void clearingModernSettingDuringLoadStillCreatesLegacyAtValidSourceWhenNoPanelExists() {
        var initial = modes.resolve(discord.guild);
        unsubscribe.run();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(null)));
        var errors = new ArrayList<String>();
        panels.playQueued(discord.guild, 20L, initial, "/play", errors::add);
        drain();
        assertTrue(errors.isEmpty(), errors.toString());
        assertEquals(List.of(20L), discord.creates);
        assertTrue(modes.resolve(discord.guild).fallback());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/play", "search-selection"})
    void modernChannelDeletedDuringLoadUsesRetainedInteractionId(String source) {
        var modern = modes.resolve(discord.guild);
        seed(10, 100);
        discord.channels.remove(10L);
        var errors = new ArrayList<String>();
        panels.playQueued(discord.guild, 20L, modern, source, errors::add);
        drain();
        assertTrue(errors.isEmpty(), errors.toString());
        assertTrue(modes.resolve(discord.guild).fallback());
        assertEquals(List.of(20L), discord.creates);
        assertEquals(20, store.getPanelRef(1).channelId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"NO_INTERACTION_CHANNEL", "CHANNEL_NOT_CACHED", "MISSING_VIEW_PERMISSION"})
    void invalidLegacyTargetReportsDistinctReasonsAndAllResolutionFields(String reason) {
        unsubscribe.run();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(null)));
        Long source = reason.equals("NO_INTERACTION_CHANNEL") ? null : Long.valueOf(20);
        if (reason.equals("CHANNEL_NOT_CACHED")) discord.channels.remove(20L);
        if (reason.equals("MISSING_VIEW_PERMISSION")) discord.denied = 20;
        var errors = new ArrayList<String>();
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(MusicPanelRefreshService.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start(); logger.addAppender(logs);
        try {
            panels.playQueued(discord.guild, source, modes.resolve(discord.guild), "search-selection", errors::add);
            drain();
            assertEquals(1, errors.size());
            assertFalse(errors.getFirst().contains("NullPointerException"));
            assertFalse(errors.getFirst().contains("music.panel_target_unavailable"));
            assertTrue(discord.creates.isEmpty());
            String diagnostic = logs.list.stream().map(event -> event.getFormattedMessage())
                    .filter(text -> text.contains("event=MUSIC_PANEL_TARGET_RESOLUTION_FAILED")).findFirst().orElseThrow();
            for (String field : List.of("guildId=1", "configuredMode=MODERN", "effectiveMode=LEGACY",
                    "configuredChannelId=null", "selectionChannelId=null", "interactionChannelId=" + source,
                    "finalTargetChannelId=" + source, "selectionReason=NOT_CONFIGURED", "reason=" + reason,
                    "source=search-selection", "channelType=", "cacheHit=", "isThread=false",
                    "viewAllowed=", "sendAllowed=", "embedAllowed=")) {
                assertTrue(diagnostic.contains(field), diagnostic);
            }
        } finally {
            logger.detachAppender(logs); logs.stop();
        }
    }

    @Test
    void retainedInteractionRemainsUsableWhenGuildCacheMissesBeforeDispatch() {
        unsubscribe.run();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withPanelMode(MusicPanelMode.LEGACY)));
        var errors = new ArrayList<String>();
        panels.playQueued(discord.guild, discord.channels.get(20L), modes.resolve(discord.guild), errors::add);
        discord.channels.remove(20L);
        drain();
        assertTrue(errors.isEmpty());
        assertEquals(List.of(20L), discord.creates);
    }

    @Test
    void manualRecoveryWithoutConfiguredOrInteractionChannelFailsExplicitlyWithoutUnboxing() {
        unsubscribe.run();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(null)));
        var recovery = panels.recoverPanel(discord.guild, null, "music-panel");
        drain();
        var error = assertThrows(java.util.concurrent.CompletionException.class, recovery::join);
        assertInstanceOf(IllegalStateException.class, error.getCause());
        assertTrue(error.getCause().getMessage().contains("target channel is unavailable"));
    }

    @Test
    void manualRecoveryRetainsTheInteractionTargetAcrossDeletionAndCacheMiss() {
        unsubscribe.run();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withPanelMode(MusicPanelMode.LEGACY)));
        seed(10, 100);
        var target = discord.channel(40, ThreadChannel.class);
        var recovery = panels.recoverPanel(discord.guild, target, "music-panel");
        drain(); recovery.join();
        assertEquals(List.of(100L), discord.deletes);
        assertEquals(List.of(40L), discord.creates);
        assertEquals(40, store.getPanelRef(1).channelId);
    }

    @Test
    void clearingConfiguredChannelLogsLifecycleAndLeavesSettingsRecoverable() {
        seed(10, 100);
        assertDoesNotThrow(() -> settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(null))));
        drain();
        var recovery = panels.synchronizeSettings(discord.guild);
        drain();
        recovery.join(); // Settings without a playback target wait for the next /play.
        panels.playQueued(discord.guild, discord.channels.get(20L));
        drain();
        assertEquals(List.of(20L), discord.creates);
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(30L)));
        drain();
        panels.synchronizeSettings(discord.guild).join();
        assertEquals(30, store.getPanelRef(1).channelId);
    }

    @Test
    void consecutiveLegacyRequestsWithNullConfiguredIdCreateOnlyOnePanel() {
        unsubscribe.run();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(null)));
        seed(10, 100);
        for (int i = 0; i < 100; i++) {
            panels.playQueued(discord.guild, 20L, modes.resolve(discord.guild), "/play", error -> fail(error));
        }
        drain();
        assertEquals(List.of(20L), discord.creates);
        assertEquals(List.of(100L), discord.deletes);
    }

    @Test
    void progressDeadlineWaitsForJdaThenSendsOnlyTheLatestForegroundChange() {
        seed(10, 100);
        progressQueue = new com.norule.musicbot.discord.bot.gateway.DiscordBackgroundRestQueue(scheduler, scheduler::nanos);
        simulatedProgress = true;
        discord.connected = true;
        discord.delayEdits = true;
        panels.refreshPanelPeriodic(1);
        drain();
        scheduler.advance(1_000);
        assertEquals(List.of(10L), discord.editTimeouts);
        panels.requestRefresh(1, RefreshReason.TRACK_START);
        panels.requestRefresh(1, RefreshReason.VOLUME_CHANGED);
        scheduler.advance(12_000);
        assertEquals(1, discord.editResults.size(), "Only a terminal JDA callback releases the barrier");
        discord.editResults.getFirst().completeExceptionally(new java.util.concurrent.TimeoutException());
        assertTrue(store.isActivePanel(1, 10, 100));
        assertEquals(0, store.getLastRefreshAt(1));
        drain();
        assertEquals(List.of(10L, 15L), discord.editTimeouts);
        discord.editResults.getLast().complete(discord.messages.get(100L));
        assertTrue(store.getLastRefreshAt(1) > 0);
        assertTrue(discord.deletes.isEmpty());
        assertTrue(discord.creates.isEmpty());
    }

    @Test
    void timedOutPlayPatchKeepsTheBindingAndReportsLocalizedFailureOnce() {
        seed(10, 100);
        discord.delayEdits = true;
        var errors = new ArrayList<String>();
        panels.playQueued(discord.guild, 20L, modes.resolve(discord.guild), "/play", errors::add);
        drain();
        discord.editResults.getFirst().completeExceptionally(new java.util.concurrent.TimeoutException("RestAction has timed out"));
        drain();
        assertEquals(List.of("Discord took too long to respond"), errors);
        assertEquals(List.of(15L), discord.editTimeouts);
        assertTrue(store.isActivePanel(1, 10, 100));
        assertEquals(0, store.getLastRefreshAt(1));
    }

    @Test
    void delayedPatchFailureAfterSuccessfulPlaybackNotifiesSeparatelyOnce() {
        seed(10, 100);
        discord.delayEdits = true;
        var errors = new ArrayList<String>();
        panels.playQueued(discord.guild, 20L, modes.resolve(discord.guild), "/play", errors::add);
        drain();
        assertTrue(errors.isEmpty());
        assertEquals(1, discord.editResults.size());
        discord.editResults.getFirst().completeExceptionally(new IllegalStateException("Discord edit unavailable"));
        assertEquals(List.of("Discord edit unavailable"), errors);
        drain();
        assertEquals(1, discord.editResults.size(), "A panel failure must not add application retries");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actualSlashAndSearchCallbacksRetainInteractionSourceAcrossFallback(boolean search) {
        simulatedLoads = true;
        discord.connected = true;
        var interaction = new PlaybackInteraction(search ? "test song" : "https://youtu.be/test-track1");
        var controller = new MusicPanelController(owner, null, panels::refreshPanel, panels, modes);
        var handler = new com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackCommandHandler(
                owner, controller, new com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackText(owner::i18nService));
        interaction.startPlay(handler);
        discord.channels.remove(10L); // MODERN was valid when /play started, before load/selection finishes.
        if (search) {
            assertNotNull(interaction.menuId);
            handler.handlePlayPick(new net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent(
                    discord.jda, 2, interaction.selection()), "en");
        }
        assertEquals(1, loadCalls);
        assertNotNull(loaded);
        loaded.accept("Test track");
        drain();
        assertEquals(List.of(20L), discord.creates);
        assertEquals(20, store.getPanelRef(1).channelId);
        assertEquals(1, loadCalls, "Panel recovery must not enqueue playback again");
        assertEquals(0, interaction.panelErrors);
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "search", "deleted-direct", "deleted-search"})
    void actualThreadCallbacksUseInteractionOnCacheMissAndReportDeletionSeparately(String scenario) {
        simulatedLoads = true;
        discord.connected = true;
        boolean search = scenario.endsWith("search");
        var interaction = new PlaybackInteraction(search ? "test song" : "https://youtu.be/test-track1");
        interaction.incomingChannel = discord.channel(20, ThreadChannel.class);
        discord.channels.remove(20L); // Only the interaction has the channel; the guild cache misses.
        var controller = new MusicPanelController(owner, null, panels::refreshPanel, panels, modes);
        var handler = new com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackCommandHandler(
                owner, controller, new com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackText(owner::i18nService));
        interaction.startPlay(handler);
        discord.channels.remove(10L);
        if (search) handler.handlePlayPick(new net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent(
                discord.jda, 2, interaction.selection()), "en");
        if (scenario.startsWith("deleted")) discord.createFailure = ErrorResponseException.create(
                ErrorResponse.UNKNOWN_CHANNEL, new Response(new IOException("404"), Set.of()));
        assertEquals(1, loadCalls);
        assertDoesNotThrow(() -> loaded.accept("Test track"));
        drain();
        assertEquals(1, loadCalls, "Panel failure must not replay or reject an accepted track");
        assertEquals(List.of(20L), discord.creates);
        assertEquals(scenario.startsWith("deleted") ? 1 : 0, interaction.panelErrors);
        if (scenario.startsWith("deleted")) assertNull(store.getPanelRef(1));
        else assertEquals(20, store.getPanelRef(1).channelId);
        assertEquals(10L, settings.getMusic(1).getCommandChannelId());
        assertEquals(MusicPanelMode.MODERN, settings.getMusic(1).getPanelMode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void panelFailureCannotStopPlaybackClearQueueOrStartDuplicateTracks() throws Exception {
        var current = proxy(com.sedmelluq.discord.lavaplayer.track.AudioTrack.class, (o, m, a) -> null);
        var queued = proxy(com.sedmelluq.discord.lavaplayer.track.AudioTrack.class, (o, m, a) -> null);
        var player = proxy(com.sedmelluq.discord.lavaplayer.player.AudioPlayer.class, (o, m, a) -> switch (m.getName()) {
            case "getPlayingTrack" -> current;
            case "addListener" -> null;
            case "startTrack" -> false;
            default -> throw new AssertionError("Panel must not mutate player: " + m.getName());
        });
        var manager = new com.norule.musicbot.domain.music.GuildMusicManager(
                proxy(AudioPlayerManager.class, (o, m, a) -> player), null, null, null, null, null, null, () -> true);
        manager.getScheduler().queue(queued);
        var field = MusicPlayerService.class.getDeclaredField("musicManagers");
        field.setAccessible(true);
        ((Map<Long, com.norule.musicbot.domain.music.GuildMusicManager>) field.get(music)).put(1L, manager);
        unsubscribe.run();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(null)));
        var errors = new ArrayList<String>();
        panels.playQueued(discord.guild, (Long) null, modes.resolve(discord.guild), "/play", errors::add);
        drain();
        assertEquals(1, errors.size());
        assertSame(current, music.getCurrentTrack(discord.guild));
        assertSame(queued, music.getQueueSnapshot(discord.guild).getFirst());
        assertEquals(1, music.getQueueSnapshot(discord.guild).size());
    }

    @Test
    void confirmedChannelDeletionClearsStoredPanelAndKeepsModernPreference() {
        seed(10, 100);
        panels.channelDeleted(1, 30);
        drain();
        assertEquals(10L, settings.getMusic(1).getCommandChannelId());
        assertEquals(100, bindings.findAll().getFirst().messageId());
        discord.channels.remove(10L);
        panels.channelDeleted(1, 10);
        assertEquals(10L, settings.getMusic(1).getCommandChannelId()); // Gateway handoff is asynchronous.
        drain();
        assertTrue(bindings.findAll().isEmpty());
        assertNull(store.getPanelRef(1));
        assertNull(settings.reload(1).getMusic().getCommandChannelId());
        assertEquals(MusicPanelMode.MODERN, settings.getMusic(1).getPanelMode());
        var mode = modes.inspect(discord.guild);
        assertEquals("NOT_CONFIGURED", mode.reason());
        assertTrue(mode.deletedSettingCleared());
        assertTrue(discord.creates.isEmpty());
        assertTrue(discord.deletes.isEmpty());
    }

    @Test
    void confirmedChannelDeletionDoesNotOverwriteNewAdminSetting() {
        seed(10, 100);
        discord.channels.remove(10L);
        panels.channelDeleted(1, 10);
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(20L)));
        drain();
        assertEquals(20L, settings.reload(1).getMusic().getCommandChannelId());
        assertEquals(20, bindings.findAll().getFirst().channelId());
        assertEquals(List.of(20L), discord.creates);
        assertTrue(modes.inspect(discord.guild).modern());
    }

    @Test
    void duplicateMessageDeleteEventsRecreateOneModernPanelWithoutClearingSettings() {
        seed(10, 100);
        discord.messages.remove(100L);
        panels.clearPanel(1, 10, 100);
        panels.clearPanel(1, 10, 100);
        scheduler.advance(0);
        assertTrue(bindings.findAll().isEmpty());
        scheduler.advance(MusicPanelRefreshCoordinator.DEBOUNCE_MILLIS);
        assertEquals(10L, settings.getMusic(1).getCommandChannelId());
        assertEquals(List.of(10L), discord.creates);
        assertNotEquals(100, bindings.findAll().getFirst().messageId());
        assertTrue(modes.inspect(discord.guild).modern());
    }

    @Test
    void deletedAThenSettingsBRecoversAndPersistsModernWithoutRestart() {
        seed(10, 100);
        discord.channels.remove(10L);
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(20L)));
        assertFalse(store.isActivePanel(1, 10, 100));
        var completion = panels.synchronizeSettings(discord.guild);
        assertFalse(completion.isDone());
        drain();
        completion.join();
        assertEquals(List.of(20L), discord.creates);
        assertEquals(20, store.getPanelRef(1).channelId);
        assertEquals(20, bindings.findAll().getFirst().channelId());
        assertEquals(20L, settings.getMusic(1).getCommandChannelId());
        assertEquals(MusicPanelMode.MODERN, settings.getMusic(1).getPanelMode());
        assertTrue(discord.deletes.isEmpty());
    }

    @Test
    void deletedAAllowsManualFallbackAndThenSettingsBAdoptsTheSamePanel() {
        seed(10, 100);
        discord.channels.remove(10L);
        var recovery = panels.recoverPanel(discord.guild, discord.channels.get(20L), "music-panel");
        drain();
        recovery.join();
        long fallbackMessage = store.getPanelRef(1).messageId;
        assertEquals(20, store.getPanelRef(1).channelId);
        assertTrue(modes.resolve(discord.guild).fallback());
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(20L)));
        drain();
        panels.synchronizeSettings(discord.guild).join();
        assertEquals(fallbackMessage, store.getPanelRef(1).messageId);
        assertEquals(List.of(20L), discord.creates);
    }

    @Test
    void manualRecoveryDetectsDeletedMessageEvenWithAnUnchangedSnapshot() {
        var first = panels.recoverPanel(discord.guild, discord.channels.get(10L), "music-panel");
        drain(); first.join();
        long old = store.getPanelRef(1).messageId;
        discord.messages.remove(old);
        var second = panels.recoverPanel(discord.guild, discord.channels.get(10L), "music-panel");
        drain(); second.join();
        assertNotEquals(old, store.getPanelRef(1).messageId);
        assertEquals(List.of(10L, 10L), discord.creates);
    }

    @Test
    void existingManagedPanelIsRecoveredAndNormalUserMessagesAreNeverDeleted() {
        seed(10, 100);
        discord.messages.put(200L, discord.message(20, 200));
        discord.messages.put(201L, discord.message(20, 201, 999));
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(20L)));
        drain();
        panels.synchronizeSettings(discord.guild).join();
        assertTrue(discord.creates.isEmpty());
        assertEquals(List.of(100L), discord.deletes);
        assertTrue(store.isActivePanel(1, 20, 200));
        assertTrue(discord.messages.containsKey(201L));
    }

    @Test
    void delayedCreateFromBIsCleanedBeforeCStartsAndCannotOverwriteC() {
        seed(10, 100);
        discord.delayCreates = true;
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(20L)));
        drain();
        assertEquals(List.of(20L), discord.creates);
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(30L)));
        drain();
        assertEquals(List.of(20L), discord.creates, "The old REST flight still owns the guild barrier");
        discord.completeCreate(0);
        drain();
        assertEquals(List.of(20L, 30L), discord.creates);
        discord.completeCreate(1);
        drain();
        panels.synchronizeSettings(discord.guild).join();
        assertTrue(store.isActivePanel(1, 30, 1002));
        assertEquals(30, bindings.findAll().getFirst().channelId());
        assertFalse(discord.messages.containsKey(1001L), "Obsolete B creation must not become an orphan");
    }

    @Test
    void settingsFailureRetainsTheNewChannelAndDoesNotAutomaticallyRetry() {
        seed(10, 100);
        discord.createFailure = new IllegalStateException("Discord API unavailable");
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(20L)));
        drain();
        assertThrows(java.util.concurrent.CompletionException.class, () -> panels.synchronizeSettings(discord.guild).join());
        assertEquals(20L, settings.getMusic(1).getCommandChannelId());
        drain(); drain();
        assertEquals(List.of(20L), discord.creates);
        assertTrue(bindings.findAll().isEmpty());
    }

    @Test
    void explicitLegacySettingsChangeDoesNotCreateModernPanel() {
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withPanelMode(MusicPanelMode.LEGACY)));
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(20L)));
        drain();
        panels.synchronizeSettings(discord.guild).join();
        assertEquals(MusicPanelMode.LEGACY, settings.getMusic(1).getPanelMode());
        assertTrue(discord.creates.isEmpty());
        panels.playQueued(discord.guild, discord.channels.get(30L));
        drain();
        assertEquals(List.of(30L), discord.creates);
    }

    @Test
    void delayedFallbackPlayDoesNotDeleteARestoredModernPanel() {
        seed(10, 100);
        discord.denied = 10;
        var fallback = modes.resolve(discord.guild);
        assertTrue(fallback.fallback());
        discord.denied = 0;
        panels.playQueued(discord.guild, discord.channels.get(20L), fallback, error -> fail(error));
        drain();
        assertTrue(store.isActivePanel(1, 10, 100));
        assertTrue(discord.creates.isEmpty());
        assertTrue(discord.deletes.isEmpty());
    }

    @Test
    void latePlayFromADoesNotDeleteThePanelAlreadyCreatedInC() {
        seed(10, 100);
        var oldMode = modes.resolve(discord.guild);
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(30L)));
        drain();
        long currentMessage = store.getPanelRef(1).messageId;
        panels.playQueued(discord.guild, discord.channels.get(10L), oldMode, error -> fail(error));
        drain();
        assertTrue(store.isActivePanel(1, 30, currentMessage));
        assertEquals(List.of(30L), discord.creates);
        assertFalse(discord.deletes.contains(currentMessage));
    }

    @Test
    void oldUpdateFailureCannotRecreateAOrOverwriteB() {
        seed(10, 100);
        discord.delayEdits = true;
        panels.recoverPanel(discord.guild, discord.channels.get(10L), "music-panel");
        drain();
        assertEquals(1, discord.editResults.size());
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(20L)));
        drain();
        assertTrue(discord.creates.isEmpty());
        discord.editResults.getFirst().completeExceptionally(unknownMessage());
        drain();
        panels.synchronizeSettings(discord.guild).join();
        assertEquals(List.of(20L), discord.creates);
        assertEquals(20, store.getPanelRef(1).channelId);
        assertEquals(20, bindings.findAll().getFirst().channelId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void temporaryFallbackProtectsModernAAndRestoresItWithoutAnotherCreate(boolean voiceChat) {
        seed(10, 100);
        discord.denied = 10;
        GuildMessageChannel source = voiceChat
                ? discord.channel(20, net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel.class) : discord.channels.get(20L);
        if (voiceChat) {
            discord.channels.remove(20L);
            discord.voices.put(20L, (net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel) source);
        }
        panels.playQueued(discord.guild, source);
        drain();
        assertEquals(List.of(20L), discord.creates);
        assertTrue(discord.messages.containsKey(100L));
        assertTrue(discord.deletes.isEmpty());
        assertEquals(100, bindings.findAll().getFirst().messageId(), "Fallback must keep the durable MODERN reference");
        discord.denied = 0;
        panels.requestRefresh(1, RefreshReason.MANUAL);
        drain();
        assertTrue(store.isActivePanel(1, 10, 100));
        assertEquals(List.of(20L), discord.creates);
        assertEquals(MusicPanelMode.MODERN, settings.getMusic(1).getPanelMode());
    }

    @Test
    void tenMinutesOfLegacyProgressEditsWithoutRevalidatingConfirmedModernFailure() {
        panels.close();
        progressQueue = new com.norule.musicbot.discord.bot.gateway.DiscordBackgroundRestQueue(scheduler, scheduler::nanos);
        var gets = new java.util.concurrent.atomic.AtomicInteger();
        modes = new MusicPanelModeResolver(settings, id -> {}, (g, id) -> {
            gets.incrementAndGet();
            return CompletableFuture.failedFuture(ErrorResponseException.create(ErrorResponse.UNKNOWN_CHANNEL,
                    new Response(new IOException("404"), Set.of())));
        }, scheduler::nanos);
        panels = new MusicPanelRefreshService(owner, store, new MusicPanelRenderer(owner, store), scheduler, 8_000, modes,
                scheduler::nanos, (channel, id, snapshot, background, diagnostics) -> channel.editMessageEmbedsById(id, snapshot.embed())
                        .setComponents(snapshot.components()));
        discord.channels.remove(10L);
        simulatedProgress = true; discord.connected = true;
        panels.playQueued(discord.guild, discord.channels.get(20L));
        drain();
        assertEquals(1, gets.get());
        assertEquals(20, store.getPanelRef(1).channelId);
        int initialEdits = discord.editResults.size();
        for (int second = 10; second <= 600; second += 10) {
            progressPosition = second * 1_000L;
            // Drive the same periodic reason with a virtual clock; no real ten-minute wait.
            panels.requestRefresh(1, RefreshReason.PERIODIC_REFRESH);
            store.markRefreshed(1, store.getPanelRef(1), 0);
            scheduler.advance(10_000);
        }
        assertEquals(1, gets.get(), "60 progress cycles must add no modern-channel GETs");
        assertTrue(discord.editResults.size() > initialEdits, "The live LEGACY panel must continue receiving progress edits");
        assertSame(searchTrack, music.getCurrentTrack(discord.guild));
        assertEquals(10L, settings.getMusic(1).getCommandChannelId());
        assertEquals(MusicPanelMode.MODERN, settings.getMusic(1).getPanelMode());
        discord.channels.put(10L, discord.channel(10));
        panels.requestRefresh(1, RefreshReason.PERIODIC_REFRESH);
        drain();
        assertTrue(modes.inspect(discord.guild).modern());
        assertEquals(10, store.getPanelRef(1).channelId);
    }

    @Test
    void restartDuringFallbackKeepsModernBinding() {
        seed(10, 100);
        discord.denied = 10;
        panels.playQueued(discord.guild, discord.channels.get(20L));
        drain();
        var restarted = new MusicPanelStateStore();
        restarted.initializePersistence(new MusicPanelBindingService(bindings));
        assertEquals(100, restarted.getPanelRef(1).messageId);
        assertEquals(10, restarted.getPanelRef(1).channelId);
        assertEquals(20, store.getPanelRef(1).channelId);
    }

    @Test
    void periodicRefreshRestoresModernAfterFallbackWithoutAnOriginalPanel() {
        discord.channels.remove(10L);
        panels.playQueued(discord.guild, discord.channels.get(20L));
        drain();
        long fallback = store.getPanelRef(1).messageId;
        discord.channels.put(10L, discord.channel(10));
        panels.requestRefresh(1, RefreshReason.PERIODIC_REFRESH);
        drain();
        assertEquals(List.of(20L, 10L), discord.creates);
        assertEquals(List.of(fallback), discord.deletes);
        assertEquals(10, store.getPanelRef(1).channelId);
        assertEquals(10, bindings.findAll().getFirst().channelId());
    }

    @Test
    void deletedRetainedModernMessageIsSafelyRecreatedOnRestoration() {
        seed(10, 100);
        discord.denied = 10;
        panels.playQueued(discord.guild, discord.channels.get(20L));
        drain();
        discord.messages.remove(100L);
        discord.denied = 0;
        panels.refreshPanel(1);
        drain();
        assertEquals(List.of(20L, 10L), discord.creates);
        assertTrue(store.isActivePanel(1, 10, store.getPanelRef(1).messageId));
        assertEquals(store.getPanelRef(1).messageId, bindings.findAll().getFirst().messageId());
    }

    @Test
    void invalidSettingsWaitForPlaybackWithoutDeletingOrCreating() {
        seed(10, 100);
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(null)));
        drain();
        panels.synchronizeSettings(discord.guild).join();
        assertTrue(discord.creates.isEmpty());
        assertTrue(discord.deletes.isEmpty());
        assertEquals(100, bindings.findAll().getFirst().messageId());
    }

    @Test
    void createPersistenceFailureRemovesOnlyTheJustCreatedMessage() throws Exception {
        new SqliteDatabase(directory.resolve("bindings.db")).initializeSchema("DROP TABLE music_panels");
        var errors = new ArrayList<String>();
        panels.playQueued(discord.guild, discord.channels.get(20L), modes.resolve(discord.guild), errors::add);
        drain();
        assertEquals(List.of(10L), discord.creates);
        assertEquals(List.of(discord.createdMessages.getFirst().getIdLong()), discord.deletes);
        assertNull(store.getPanelRef(1));
        assertEquals(1, errors.size());
    }

    @Test
    void failedCreateDoesNotBlockTheNextPlay() {
        discord.createFailure = new IllegalStateException("send failed");
        var errors = new ArrayList<String>();
        panels.playQueued(discord.guild, discord.channels.get(20L), modes.resolve(discord.guild), errors::add);
        drain();
        assertNull(store.getPanelRef(1));
        discord.createFailure = null;
        panels.playQueued(discord.guild, discord.channels.get(20L), modes.resolve(discord.guild), errors::add);
        drain();
        assertEquals(1, errors.size());
        assertNotNull(store.getPanelRef(1));
    }

    @Test
    void coalescedPlayFailureNotifiesEveryAcceptedRequestAndUsesLatestTarget() {
        unsubscribe.run();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withPanelMode(MusicPanelMode.LEGACY)));
        discord.createFailure = new IllegalStateException("send failed");
        var first = new ArrayList<String>();
        var second = new ArrayList<String>();
        panels.playQueued(discord.guild, discord.channels.get(10L), modes.resolve(discord.guild), first::add);
        panels.playQueued(discord.guild, discord.channels.get(20L), modes.resolve(discord.guild), second::add);
        drain();
        assertEquals(List.of(20L), discord.creates);
        assertEquals(1, first.size());
        assertEquals(1, second.size());
    }

    @Test
    void failedDeleteRetainsOldStateAndDoesNotCreate() {
        seed(10, 100);
        unsubscribe.run();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withPanelMode(MusicPanelMode.LEGACY)));
        discord.deleteFailure = new IllegalStateException("delete failed");
        var errors = new ArrayList<String>();
        panels.playQueued(discord.guild, discord.channels.get(20L), modes.resolve(discord.guild), errors::add);
        drain();
        assertEquals(1, errors.size());
        assertEquals(100, store.getPanelRef(1).messageId);
        assertTrue(discord.creates.isEmpty());
        assertTrue(discord.messages.containsKey(100L));
    }

    @Test
    void staleDeleteVerificationCannotDeleteAfterSettingsChange() {
        seed(10, 100);
        discord.delayRetrieves = true;
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(20L)));
        drain();
        assertEquals(1, discord.retrieveResults.size());
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(30L)));
        discord.delayRetrieves = false;
        discord.retrieveResults.getFirst().complete(discord.messages.get(100L));
        assertTrue(discord.deletes.isEmpty());
        drain();
        assertEquals(List.of(100L), discord.deletes);
        assertEquals(List.of(30L), discord.creates);
        assertEquals(30, store.getPanelRef(1).channelId);
    }

    @Test
    void channelBecomingUnavailableDuringCreateCleansStaleMessage() {
        discord.delayCreates = true;
        panels.playQueued(discord.guild, discord.channels.get(20L));
        drain();
        discord.channels.remove(10L);
        discord.completeCreate(0);
        drain();
        assertNull(store.getPanelRef(1));
        assertEquals(List.of(discord.createdMessages.getFirst().getIdLong()), discord.deletes);
        assertEquals(10L, settings.getMusic(1).getCommandChannelId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"news", "thread", "voice"})
    void modernMessagePanelsCanCreateEditRecoverPersistAndDelete(String type) {
        var channel = switch (type) {
            case "thread" -> discord.channel(40, ThreadChannel.class);
            case "voice" -> discord.channel(40, net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel.class);
            default -> discord.channel(40, net.dv8tion.jda.api.entities.channel.concrete.NewsChannel.class);
        };
        if (channel instanceof ThreadChannel thread) discord.threads.put(40L, thread);
        else if (channel instanceof net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel voice) discord.voices.put(40L, voice);
        else discord.news.put(40L, (net.dv8tion.jda.api.entities.channel.concrete.NewsChannel) channel);
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(40L)));
        drain();
        panels.synchronizeSettings(discord.guild).join();
        long messageId = store.getPanelRef(1).messageId;
        assertTrue(modes.resolve(discord.guild).modern());
        panels.playQueued(discord.guild, discord.channels.get(20L));
        drain();
        assertEquals(List.of(40L), discord.creates, "MODERN play updates the original panel");
        var recovery = panels.recoverPanel(discord.guild, channel, "music-panel");
        drain(); recovery.join();
        assertEquals(messageId, store.getPanelRef(1).messageId);
        var restarted = new MusicPanelStateStore();
        restarted.initializePersistence(new MusicPanelBindingService(bindings));
        assertTrue(restarted.isActivePanel(1, 40, messageId));
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(30L)));
        drain();
        assertEquals(List.of(messageId), discord.deletes);
        assertEquals(30, store.getPanelRef(1).channelId);
    }

    @Test
    void prefixRepeatInThreadDoesNotCastTheReplyChannelToTextChannel() {
        var thread = discord.channel(40, ThreadChannel.class);
        var replies = new java.util.concurrent.atomic.AtomicInteger();
        var channel = proxy(net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion.class, (o, m, a) -> switch (m.getName()) {
            case "getIdLong" -> 40L;
            case "getType" -> net.dv8tion.jda.api.entities.channel.ChannelType.GUILD_PUBLIC_THREAD;
            case "asGuildMessageChannel" -> thread;
            case "sendMessage" -> discord.action(m.getReturnType(), () -> {
                replies.incrementAndGet();
                return CompletableFuture.completedFuture(discord.message(40, 200));
            });
            default -> throw new UnsupportedOperationException(m.getName());
        });
        var message = proxy(Message.class, (o, m, a) -> switch (m.getName()) {
            case "getIdLong" -> 200L;
            case "getChannel" -> channel;
            case "getGuild" -> discord.guild;
            default -> throw new UnsupportedOperationException(m.getName());
        });
        var controller = new MusicPanelController(owner, null, panels::refreshPanel, panels, modes);
        var handler = new com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackCommandHandler(
                owner, controller, new com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackText(owner::i18nService));
        handler.handleTextCommand(new net.dv8tion.jda.api.events.message.MessageReceivedEvent(discord.jda, 1, message),
                discord.guild, "repeat", "ALL", "en");
        assertEquals(1, replies.get());
        assertEquals("ALL", music.getRepeatMode(discord.guild));
    }

    @Test
    void restartWithAStalePersistedBindingUsesTheCurrentConfiguredChannel() {
        seed(10, 100);
        unsubscribe.run();
        panels.close();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(20L)));
        discord.channels.remove(10L);
        var restarted = new MusicPanelStateStore();
        restarted.initializePersistence(new MusicPanelBindingService(bindings));
        panels = new MusicPanelRefreshService(owner, restarted, new MusicPanelRenderer(owner, restarted), scheduler,
                30_000, modes, scheduler::nanos,
                (channel, id, snapshot, background, diagnostics) -> channel.editMessageEmbedsById(id, snapshot.embed())
                        .setComponents(snapshot.components()));
        var recovery = panels.recoverPanel(discord.guild, discord.channels.get(20L), "music-panel");
        drain(); recovery.join();
        assertEquals(20, restarted.getPanelRef(1).channelId);
        assertEquals(20, bindings.findAll().getFirst().channelId());
        assertEquals(List.of(20L), discord.creates);
    }

    @Test
    void aRateLimitedCreateFailsWithoutApplicationRetriesOrSuccessFeedback() {
        discord.createFailure = new net.dv8tion.jda.api.exceptions.RateLimitedException("/channels/20/messages", 2_000);
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(20L)));
        drain();
        assertThrows(java.util.concurrent.CompletionException.class, () -> panels.synchronizeSettings(discord.guild).join());
        drain(); drain();
        assertEquals(List.of(20L), discord.creates);
        assertNull(store.getPanelRef(1));
        assertEquals(20L, settings.getMusic(1).getCommandChannelId());
    }

    @Test
    void aSettingsResponseForBMustNotReportSuccessForC() {
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(20L)));
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(30L)));
        assertThrows(java.util.concurrent.CompletionException.class,
                () -> panels.synchronizeSettings(discord.guild, 20L).join());
        drain();
        panels.synchronizeSettings(discord.guild, 30L).join();
        assertEquals(List.of(30L), discord.creates);
    }

    @Test
    void manualRecoveryRequiresHistoryOnlyWhenItMustVerifyAnExistingPanel() {
        discord.deniedPermission = Permission.MESSAGE_HISTORY;
        var initial = panels.recoverPanel(discord.guild, discord.channels.get(10L), "music-panel");
        drain();
        initial.join();
        var previous = store.getPanelRef(1);
        assertNotNull(previous);
        var existing = panels.recoverPanel(discord.guild, discord.channels.get(10L), "music-panel");
        drain();
        var failure = assertThrows(java.util.concurrent.CompletionException.class, existing::join);
        assertTrue(failure.getCause().getMessage().contains("Read Message History"));
        assertSame(previous, store.getPanelRef(1));
        assertEquals(List.of(10L), discord.creates);
    }

    @Test
    void missingPermissionFailsManualRecoveryWithoutAnyCreateRequest() {
        discord.denied = 10L;
        var result = panels.recoverPanel(discord.guild, discord.channels.get(20L), "music-panel");
        // Invalid MODERN falls back to the actual command channel; denying that channel fails explicitly.
        discord.denied = 20L;
        discord.channels.remove(10L);
        drain();
        assertThrows(java.util.concurrent.CompletionException.class, result::join);
        assertTrue(discord.creates.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"text", "voice", "voice-search", "modern", "fallback", "denied", "deleted"})
    void slashPlaySupportsVoiceChatThroughoutTheActualCallback(String scenario) {
        simulatedLoads = true;
        discord.connected = true;
        unsubscribe.run();
        boolean modern = scenario.equals("modern");
        if (!modern) settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(null)));
        var interaction = new PlaybackInteraction(scenario.equals("voice-search") ? "test song" : "https://youtu.be/test-track1");
        if (!scenario.equals("text")) {
            var voice = discord.channel(40, net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel.class);
            discord.voices.put(40L, voice);
            interaction.incomingChannel = voice;
        }
        if (scenario.equals("fallback")) settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(99L)));
        if (scenario.equals("denied")) discord.denied = 40;
        var controller = new MusicPanelController(owner, null, panels::refreshPanel, panels, modes);
        var handler = new com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackCommandHandler(
                owner, controller, new com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackText(owner::i18nService));
        interaction.startPlay(handler);
        if (scenario.equals("denied")) {
            assertEquals(0, loadCalls);
            assertTrue(discord.creates.isEmpty());
            return;
        }
        if (scenario.equals("voice-search")) handler.handlePlayPick(
                new net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent(discord.jda, 2, interaction.selection()), "en");
        if (scenario.equals("deleted")) {
            discord.voices.clear();
            discord.createFailure = ErrorResponseException.create(ErrorResponse.UNKNOWN_CHANNEL, new Response(new IOException("404"), Set.of()));
        }
        assertEquals(1, loadCalls);
        loaded.accept("Test track");
        int noticesBeforeCompletion = interaction.panelErrors;
        drain();
        assertEquals(List.of(modern ? 10L : scenario.equals("text") ? 20L : 40L), discord.creates);
        assertEquals(scenario.equals("deleted") ? 1 : 0, interaction.panelErrors - noticesBeforeCompletion);
        if (scenario.equals("deleted")) assertNull(store.getPanelRef(1));
        else assertEquals(discord.creates.getFirst().longValue(), store.getPanelRef(1).channelId);
        if (modern) assertEquals(10L, settings.getMusic(1).getCommandChannelId());
        if (scenario.equals("fallback")) assertEquals(99L, settings.getMusic(1).getCommandChannelId());
    }

    @Test
    void voicePanelMovesAcrossChannelsRecreatesRecoversAndCoalescesRequests() {
        unsubscribe.run();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(null).withPanelMode(MusicPanelMode.LEGACY)));
        var voice = discord.channel(40, net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel.class);
        discord.voices.put(40L, voice);
        seed(20, 100);
        discord.messages.put(101L, discord.message(20, 101, 42));
        for (int i = 0; i < 20; i++) panels.playQueuedInChannel(discord.guild, voice, modes.resolve(discord.guild), "/play", error -> fail(error));
        drain();
        assertEquals(List.of(40L), discord.creates);
        assertEquals(List.of(100L), discord.deletes);
        long first = store.getPanelRef(1).messageId;
        panels.playQueued(discord.guild, voice);
        drain();
        assertTrue(discord.deletes.contains(first));
        long second = store.getPanelRef(1).messageId;
        var restarted = new MusicPanelStateStore();
        restarted.initializePersistence(new MusicPanelBindingService(bindings));
        panels.close();
        panels = new MusicPanelRefreshService(owner, restarted, new MusicPanelRenderer(owner, restarted), scheduler, 30_000, modes, scheduler::nanos,
                (channel, id, snapshot, background, diagnostics) -> channel.editMessageEmbedsById(id, snapshot.embed())
                        .setComponents(snapshot.components()));
        var recovery = panels.recoverPanel(discord.guild, null, "restart");
        // LEGACY recovery needs its source; the persisted binding is resolved by ID during refresh.
        drain();
        assertThrows(java.util.concurrent.CompletionException.class, recovery::join);
        recovery = panels.recoverPanel(discord.guild, voice, "restart");
        drain(); recovery.join();
        assertEquals(second, restarted.getPanelRef(1).messageId);
        panels.refreshPanel(1); drain();
        discord.messages.remove(second);
        recovery = panels.recoverPanel(discord.guild, voice, "deleted");
        drain(); recovery.join();
        long third = restarted.getPanelRef(1).messageId;
        assertNotEquals(second, third);
        panels.playQueued(discord.guild, discord.channels.get(20L));
        drain();
        assertEquals(20, restarted.getPanelRef(1).channelId);
        assertTrue(discord.deletes.contains(third));
        assertTrue(discord.messages.containsKey(101L), "User messages must survive panel moves");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void voicePanelButtonAcknowledgesAndRefreshesTheActiveManagedMessage(boolean ackSucceeds) {
        discord.connected = true;
        unsubscribe.run();
        settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(null).withPanelMode(MusicPanelMode.LEGACY)));
        var voice = discord.channel(40, net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel.class);
        discord.voices.put(40L, voice);
        seed(40, 100);
        var interaction = new PlaybackInteraction("");
        interaction.delayAcks = true;
        int[] acknowledgements = {0};
        var channel = (net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion.class,
                        net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel.class},
                (o, m, a) -> switch (m.getName()) {
                    case "getIdLong" -> 40L;
                    case "getType" -> net.dv8tion.jda.api.entities.channel.ChannelType.VOICE;
                    default -> null;
                });
        var button = proxy(net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction.class, (o, m, a) -> switch (m.getName()) {
            case "getIdLong" -> interaction.selectionId;
            case "isAcknowledged" -> false;
            case "getGuild" -> discord.guild;
            case "getChannel" -> channel;
            case "getComponentId" -> MusicCommandService.PANEL_REFRESH;
            case "getMessageIdLong" -> 100L;
            case "getMember" -> interaction.member;
            case "getUser" -> interaction.user;
            case "deferEdit" -> { acknowledgements[0]++; yield interaction.action(m.getReturnType(), interaction.hook); }
            default -> throw new AssertionError(m.getName());
        });
        var controller = new MusicPanelController(owner, null, panels::refreshPanel, panels, modes);
        assertTrue(controller.handlePanelButtonInteraction(
                new net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent(discord.jda, 1, button), "en"));
        assertEquals(0, discord.editResults.size(), "Panel work must wait for ACK confirmation");
        if (ackSucceeds) interaction.ackCompleted.accept(interaction.hook);
        else interaction.ackFailed.accept(new IllegalStateException("simulated ACK timeout"));
        drain();
        assertEquals(1, acknowledgements[0]);
        assertEquals(ackSucceeds ? 1 : 0, discord.editResults.size());
        assertTrue(discord.creates.isEmpty());
        assertTrue(discord.deletes.isEmpty());
    }

    enum SettingsSaveOutcome { SAVED, ACK_FAILED, PERMISSION_REVOKED, SETTINGS_CHANGED }

    @ParameterizedTest
    @EnumSource(SettingsSaveOutcome.class)
    void musicSettingsCheckAckPermissionAndVersionBeforeSaving(SettingsSaveOutcome outcome) {
        var interaction = new PlaybackInteraction("");
        interaction.openSettings();
        String panelId = interaction.menuId.split(":", 4)[2];
        interaction.chooseSetting("MUSIC");
        interaction.clickSetting("open:PANEL_MODE");
        int edits = interaction.hookEdits;
        interaction.delayAcks = true;
        interaction.chooseSetting("LEGACY");
        assertEquals(MusicPanelMode.MODERN, settings.getMusic(1).getPanelMode());
        assertEquals(edits, interaction.hookEdits);
        switch (outcome) {
            case ACK_FAILED -> interaction.ackFailed.accept(new IllegalStateException("simulated ACK failure"));
            case PERMISSION_REVOKED -> {
                interaction.ackCompleted.accept(interaction.hook);
                interaction.manager = false;
            }
            case SETTINGS_CHANGED -> {
                settings.updateSettings(1, current -> current.withWelcome(current.getWelcome().withEnabled(true)));
                interaction.ackCompleted.accept(interaction.hook);
            }
            case SAVED -> interaction.ackCompleted.accept(interaction.hook);
        }
        drain();
        assertEquals(outcome == SettingsSaveOutcome.SAVED ? MusicPanelMode.LEGACY : MusicPanelMode.MODERN,
                settings.getMusic(1).getPanelMode());
        assertEquals(panelId, interaction.menuId.split(":", 4)[2]);
        if (outcome == SettingsSaveOutcome.SAVED || outcome == SettingsSaveOutcome.SETTINGS_CHANGED) {
            assertEquals(edits + 1, interaction.hookEdits);
            assertTrue(interaction.rows.getFirst().getComponents().getFirst().asStringSelectMenu().getOptions().stream()
                    .anyMatch(option -> option.isDefault() && "MUSIC".equals(option.getValue())));
        } else {
            assertEquals(edits, interaction.hookEdits);
        }
        if (outcome == SettingsSaveOutcome.SETTINGS_CHANGED) {
            assertTrue(settings.getWelcome(1).isEnabled());
            assertEquals(owner.i18nService().t("en", "settings.panel.changed"), interaction.settingsEmbed.getDescription());
        }
        if (outcome == SettingsSaveOutcome.PERMISSION_REVOKED) {
            assertEquals(1, interaction.panelErrors);
            assertTrue(interaction.settingsFeedback.contains("Manage Server"));
        } else {
            assertEquals(0, interaction.panelErrors);
        }
        assertTrue(discord.creates.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void settingsPanelIncludesInteractionReferenceOnRenderOrDeliveryFailure(boolean failBeforeDelivery) {
        var interaction = new PlaybackInteraction("");
        interaction.settingsEditFailure = new IllegalStateException("simulated settings panel failure");
        interaction.failSettingsEditBeforeDelivery = failBeforeDelivery;
        interaction.openSettings();

        assertEquals(owner.i18nService().t("en", "settings.panel.failed", Map.of("id", Long.toString(interaction.slashId))),
                interaction.settingsFeedback);
        assertEquals(1, interaction.panelErrors);
    }

    @Test
    void settingsResetRequiresConfirmationOnTheOriginalPanel() {
        var interaction = new PlaybackInteraction("");
        settings.updateSettings(1, current -> current.withMusic(current.getMusic().withPanelMode(MusicPanelMode.LEGACY)));
        interaction.openSettings();
        String panelId = interaction.menuId.split(":", 4)[2];

        interaction.clickSetting("open:RESET");
        interaction.chooseSetting("music");
        interaction.clickSetting("cancel");
        assertEquals(MusicPanelMode.LEGACY, settings.getMusic(1).getPanelMode());
        interaction.clickSetting("open:RESET");
        interaction.chooseSetting("music");
        assertEquals(MusicPanelMode.LEGACY, settings.getMusic(1).getPanelMode());
        interaction.clickSetting("confirm");
        assertEquals(owner.runtimeConfigSnapshot().getDefaultMusic().getPanelMode(), settings.getMusic(1).getPanelMode());
        assertEquals(panelId, interaction.menuId.split(":", 4)[2]);
    }

    @Test
    void settingsLanguageSynchronizesWithTheDashboardApiAndSurvivesReload() throws IOException {
        var interaction = new PlaybackInteraction("");
        discord.dashboardMember = interaction.member;
        var web = new WebControlServer(discord.jda, music, settings, owner.moderationService(), null, owner.shortUrlService(),
                () -> new WebSettings(false, 60000, "https://example.com", 60, "", "", ""),
                null, directory::toString, owner.i18nService());
        try {
            web.sessionManager().sessions().put("test-session", new WebSessionManager.WebSession(
                    "42", "manager", "", "", "csrf", System.currentTimeMillis() + 60_000));
            var api = new GuildSettingsWebService(web);
            assertEquals("en", dashboardSettings(api, "GET", "/general", null).getString("language"));
            interaction.openSettings();
            String panelId = interaction.menuId.split(":", 4)[2];
            interaction.chooseSetting("LANGUAGES");
            interaction.clickSetting("open:LANGUAGE");
            interaction.chooseSetting("zh-TW");
            assertEquals("zh-TW", dashboardSettings(api, "GET", "/general", null).getString("language"));
            assertEquals(owner.i18nService().t("zh-TW", "settings.panel.title") + " · "
                    + owner.i18nService().t("zh-TW", "settings.info_language"), interaction.settingsEmbed.getTitle());

            assertEquals("zh-CN", dashboardSettings(api, "POST", "", "{\"language\":\"zh-CN\"}").getString("language"));
            assertEquals("zh-CN", settings.reload(1).getLanguage());
            interaction.clickSetting("refresh");
            assertEquals(panelId, interaction.menuId.split(":", 4)[2]);
            assertEquals(owner.i18nService().t("zh-CN", "settings.panel.title") + " · "
                    + owner.i18nService().t("zh-CN", "settings.info_language"), interaction.settingsEmbed.getTitle());
        } finally {
            web.shutdown();
        }
    }

    private static DataObject dashboardSettings(GuildSettingsWebService api, String method, String path, String body) throws IOException {
        var exchange = new TestHttpExchange(method, "/api/guild/1/settings" + path,
                body == null ? null : body.getBytes(StandardCharsets.UTF_8))
                .header("Cookie", "norule_session=test-session").header("X-CSRF-Token", "csrf");
        api.handleApiGuildRoute(exchange);
        assertEquals(200, exchange.responseCode(), exchange.responseBodyUtf8());
        return DataObject.fromJson(exchange.responseBodyUtf8());
    }

    @ParameterizedTest
    @ValueSource(strings = {"INFO", "DEBUG"})
    void successDiagnosticsRespectLevelAndFailuresRemainVisible(String level) {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
                "com.norule.musicbot.discord.bot.gateway.panel");
        var previousLevel = logger.getLevel();
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start(); logger.addAppender(logs);
        logger.setLevel(ch.qos.logback.classic.Level.toLevel(level));
        try {
            unsubscribe.run();
            settings.updateSettings(1, s -> s.withMusic(s.getMusic().withCommandChannelId(null).withPanelMode(MusicPanelMode.LEGACY)));
            var voice = discord.channel(40, net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel.class);
            discord.voices.put(40L, voice);
            seed(20, 100);
            panels.playQueuedInChannel(discord.guild, voice, modes.resolve(discord.guild), "/play", error -> fail(error));
            drain();
            var resolved = logs.list.stream().filter(e -> e.getFormattedMessage().contains("event=MUSIC_PANEL_TARGET_RESOLVED ")).toList();
            if (level.equals("DEBUG")) {
                assertEquals(1, resolved.size(), "One initial resolution per queued request");
                assertEquals(ch.qos.logback.classic.Level.DEBUG, resolved.getFirst().getLevel());
                String diagnostic = resolved.getFirst().getFormattedMessage();
                for (String field : List.of("channelType=VOICE", "cacheHit=true", "reason=AVAILABLE", "source=/play", "requestId=", "sendAllowed=true"))
                    assertTrue(diagnostic.contains(field), diagnostic);
                String requestId = diagnostic.substring(diagnostic.indexOf("requestId="));
                assertTrue(logs.list.stream().anyMatch(e -> e.getFormattedMessage().contains("event=MUSIC_PANEL_TARGET_REVALIDATED ")
                        && e.getFormattedMessage().contains(requestId)), "Deletion must still be followed by target revalidation");
            } else {
                assertTrue(resolved.isEmpty());
                assertFalse(logs.list.stream().anyMatch(e -> e.getFormattedMessage().contains("MUSIC_PANEL_LEGACY_RECREATED")));
            }
            var recovery = panels.recoverPanel(discord.guild, voice, "test");
            drain(); recovery.join();
            assertEquals(level.equals("DEBUG"), logs.list.stream().anyMatch(e -> e.getFormattedMessage().contains("MUSIC_PANEL_RECOVERY_SUCCEEDED")));
            discord.denied = 40;
            assertThrows(IllegalStateException.class, () -> panels.validatePlayTarget(discord.guild, voice, "/play"));
            assertTrue(logs.list.stream().anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                    && e.getFormattedMessage().contains("MUSIC_PANEL_TARGET_RESOLUTION_FAILED")
                    && e.getFormattedMessage().contains("channelType=VOICE") && e.getFormattedMessage().contains("MISSING_VIEW_PERMISSION")));
            recovery = panels.recoverPanel(discord.guild, voice, "test-failure");
            drain();
            assertThrows(java.util.concurrent.CompletionException.class, recovery::join);
            assertTrue(logs.list.stream().anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                    && e.getFormattedMessage().contains("MUSIC_PANEL_RECOVERY_FAILED")));
            discord.denied = 0;
            discord.createFailure = new IllegalStateException("Simulated unexpected create failure");
            panels.playQueuedInChannel(discord.guild, voice, modes.resolve(discord.guild), "/play", ignored -> {});
            drain();
            assertTrue(logs.list.stream().anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR
                    && e.getThrowableProxy() != null), "Unexpected exceptions must remain visible");
        } finally {
            logger.setLevel(previousLevel);
            logger.detachAppender(logs); logs.stop();
        }
    }

    final class Discord {
        final Map<Long, TextChannel> channels = new HashMap<>();
        final Map<Long, net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel> voices = new HashMap<>();
        final Map<Long, ThreadChannel> threads = new HashMap<>();
        final Map<Long, net.dv8tion.jda.api.entities.channel.concrete.NewsChannel> news = new HashMap<>();
        boolean threadWritable = true;
        final List<Permission> checkedPermissions = new ArrayList<>();
        final Map<Long, Message> messages = new LinkedHashMap<>();
        final List<Long> creates = new ArrayList<>();
        final List<Long> deletes = new ArrayList<>();
        final List<CompletableFuture<Message>> createResults = new ArrayList<>();
        final List<Message> createdMessages = new ArrayList<>();
        final List<CompletableFuture<Message>> editResults = new ArrayList<>();
        final List<Long> editTimeouts = new ArrayList<>();
        boolean delayCreates;
        boolean delayEdits;
        boolean connected;
        Throwable createFailure;
        Throwable deleteFailure;
        boolean delayRetrieves;
        final List<CompletableFuture<Message>> retrieveResults = new ArrayList<>();
        long denied;
        Permission deniedPermission;
        long nextId = 1000;
        final SelfMember self = proxy(SelfMember.class, (o, m, a) -> switch (m.getName()) {
            case "getIdLong" -> 500L;
            case "hasPermission" -> {
                if (a[1] instanceof Permission[] permissions) checkedPermissions.addAll(List.of(permissions));
                yield (!(a[0] instanceof GuildMessageChannel text) || text.getIdLong() != denied)
                        && java.util.Arrays.stream((Permission[]) a[1]).noneMatch(permission -> permission == deniedPermission);
            }
            case "hasAccess" -> true;
            default -> null;
        });
        final net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion voice = proxy(
                net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion.class, (o, m, a) ->
                        m.getName().equals("getIdLong") ? 900L : null);
        final AudioManager audio = proxy(AudioManager.class, (o, m, a) ->
                m.getName().equals("getConnectedChannel") && connected ? voice : null);
        Member dashboardMember;
        final Guild guild = proxy(Guild.class, (o, m, a) -> switch (m.getName()) {
            case "getIdLong" -> 1L;
            case "getMemberById" -> dashboardMember;
            case "getSelfMember" -> self;
            case "getTextChannelById" -> channels.get(((Number) a[0]).longValue());
            case "getVoiceChannelById" -> voices.get(((Number) a[0]).longValue());
            case "getThreadChannelById" -> threads.get(((Number) a[0]).longValue());
            case "getNewsChannelById" -> news.get(((Number) a[0]).longValue());
            case "isDetached" -> false;
            case "getAudioManager" -> audio;
            case "getName" -> "Test guild";
            default -> null;
        });
        final JDA jda = proxy(JDA.class, (o, m, a) -> switch (m.getName()) {
            case "getGuildById" -> guild;
            case "getStatus" -> JDA.Status.CONNECTED;
            default -> null;
        });

        Discord() { for (long id : List.of(10L, 20L, 30L)) channels.put(id, channel(id)); }

        TextChannel channel(long id) {
            return channel(id, TextChannel.class);
        }

        <T extends GuildMessageChannel> T channel(long id, Class<T> type) {
            return proxy(type, (o, m, a) -> switch (m.getName()) {
                case "getIdLong" -> id;
                case "getType" -> type == ThreadChannel.class ? net.dv8tion.jda.api.entities.channel.ChannelType.GUILD_PUBLIC_THREAD
                        : type == net.dv8tion.jda.api.entities.channel.concrete.NewsChannel.class ? net.dv8tion.jda.api.entities.channel.ChannelType.NEWS
                        : type == net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel.class ? net.dv8tion.jda.api.entities.channel.ChannelType.VOICE
                        : net.dv8tion.jda.api.entities.channel.ChannelType.TEXT;
                case "isLocked", "isArchived" -> false;
                case "canTalk" -> type != ThreadChannel.class || threadWritable;
                case "getId" -> Long.toString(id);
                case "getGuild" -> guild;
                case "getAsMention" -> "<#" + id + ">";
                case "getHistory" -> new net.dv8tion.jda.api.entities.MessageHistory((GuildMessageChannel) o) {
                    @Override @SuppressWarnings("unchecked")
                    public net.dv8tion.jda.api.requests.RestAction<List<Message>> retrievePast(int count) {
                        return (net.dv8tion.jda.api.requests.RestAction<List<Message>>) action(
                                net.dv8tion.jda.api.requests.RestAction.class,
                                () -> CompletableFuture.completedFuture(messages.values().stream()
                                        .filter(message -> message.getChannelIdLong() == id).toList()));
                    }
                };
                case "retrieveMessageById" -> action(m.getReturnType(), () -> {
                    if (delayRetrieves) {
                        var result = new CompletableFuture<Message>();
                        retrieveResults.add(result);
                        return result;
                    }
                    var message = messages.get(((Number) a[0]).longValue());
                    return message == null ? CompletableFuture.failedFuture(unknownMessage()) : CompletableFuture.completedFuture(message);
                });
                case "sendMessageEmbeds" -> action(m.getReturnType(), () -> {
                    creates.add(id);
                    Message message = message(id, ++nextId);
                    createdMessages.add(message);
                    var result = new CompletableFuture<Message>();
                    createResults.add(result);
                    if (createFailure != null) result.completeExceptionally(createFailure);
                    else if (!delayCreates) { messages.put(nextId, message); result.complete(message); }
                    return result;
                });
                case "editMessageEmbedsById" -> action(m.getReturnType(), () -> {
                    var result = new CompletableFuture<Message>();
                    editResults.add(result);
                    if (!delayEdits) result.complete(messages.get(((Number) a[0]).longValue()));
                    return result;
                });
                default -> throw new UnsupportedOperationException(m.getName());
            });
        }

        void completeCreate(int index) {
            var message = createdMessages.get(index);
            messages.put(message.getIdLong(), message);
            createResults.get(index).complete(message);
        }

        Message message(long channel, long id) { return message(channel, id, 500); }
        Message message(long channel, long id, long author) {
            User user = proxy(User.class, (o, m, a) -> author);
            return proxy(Message.class, (o, m, a) -> switch (m.getName()) {
                case "getIdLong" -> id;
                case "getChannelIdLong" -> channel;
                case "getAuthor" -> user;
                case "getEmbeds", "getComponents" -> List.of();
                case "getContentRaw" -> "";
                case "getComponentTree" -> MessageComponentTree.of(List.of(ActionRow.of(Button.primary("panel:playpause", "Play"))));
                case "delete" -> action(m.getReturnType(), () -> {
                    if (deleteFailure != null) return CompletableFuture.failedFuture(deleteFailure);
                    deletes.add(id); messages.remove(id); return CompletableFuture.completedFuture(null);
                });
                default -> throw new UnsupportedOperationException(m.getName());
            });
        }

        @SuppressWarnings("unchecked")
        Object action(Class<?> type, java.util.function.Supplier<CompletableFuture<?>> work) {
            return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (o, m, a) -> switch (m.getName()) {
                case "setComponents" -> o;
                case "timeout" -> {
                    editTimeouts.add(((java.util.concurrent.TimeUnit) a[1]).toSeconds((long) a[0]));
                    yield o;
                }
                case "submit" -> work.get();
                case "queue" -> {
                    work.get().whenComplete((value, failure) -> {
                        if (failure == null && a != null && a.length > 0 && a[0] != null) ((Consumer<Object>) a[0]).accept(value);
                        else if (failure != null && a != null && a.length > 1 && a[1] != null) ((Consumer<Throwable>) a[1]).accept(failure);
                    });
                    yield null;
                }
                default -> throw new UnsupportedOperationException(m.getName());
            });
        }
    }

    private static final java.util.concurrent.atomic.AtomicLong INTERACTION_IDS = new java.util.concurrent.atomic.AtomicLong();
    private static long nextInteractionId() {
        return ((System.currentTimeMillis() - 1420070400000L) << 22) | (INTERACTION_IDS.incrementAndGet() & 0x3FFFFF);
    }

    final class PlaybackInteraction {
        final long slashId = nextInteractionId();
        final long selectionId = nextInteractionId();
        long currentSelectionId = selectionId;
        final String query;
        GuildMessageChannel incomingChannel = discord.channels.get(20L);
        String menuId;
        List<ActionRow> rows = List.of();
        String selectionValue = "0";
        String command = "play";
        boolean delayAcks;
        Consumer<Object> ackCompleted;
        Consumer<Throwable> ackFailed;
        int hookEdits;
        int panelErrors;
        boolean manager = true;
        boolean failSettingsEditBeforeDelivery;
        RuntimeException settingsEditFailure;
        String settingsFeedback;
        MessageEmbed settingsEmbed;
        final User user = proxy(User.class, (o, m, a) -> m.getName().equals("getIdLong") ? 42L : "Requester");
        final net.dv8tion.jda.api.entities.GuildVoiceState voiceState = proxy(
                net.dv8tion.jda.api.entities.GuildVoiceState.class, (o, m, a) -> discord.voice);
        final net.dv8tion.jda.api.entities.Member member = proxy(net.dv8tion.jda.api.entities.Member.class,
                (o, m, a) -> switch (m.getName()) {
                    case "getVoiceState" -> voiceState;
                    case "getIdLong" -> 42L;
                    case "hasPermission" -> manager;
                    default -> "Requester";
                });
        final net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion channel = proxy(
                net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion.class, (o, m, a) -> switch (m.getName()) {
                    case "getIdLong" -> incomingChannel.getIdLong();
                    case "asGuildMessageChannel" -> incomingChannel;
                    case "getType" -> incomingChannel.getType();
                    default -> null;
                });
        final net.dv8tion.jda.api.interactions.InteractionHook hook = proxy(
                net.dv8tion.jda.api.interactions.InteractionHook.class, (o, m, a) -> {
                    if (m.getName().equals("isExpired")) return false;
                    if (m.getName().equals("getExpirationTimestamp")) return System.currentTimeMillis() + 900_000;
                    if (m.getName().equals("sendMessage")) {
                        panelErrors++;
                        if (a[0] instanceof String message) settingsFeedback = message;
                    }
                    if (m.getName().startsWith("editOriginal")) hookEdits++;
                    if (m.getName().equals("editOriginalEmbeds") && a[0] instanceof MessageEmbed[] embeds && embeds.length > 0) {
                        if (settingsEditFailure != null && failSettingsEditBeforeDelivery) throw settingsEditFailure;
                        settingsEmbed = embeds[0];
                        return action(m.getReturnType(), settingsMessage(), settingsEditFailure);
                    }
                    return action(m.getReturnType(), settingsMessage());
                });

        PlaybackInteraction(String query) { this.query = query; }

        void startPlay(com.norule.musicbot.discord.bot.gateway.command.music.MusicPlaybackCommandHandler handler) {
            var event = new net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent(discord.jda, 1, slash());
            com.norule.musicbot.discord.bot.gateway.DeferredInteractionResponse.reply(event, true, "play", scheduler,
                    "Playback failed", response -> handler.handlePlaySlash(event, "en", response));
        }

        void openSettings() {
            owner.settingsCommandHandler().handleSettings(new net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent(
                    discord.jda, 1, slash()), "en");
        }

        void chooseSetting(String value) {
            currentSelectionId = nextInteractionId();
            selectionValue = value;
            owner.settingsCommandHandler().handleStringSelectInteraction(
                    new net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent(discord.jda, 2, selection()),
                    owner.lang(1));
            drain();
        }

        void clickSetting(String action) {
            currentSelectionId = nextInteractionId();
            String id = rows.stream().flatMap(row -> row.getComponents().stream())
                    .filter(Button.class::isInstance).map(Button.class::cast).map(Button::getCustomId)
                    .filter(buttonId -> buttonId != null && buttonId.endsWith(":" + action)).findFirst().orElseThrow();
            owner.settingsCommandHandler().handleButtonInteraction(
                    new net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent(discord.jda, 3, settingsButton(id)),
                    owner.lang(1));
            drain();
        }

        net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction slash() {
            return proxy(net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction.class, this::interaction);
        }

        net.dv8tion.jda.api.interactions.components.selections.StringSelectInteraction selection() {
            return proxy(net.dv8tion.jda.api.interactions.components.selections.StringSelectInteraction.class, this::interaction);
        }

        net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction settingsButton(String id) {
            return proxy(net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction.class,
                    (o, m, a) -> m.getName().equals("getComponentId") ? id : interaction(o, m, a));
        }

        private Message settingsMessage() {
            return proxy(Message.class, (msg, accessor, args) -> switch (accessor.getName()) {
                case "getIdLong" -> 12345L;
                default -> "12345";
            });
        }

        Object interaction(Object proxy, java.lang.reflect.Method method, Object[] args) {
            return switch (method.getName()) {
                case "getIdLong" -> proxy instanceof net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction ? slashId : currentSelectionId;
                case "isAcknowledged" -> false;
                case "getGuild" -> discord.guild;
                case "getName" -> command;
                case "getSubcommandName", "getSubcommandGroup" -> null;
                case "getUserLocale" -> net.dv8tion.jda.api.interactions.DiscordLocale.ENGLISH_US;
                case "getType" -> proxy instanceof net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction
                        ? net.dv8tion.jda.api.interactions.InteractionType.COMMAND
                        : net.dv8tion.jda.api.interactions.InteractionType.COMPONENT;
                case "getChannel" -> channel;
                case "getChannelType" -> incomingChannel.getType();
                case "getUser" -> user;
                case "getMember" -> member;
                case "getHook" -> hook;
                case "getOptions" -> List.of(new net.dv8tion.jda.api.interactions.commands.OptionMapping(
                        net.dv8tion.jda.api.utils.data.DataObject.empty().put("name", "query").put("type", 3).put("value", query),
                        new gnu.trove.map.hash.TLongObjectHashMap<>(), null, discord.guild));
                case "getComponentId" -> menuId;
                case "getMessage" -> settingsMessage();
                case "getValues" -> List.of(selectionValue);
                case "deferReply", "deferEdit", "replyEmbeds" -> action(method.getReturnType(), hook);
                default -> throw new AssertionError("Unexpected interaction method " + method.getName());
            };
        }

        Object action(Class<?> type, Object result) {
            return action(type, result, null);
        }

        @SuppressWarnings("unchecked")
        Object action(Class<?> type, Object result, RuntimeException failure) {
            return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (o, m, a) -> {
                if (m.getName().equals("setComponents") && a[0] instanceof List<?>) {
                    rows = (List<ActionRow>) a[0];
                    if (!rows.isEmpty() && rows.getFirst().getComponents().getFirst()
                            instanceof net.dv8tion.jda.api.components.selections.StringSelectMenu menu) {
                        menuId = menu.getCustomId();
                    }
                }
                if ((m.getName().equals("setComponents") || m.getName().equals("addComponents")) && a[0] instanceof Object[] rows && rows.length > 0) {
                    var child = ((ActionRow) rows[0]).getComponents().getFirst();
                    if (child instanceof net.dv8tion.jda.api.components.selections.StringSelectMenu menu) menuId = menu.getCustomId();
                }
                if (m.getName().equals("setEphemeral")) assertEquals(true, a[0]);
                if (m.getName().equals("queue")) {
                    if (failure != null) {
                        ((Consumer<Throwable>) a[1]).accept(failure);
                        return null;
                    }
                    if (result == hook && delayAcks) {
                        ackCompleted = (Consumer<Object>) a[0];
                        ackFailed = (Consumer<Throwable>) a[1];
                        return null;
                    }
                    if (a != null && a.length > 0 && a[0] != null) ((Consumer<Object>) a[0]).accept(result);
                    return null;
                }
                return o;
            });
        }
    }

    static ErrorResponseException unknownMessage() {
        return ErrorResponseException.create(ErrorResponse.UNKNOWN_MESSAGE, new Response(new IOException("404"), Set.of()));
    }

    static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
    @org.junit.jupiter.api.Test void batchSuccessMessageFormatsPlaceholders() { var p = java.util.Map.of("name", "Test", "added", "99", "skipped", "1", "count", "100"); org.junit.jupiter.api.Assertions.assertEquals("\u6B4C\u55AE Test: \u524D 100 \u9996\u65B0\u589E 99\uFF0C\u7565\u904E 1\uFF0C\u5171 100 \u9996\u3002", owner.musicUx("zh-TW", "playlist_add_batch_success", p)); org.junit.jupiter.api.Assertions.assertEquals("Playlist Test: added 99 from the first 100; skipped 1; total 100.", owner.musicUx("en", "playlist_add_batch_success", p)); }
    
}

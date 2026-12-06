package com.norule.musicbot.config;

import com.norule.musicbot.storage.sqlite.GuildSettingsSqliteRepository;
import com.norule.musicbot.config.domain.QuestNotificationConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongConsumer;
import java.util.function.UnaryOperator;

public class GuildSettingsService {
    public static final class SettingsWriteException extends RuntimeException {
        public SettingsWriteException(Throwable cause) {
            super("Unable to persist settings", cause);
        }
    }

    public static class GuildSettings {
        private final String language;
        private final BotConfig.Notifications notifications;
        private final BotConfig.Welcome welcome;
        private final BotConfig.MessageLogs messageLogs;
        private final BotConfig.Music music;
        private final BotConfig.PrivateRoom privateRoom;
        private final BotConfig.Ticket ticket;
        private final QuestNotificationConfig questNotifications;

        public GuildSettings(String language,
                             BotConfig.Notifications notifications,
                             BotConfig.Welcome welcome,
                             BotConfig.MessageLogs messageLogs,
                             BotConfig.Music music,
                             BotConfig.PrivateRoom privateRoom,
                             BotConfig.Ticket ticket,
                             QuestNotificationConfig questNotifications) {
            this.language = language;
            this.notifications = notifications;
            this.welcome = welcome;
            this.messageLogs = messageLogs;
            this.music = music;
            this.privateRoom = privateRoom;
            this.ticket = ticket;
            this.questNotifications = questNotifications == null ? QuestNotificationConfig.defaultValues() : questNotifications;
        }

        public String getLanguage() {
            return language;
        }

        public BotConfig.Notifications getNotifications() {
            return notifications;
        }

        public BotConfig.MessageLogs getMessageLogs() {
            return messageLogs;
        }

        public BotConfig.Welcome getWelcome() {
            return welcome;
        }

        public BotConfig.Music getMusic() {
            return music;
        }

        public BotConfig.PrivateRoom getPrivateRoom() {
            return privateRoom;
        }

        public BotConfig.Ticket getTicket() {
            return ticket;
        }

        public QuestNotificationConfig getQuestNotifications() {
            return questNotifications;
        }

        public GuildSettings withLanguage(String language) {
            return new GuildSettings(language, notifications, welcome, messageLogs, music, privateRoom, ticket, questNotifications);
        }

        public GuildSettings withNotifications(BotConfig.Notifications notifications) {
            return new GuildSettings(language, notifications, welcome, messageLogs, music, privateRoom, ticket, questNotifications);
        }

        public GuildSettings withWelcome(BotConfig.Welcome welcome) {
            return new GuildSettings(language, notifications, welcome, messageLogs, music, privateRoom, ticket, questNotifications);
        }

        public GuildSettings withMessageLogs(BotConfig.MessageLogs messageLogs) {
            return new GuildSettings(language, notifications, welcome, messageLogs, music, privateRoom, ticket, questNotifications);
        }

        public GuildSettings withMusic(BotConfig.Music music) {
            return new GuildSettings(language, notifications, welcome, messageLogs, music, privateRoom, ticket, questNotifications);
        }

        public GuildSettings withPrivateRoom(BotConfig.PrivateRoom privateRoom) {
            return new GuildSettings(language, notifications, welcome, messageLogs, music, privateRoom, ticket, questNotifications);
        }

        public GuildSettings withTicket(BotConfig.Ticket ticket) {
            return new GuildSettings(language, notifications, welcome, messageLogs, music, privateRoom, ticket, questNotifications);
        }

        public GuildSettings withQuestNotifications(QuestNotificationConfig questNotifications) {
            return new GuildSettings(language, notifications, welcome, messageLogs, music, privateRoom, ticket, questNotifications);
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(GuildSettingsService.class);
    private final List<LongConsumer> musicSettingsListeners = new CopyOnWriteArrayList<>();

    public Runnable onMusicSettingsChanged(LongConsumer listener) {
        musicSettingsListeners.add(listener);
        return () -> musicSettingsListeners.remove(listener);
    }

    private final Path settingsDir;
    private volatile GuildSettings defaults;
    private final Map<Long, GuildSettings> cache = new ConcurrentHashMap<>();
    private final GuildSettingsSqliteRepository sqliteRepository;

    public GuildSettingsService(Path settingsDir, BotConfig defaultsConfig) {
        this(settingsDir, defaultsConfig, null);
    }

    public GuildSettingsService(Path settingsDir, BotConfig defaultsConfig, GuildSettingsSqliteRepository sqliteRepository) {
        this.settingsDir = settingsDir;
        this.sqliteRepository = sqliteRepository;
        this.defaults = new GuildSettings(
                defaultsConfig.getDefaultLanguage(),
                BotConfig.Notifications.defaultValues(),
                BotConfig.Welcome.defaultValues(),
                BotConfig.MessageLogs.defaultValues(),
                BotConfig.Music.defaultValues(),
                BotConfig.PrivateRoom.defaultValues(),
                BotConfig.Ticket.defaultValues(),
                QuestNotificationConfig.defaultValues()
        );

        try {
            Files.createDirectories(settingsDir);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to create guild settings directory: " + settingsDir.toAbsolutePath(), e);
        }
    }

    public GuildSettings getSettings(long guildId) {
        return cache.computeIfAbsent(guildId, this::loadOrCreateSettings);
    }

    public String getLanguage(long guildId) {
        return getSettings(guildId).getLanguage();
    }

    public BotConfig.Notifications getNotifications(long guildId) {
        return getSettings(guildId).getNotifications();
    }

    public BotConfig.MessageLogs getMessageLogs(long guildId) {
        return getSettings(guildId).getMessageLogs();
    }

    public BotConfig.Welcome getWelcome(long guildId) {
        return getSettings(guildId).getWelcome();
    }

    public BotConfig.Music getMusic(long guildId) {
        return getSettings(guildId).getMusic();
    }

    public BotConfig.PrivateRoom getPrivateRoom(long guildId) {
        return getSettings(guildId).getPrivateRoom();
    }

    public BotConfig.Ticket getTicket(long guildId) {
        return getSettings(guildId).getTicket();
    }

    public QuestNotificationConfig getQuestNotifications(long guildId) {
        return getSettings(guildId).getQuestNotifications();
    }

    public Path getSettingsDirectory() {
        return settingsDir;
    }

    public synchronized GuildSettings updateSettings(long guildId, UnaryOperator<GuildSettings> updater) {
        GuildSettings current = getSettings(guildId);
        return saveSettings(guildId, current, updater.apply(current));
    }

    public synchronized boolean clearDeletedMusicChannel(long guildId, long channelId) {
        GuildSettings current = readSettings(guildId);
        if (!Objects.equals(current.getMusic().getCommandChannelId(), channelId)) return false;
        saveSettings(guildId, current, current.withMusic(current.getMusic().withCommandChannelId(null)));
        return true;
    }

    private GuildSettings saveSettings(long guildId, GuildSettings current, GuildSettings updated) {
        writeSettings(guildId, updated);
        cache.put(guildId, updated);
        if (current.getMusic().getPanelMode() != updated.getMusic().getPanelMode()
                || !Objects.equals(current.getMusic().getCommandChannelId(), updated.getMusic().getCommandChannelId())) {
            for (var listener : musicSettingsListeners) {
                try {
                    listener.accept(guildId);
                } catch (RuntimeException failure) {
                    LOGGER.warn("Music settings listener failed: guildId={}", guildId, failure);
                }
            }
        }
        return updated;
    }

    public synchronized GuildSettings reload(long guildId) {
        cache.remove(guildId);
        return getSettings(guildId);
    }

    public synchronized void reloadAll(BotConfig defaultsConfig) {
        if (defaultsConfig != null) {
            this.defaults = new GuildSettings(
                    defaultsConfig.getDefaultLanguage(),
                    BotConfig.Notifications.defaultValues(),
                    BotConfig.Welcome.defaultValues(),
                    BotConfig.MessageLogs.defaultValues(),
                    BotConfig.Music.defaultValues(),
                    BotConfig.PrivateRoom.defaultValues(),
                    BotConfig.Ticket.defaultValues(),
                    QuestNotificationConfig.defaultValues()
            );
        }
        cache.clear();
    }

    /** Diagnostic read: never creates files, persists defaults, or changes runtime caches. */
    public GuildSettings readSettings(long guildId) {
        GuildSettings existing = cache.get(guildId);
        return existing == null ? loadSettings(guildId, false) : existing;
    }

    private GuildSettings loadOrCreateSettings(long guildId) {
        return loadSettings(guildId, true);
    }

    private GuildSettings loadSettings(long guildId, boolean createTemplate) {
        Path guildFile = settingsDir.resolve(guildId + ".yml");
        if (sqliteRepository != null) {
            String payload = sqliteRepository.findGuildPayload(guildId);
            if (payload != null && !payload.isBlank()) {
                try {
                    Object root = new Yaml().load(payload);
                    GuildSettings parsed = parseSettings(asMap(root));
                    if (parsed != null) {
                        return parsed;
                    }
                } catch (Exception ignored) {
                }
            }
        }

        if (!Files.exists(guildFile)) {
            if (createTemplate) writeTemplate(guildFile, guildId);
            return defaults;
        }

        try (InputStream in = Files.newInputStream(guildFile)) {
            Object root = new Yaml().load(in);
            Map<String, Object> rootMap = asMap(root);
            return parseSettings(rootMap);
        } catch (Exception e) {
            return defaults;
        }
    }

    private void writeTemplate(Path guildFile, long guildId) {
        try {
            writeToFile(guildFile, String.valueOf(guildId), defaults, false);
        } catch (SettingsWriteException failure) {
            LOGGER.warn("Could not initialize settings for guild {}", guildId);
        }
    }

    private void writeSettings(long guildId, GuildSettings settings) {
        Path guildFile = settingsDir.resolve(guildId + ".yml");
        writeToFile(guildFile, String.valueOf(guildId), settings, true);
    }

    private void writeToFile(Path guildFile, String guildId, GuildSettings settings, boolean update) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("guildId", guildId);
        root.put("language", settings.getLanguage());

        BotConfig.Notifications notifications = settings.getNotifications();
        Map<String, Object> notificationsMap = new LinkedHashMap<>();
        notificationsMap.put("enabled", notifications.isEnabled());
        notificationsMap.put("memberJoinEnabled", notifications.isMemberJoinEnabled());
        notificationsMap.put("memberLeaveEnabled", notifications.isMemberLeaveEnabled());
        notificationsMap.put("voiceLogEnabled", notifications.isVoiceLogEnabled());
        notificationsMap.put("memberChannelId", toText(notifications.getMemberChannelId()));
        notificationsMap.put("memberJoinChannelId", toText(notifications.getMemberJoinChannelId()));
        notificationsMap.put("memberLeaveChannelId", toText(notifications.getMemberLeaveChannelId()));
        notificationsMap.put("memberJoinTitle", notifications.getMemberJoinTitle());
        notificationsMap.put("memberJoinMessage", notifications.getMemberJoinMessage());
        notificationsMap.put("memberJoinThumbnailUrl", notifications.getMemberJoinThumbnailUrl());
        notificationsMap.put("memberJoinImageUrl", notifications.getMemberJoinImageUrl());
        notificationsMap.put("memberLeaveMessage", notifications.getMemberLeaveMessage());
        notificationsMap.put("memberJoinColor", String.format("#%06X", notifications.getMemberJoinColor()));
        notificationsMap.put("memberLeaveColor", String.format("#%06X", notifications.getMemberLeaveColor()));
        notificationsMap.put("voiceChannelId", toText(notifications.getVoiceChannelId()));
        notificationsMap.put("voiceJoinMessage", notifications.getVoiceJoinMessage());
        notificationsMap.put("voiceLeaveMessage", notifications.getVoiceLeaveMessage());
        notificationsMap.put("voiceMoveMessage", notifications.getVoiceMoveMessage());
        notificationsMap.put("voiceJoinColor", String.format("#%06X", notifications.getVoiceJoinColor()));
        notificationsMap.put("voiceLeaveColor", String.format("#%06X", notifications.getVoiceLeaveColor()));
        notificationsMap.put("voiceMoveColor", String.format("#%06X", notifications.getVoiceMoveColor()));
        root.put("notifications", notificationsMap);

        BotConfig.Welcome welcome = settings.getWelcome();
        Map<String, Object> welcomeMap = new LinkedHashMap<>();
        welcomeMap.put("enabled", welcome.isEnabled());
        welcomeMap.put("channelId", toText(welcome.getChannelId()));
        welcomeMap.put("title", welcome.getTitle());
        welcomeMap.put("message", welcome.getMessage());
        welcomeMap.put("thumbnailUrl", welcome.getThumbnailUrl());
        welcomeMap.put("imageUrl", welcome.getImageUrl());
        root.put("welcome", welcomeMap);

        BotConfig.MessageLogs logs = settings.getMessageLogs();
        Map<String, Object> logsMap = new LinkedHashMap<>();
        logsMap.put("enabled", logs.isEnabled());
        logsMap.put("channelId", toText(logs.getChannelId()));
        logsMap.put("messageLogChannelId", toText(logs.getMessageLogChannelId()));
        logsMap.put("commandUsageChannelId", toText(logs.getCommandUsageChannelId()));
        logsMap.put("channelLifecycleChannelId", toText(logs.getChannelLifecycleChannelId()));
        logsMap.put("roleLogChannelId", toText(logs.getRoleLogChannelId()));
        logsMap.put("moderationLogChannelId", toText(logs.getModerationLogChannelId()));
        logsMap.put("roleLogEnabled", logs.isRoleLogEnabled());
        logsMap.put("channelLifecycleLogEnabled", logs.isChannelLifecycleLogEnabled());
        logsMap.put("moderationLogEnabled", logs.isModerationLogEnabled());
        logsMap.put("commandUsageLogEnabled", logs.isCommandUsageLogEnabled());
        logsMap.put("ignoredMemberIds", new ArrayList<>(logs.getIgnoredMemberIds()));
        logsMap.put("ignoredRoleIds", new ArrayList<>(logs.getIgnoredRoleIds()));
        logsMap.put("ignoredChannelIds", new ArrayList<>(logs.getIgnoredChannelIds()));
        logsMap.put("ignoredPrefixes", new ArrayList<>(logs.getIgnoredPrefixes()));
        root.put("messageLogs", logsMap);

        BotConfig.Music music = settings.getMusic();
        Map<String, Object> musicMap = new LinkedHashMap<>();
        musicMap.put("autoplayEnabled", music.isAutoplayEnabled());
        musicMap.put("defaultRepeatMode", music.getDefaultRepeatMode().name());
        musicMap.put("commandChannelId", toText(music.getCommandChannelId()));
        musicMap.put("musicPanelMode", music.getPanelMode().name());
        musicMap.put("historyLimit", music.getHistoryLimit());
        musicMap.put("statsRetentionDays", music.getStatsRetentionDays());
        musicMap.put("playlistTrackLimit", music.getPlaylistTrackLimit());
        root.put("music", musicMap);

        BotConfig.PrivateRoom privateRoom = settings.getPrivateRoom();
        Map<String, Object> privateRoomMap = new LinkedHashMap<>();
        privateRoomMap.put("enabled", privateRoom.isEnabled());
        privateRoomMap.put("triggerVoiceChannelId", toText(privateRoom.getTriggerVoiceChannelId()));
        privateRoomMap.put("userLimit", privateRoom.getUserLimit());
        root.put("privateRoom", privateRoomMap);

        BotConfig.Ticket ticket = settings.getTicket();
        Map<String, Object> ticketMap = new LinkedHashMap<>();
        ticketMap.put("enabled", ticket.isEnabled());
        ticketMap.put("panelChannelId", toText(ticket.getPanelChannelId()));
        ticketMap.put("openCategoryId", toText(ticket.getOpenCategoryId()));
        ticketMap.put("closedCategoryId", toText(ticket.getClosedCategoryId()));
        ticketMap.put("autoCloseDays", ticket.getAutoCloseDays());
        ticketMap.put("maxOpenPerUser", ticket.getMaxOpenPerUser());
        ticketMap.put("openUiMode", ticket.getOpenUiMode().name());
        ticketMap.put("panelTitle", ticket.getPanelTitle());
        ticketMap.put("panelDescription", ticket.getPanelDescription());
        ticketMap.put("panelButtonStyle", ticket.getPanelButtonStyle());
        ticketMap.put("panelButtonLimit", ticket.getPanelButtonLimit());
        ticketMap.put("welcomeMessage", ticket.getWelcomeMessage());
        ticketMap.put("preOpenFormEnabled", ticket.isPreOpenFormEnabled());
        ticketMap.put("preOpenFormTitle", ticket.getPreOpenFormTitle());
        ticketMap.put("preOpenFormLabel", ticket.getPreOpenFormLabel());
        ticketMap.put("preOpenFormPlaceholder", ticket.getPreOpenFormPlaceholder());
        ticketMap.put("optionLabels", ticket.getOptionLabels());
        List<Map<String, Object>> optionMaps = new ArrayList<>();
        for (BotConfig.Ticket.TicketOption option : ticket.getOptions()) {
            Map<String, Object> optionMap = new LinkedHashMap<>();
            optionMap.put("id", option.getId());
            optionMap.put("label", option.getLabel());
            optionMap.put("panelTitle", option.getPanelTitle());
            optionMap.put("panelDescription", option.getPanelDescription());
            optionMap.put("panelButtonStyle", option.getPanelButtonStyle());
            optionMap.put("welcomeMessage", option.getWelcomeMessage());
            optionMap.put("preOpenFormEnabled", option.isPreOpenFormEnabled());
            optionMap.put("preOpenFormTitle", option.getPreOpenFormTitle());
            optionMap.put("preOpenFormLabel", option.getPreOpenFormLabel());
            optionMap.put("preOpenFormPlaceholder", option.getPreOpenFormPlaceholder());
            optionMaps.add(optionMap);
        }
        ticketMap.put("options", optionMaps);
        ticketMap.put("supportRoleIds", ticket.getSupportRoleIds().stream().map(String::valueOf).toList());
        ticketMap.put("blacklistedUserIds", ticket.getBlacklistedUserIds().stream().map(String::valueOf).toList());
        root.put("ticket", ticketMap);

        QuestNotificationConfig questNotifications = settings.getQuestNotifications();
        Map<String, Object> questNotificationsMap = new LinkedHashMap<>();
        questNotificationsMap.put("sourceChannelId", toText(questNotifications.getSourceChannelId()));
        questNotificationsMap.put("notificationChannelId", toText(questNotifications.getNotificationChannelId()));
        root.put("questNotifications", questNotificationsMap);

        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        options.setIndent(2);

        Yaml yaml = new Yaml(options);
        String yamlPayload = yaml.dump(root);
        if (sqliteRepository != null) {
            try {
                sqliteRepository.saveGuildPayload(Long.parseLong(guildId), yamlPayload);
            } catch (RuntimeException failure) {
                if (update) throw new SettingsWriteException(failure);
                LOGGER.warn("Could not initialize SQLite settings for guild {}", guildId);
            }
        }
        try {
            writeYamlSnapshot(guildFile, yamlPayload);
        } catch (IOException failure) {
            if (sqliteRepository == null) throw new SettingsWriteException(failure);
            LOGGER.warn("Could not write the YAML settings snapshot for guild {}", guildId);
        }
    }

    private void writeYamlSnapshot(Path guildFile, String yamlPayload) throws IOException {
        Path directory = Files.createDirectories(guildFile.getParent());
        Path temporary = Files.createTempFile(directory, guildFile.getFileName().toString(), ".tmp");
        try {
            Files.writeString(temporary, yamlPayload);
            try {
                Files.move(temporary, guildFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unavailable) {
                Files.move(temporary, guildFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private GuildSettings parseSettings(Map<String, Object> rootMap) {
        String language = readLanguage(rootMap.get("language"), defaults.getLanguage());
        BotConfig.Notifications notifications = BotConfig.Notifications.fromMap(asMap(rootMap.get("notifications")), defaults.getNotifications());
        BotConfig.Welcome welcome = BotConfig.Welcome.fromMap(asMap(rootMap.get("welcome")), defaults.getWelcome());
        BotConfig.MessageLogs messageLogs = BotConfig.MessageLogs.fromMap(asMap(rootMap.get("messageLogs")), defaults.getMessageLogs());
        BotConfig.Music music = BotConfig.Music.fromMap(asMap(rootMap.get("music")), defaults.getMusic());
        BotConfig.PrivateRoom privateRoom = BotConfig.PrivateRoom.fromMap(asMap(rootMap.get("privateRoom")), defaults.getPrivateRoom());
        BotConfig.Ticket ticket = BotConfig.Ticket.fromMap(asMap(rootMap.get("ticket")), defaults.getTicket());
        QuestNotificationConfig questNotifications = QuestNotificationConfig.fromMap(
                asMap(rootMap.get("questNotifications")), defaults.getQuestNotifications());
        return new GuildSettings(language, notifications, welcome, messageLogs, music, privateRoom, ticket, questNotifications);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object object) {
        if (object instanceof Map) {
            return (Map<String, Object>) object;
        }
        return Map.of();
    }

    private String toText(Long value) {
        return value == null ? "" : String.valueOf(value);
    }

    private String readLanguage(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String text = String.valueOf(value).trim();
        return text.isBlank() ? fallback : text;
    }
}




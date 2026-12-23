package com.norule.musicbot.domain.stats;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.norule.musicbot.infra.stats.JdbcGuildActivityRepository;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import com.norule.musicbot.storage.sqlite.SqliteDatabase.Priority;
import com.norule.musicbot.storage.sqlite.SqliteWriteJournal;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

public class SqliteMessageStatsRepository implements MessageStatsRepository {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SqliteMessageStatsRepository.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long VOICE_RETENTION_MS = TimeUnit.DAYS.toMillis(3);
    private static final int VOICE_SCAN_SIZE = 4096;
    private static final String VOICE_COLUMNS = "kind, guild_id, user_id, channel_id, start_ms, end_ms";
    private static final String SQL_VOICE_PAGE_END = """
            SELECT %1$s FROM processed_voice_intervals_v1
            WHERE (%1$s) > (?, ?, ?, ?, ?, ?)
            ORDER BY %1$s LIMIT 1 OFFSET ?
            """.formatted(VOICE_COLUMNS);
    private static final String SQL_PRUNE_VOICE_PAGE = """
            DELETE FROM processed_voice_intervals_v1
            WHERE (%1$s) > (?, ?, ?, ?, ?, ?) AND (%1$s) <= (?, ?, ?, ?, ?, ?)
              AND end_ms < ?
            """.formatted(VOICE_COLUMNS);
    private static final String SQL_CREATE_COUNTS = """
            CREATE TABLE IF NOT EXISTS guild_user_message_counts (
                guild_id INTEGER NOT NULL,
                user_id INTEGER NOT NULL,
                message_count INTEGER NOT NULL DEFAULT 0,
                voice_seconds INTEGER NOT NULL DEFAULT 0,
                updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY (guild_id, user_id)
            )
            """;

    private static final String SQL_CREATE_PROCESSED = """
            CREATE TABLE IF NOT EXISTS processed_messages (
                message_id INTEGER PRIMARY KEY,
                guild_id INTEGER NOT NULL,
                user_id INTEGER NOT NULL,
                created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
            )
            """;

    private static final String SQL_INSERT_PROCESSED = "INSERT OR IGNORE INTO processed_messages (message_id, guild_id, user_id) VALUES (?, ?, ?)";
    private static final String SQL_INCREMENT_MESSAGE = """
            INSERT INTO guild_user_message_counts (guild_id, user_id, message_count, voice_seconds, updated_at)
            VALUES (?, ?, 1, 0, CURRENT_TIMESTAMP)
            ON CONFLICT(guild_id, user_id)
            DO UPDATE SET message_count = guild_user_message_counts.message_count + 1, updated_at = CURRENT_TIMESTAMP
            """;
    private static final String SQL_GET_MESSAGE_COUNT = "SELECT message_count FROM guild_user_message_counts WHERE guild_id = ? AND user_id = ?";
    private static final String SQL_GET_TOP_MESSAGE = "SELECT user_id, message_count FROM guild_user_message_counts WHERE guild_id = ? ORDER BY message_count DESC LIMIT ?";

    private static final String SQL_INCREMENT_VOICE = """
            INSERT INTO guild_user_message_counts (guild_id, user_id, message_count, voice_seconds, updated_at)
            VALUES (?, ?, 0, ?, CURRENT_TIMESTAMP)
            ON CONFLICT(guild_id, user_id)
            DO UPDATE SET voice_seconds = guild_user_message_counts.voice_seconds + excluded.voice_seconds, updated_at = CURRENT_TIMESTAMP
            """;
    private static final String SQL_GET_VOICE_SECONDS = "SELECT voice_seconds FROM guild_user_message_counts WHERE guild_id = ? AND user_id = ?";
    private static final String SQL_GET_TOP_VOICE = "SELECT user_id, voice_seconds FROM guild_user_message_counts WHERE guild_id = ? ORDER BY voice_seconds DESC LIMIT ?";

    private final SqliteDatabase database;
    private final JdbcGuildActivityRepository activity;
    private final SqliteWriteJournal journal;
    private long nextReport;
    private long nextVoiceCleanup = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(1);
    private VoiceKey voiceCursor = VoiceKey.BEFORE_FIRST;

    public SqliteMessageStatsRepository(Path dbFilePath) {
        this(dbFilePath, false);
    }

    public SqliteMessageStatsRepository(Path dbFilePath, boolean durableEvents) {
        this.database = new SqliteDatabase(dbFilePath);
        this.activity = new JdbcGuildActivityRepository(database);
        initializeSchema();
        this.journal = durableEvents ? database.openJournal("stats") : null;
    }

    public GuildActivityRepository activity() {
        return activity;
    }

    private void initializeSchema() {
        try {
            database.write("stats", "initializeSchema", Priority.CRITICAL, connection -> {
                try (Statement statement = connection.createStatement()) {
                    statement.execute(SQL_CREATE_COUNTS);
                    statement.execute(SQL_CREATE_PROCESSED);
                    statement.execute("""
                            CREATE TABLE IF NOT EXISTS processed_voice_intervals_v1 (
                                kind INTEGER NOT NULL, guild_id INTEGER NOT NULL, user_id INTEGER NOT NULL,
                                channel_id INTEGER NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL,
                                PRIMARY KEY (kind, guild_id, user_id, channel_id, start_ms, end_ms)
                            ) WITHOUT ROWID
                            """);
                    activity.initialize(statement);
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize sqlite stats schema", e);
        }
    }

    @Override
    public boolean incrementIfNewMessage(long guildId, long userId, long messageId) {
        return incrementIfNewMessage(guildId, userId, messageId, 0);
    }

    @Override
    public boolean incrementIfNewMessage(long guildId, long userId, long messageId, long channelId) {
        try {
            return database.write("stats", "incrementIfNewMessage", Priority.HIGH, connection -> {
                try (PreparedStatement insertProcessed = connection.prepareStatement(SQL_INSERT_PROCESSED);
                     PreparedStatement incrementCount = connection.prepareStatement(SQL_INCREMENT_MESSAGE)) {
                    return addMessage(connection, insertProcessed, incrementCount,
                            Update.message(guildId, userId, channelId, messageId));
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to track message count", e);
        }
    }

    private boolean addMessage(Connection connection, PreparedStatement insertProcessed,
                               PreparedStatement incrementCount, Update event) throws SQLException {
        insertProcessed.setLong(1, event.messageId());
        insertProcessed.setLong(2, event.guildId());
        insertProcessed.setLong(3, event.userId());
        if (insertProcessed.executeUpdate() == 0) {
            return false;
        }
        incrementCount.setLong(1, event.guildId());
        incrementCount.setLong(2, event.userId());
        incrementCount.executeUpdate();
        activity.recordMessageChannel(connection, event.guildId(), event.channelId(), event.messageId());
        return true;
    }

    @Override
    public void recordEvents(List<Update> events) {
        if (events.isEmpty()) {
            return;
        }
        if (journal == null) {
            applyEvents(events);
            return;
        }
        try {
            journal.append(JSON.writeValueAsBytes(events));
        } catch (IOException failure) {
            throw new IllegalStateException("Failed to persist stats write batch", failure);
        }
    }

    @Override
    public void replayEvents() {
        replayEvents(System.currentTimeMillis());
    }

    synchronized void replayEvents(long nowMillis) {
        if (journal == null) {
            return;
        }
        journal.replay(6, payload -> {
            List<Update> events;
            try {
                events = JSON.readerForListOf(Update.class).readValue(payload);
            } catch (IOException invalid) {
                throw new SqliteWriteJournal.InvalidBatch();
            }
            if (events == null || events.isEmpty() || events.stream().anyMatch(event -> event == null || event.kind() == null)) {
                throw new SqliteWriteJournal.InvalidBatch();
            }
            applyEvents(events);
        });
        long now = System.nanoTime();
        if (now - nextReport >= 0) {
            nextReport = now + TimeUnit.MINUTES.toNanos(1);
            journal.report("DB_STATS_JOURNAL");
            LOG.debug("event=DB_STATS_METRICS DB_DEDUPLICATED={}", journal.metrics().DB_DEDUPLICATED());
        }
        // A committed batch can still be pending if its journal file could not be removed.
        if (nowMillis >= nextVoiceCleanup && journal.pending() == 0) {
            pruneVoiceIntervals(nowMillis);
        }
    }

    private void pruneVoiceIntervals(long nowMillis) {
        // Scan one bounded primary-key range per replay tick. A secondary index on this
        // WITHOUT ROWID table would duplicate the entire key for millions of intervals.
        VoiceKey after = voiceCursor;
        try {
            VoiceKey last = database.write("stats", "pruneVoiceIntervals", Priority.LOW, connection -> {
                VoiceKey end;
                try (var page = connection.prepareStatement(SQL_VOICE_PAGE_END)) {
                    after.bind(page, 1);
                    page.setInt(7, VOICE_SCAN_SIZE - 1);
                    try (var rows = page.executeQuery()) {
                        end = rows.next() ? new VoiceKey(rows.getInt(1), rows.getLong(2), rows.getLong(3),
                                rows.getLong(4), rows.getLong(5), rows.getLong(6)) : VoiceKey.AFTER_LAST;
                    }
                }
                try (var delete = connection.prepareStatement(SQL_PRUNE_VOICE_PAGE)) {
                    after.bind(delete, 1);
                    end.bind(delete, 7);
                    delete.setLong(13, nowMillis - VOICE_RETENTION_MS);
                    delete.executeUpdate();
                }
                return end;
            });
            if (last == VoiceKey.AFTER_LAST) {
                voiceCursor = VoiceKey.BEFORE_FIRST;
                nextVoiceCleanup = nowMillis + TimeUnit.HOURS.toMillis(1);
            } else {
                voiceCursor = last;
            }
        } catch (SQLException failure) {
            nextVoiceCleanup = nowMillis + TimeUnit.MINUTES.toMillis(1);
            LOG.warn("event=DB_STATS_VOICE_PRUNE_FAILED errorCode={}", failure.getErrorCode());
        }
    }

    private record VoiceKey(int kind, long guild, long user, long channel, long start, long end) {
        // The only stored kinds are 1 (voice time) and 2 (guild activity).
        private static final VoiceKey BEFORE_FIRST = new VoiceKey(0, 0, 0, 0, 0, 0);
        private static final VoiceKey AFTER_LAST = new VoiceKey(3, 0, 0, 0, 0, 0);

        void bind(PreparedStatement statement, int offset) throws SQLException {
            statement.setInt(offset, kind);
            statement.setLong(offset + 1, guild);
            statement.setLong(offset + 2, user);
            statement.setLong(offset + 3, channel);
            statement.setLong(offset + 4, start);
            statement.setLong(offset + 5, end);
        }
    }

    private void applyEvents(List<Update> events) {
        try {
            int duplicates = database.write("stats", "applyEventBatch", Priority.HIGH, connection -> {
                int skipped = 0;
                try (var messageKey = connection.prepareStatement(SQL_INSERT_PROCESSED);
                     var messages = connection.prepareStatement(SQL_INCREMENT_MESSAGE);
                     var voiceKey = connection.prepareStatement("""
                             INSERT INTO processed_voice_intervals_v1
                                 (kind, guild_id, user_id, channel_id, start_ms, end_ms)
                             VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                             """);
                     var voice = connection.prepareStatement(SQL_INCREMENT_VOICE)) {
                    for (Update update : events) {
                        switch (update.kind()) {
                            case MESSAGE -> {
                                if (!addMessage(connection, messageKey, messages, update)) {
                                    skipped++;
                                }
                            }
                            case VOICE -> {
                                if (update.voiceSeconds() > 0) {
                                    if (claimVoiceInterval(voiceKey, update, 1)) {
                                        voice.setLong(1, update.guildId());
                                        voice.setLong(2, update.userId());
                                        voice.setLong(3, update.voiceSeconds());
                                        voice.executeUpdate();
                                    } else {
                                        skipped++;
                                    }
                                }
                            }
                            case ACTIVITY_VOICE -> {
                                if (update.endMillis() > update.startMillis()) {
                                    if (claimVoiceInterval(voiceKey, update, 2)) {
                                        activity.recordVoice(connection, update.guildId(), update.userId(), update.channelId(),
                                                update.startMillis(), update.endMillis());
                                    } else {
                                        skipped++;
                                    }
                                }
                            }
                            case JOIN, LEAVE -> activity.recordMembership(connection, update.guildId(), update.userId(),
                                    update.startMillis(), update.kind() == Kind.JOIN);
                        }
                    }
                }
                return skipped;
            });
            if (journal != null) journal.recordDeduplicated(duplicates);
        } catch (SQLException failure) {
            throw new IllegalStateException("Failed to commit stats events", failure);
        }
    }

    private static boolean claimVoiceInterval(PreparedStatement key, Update update, int kind) throws SQLException {
        new VoiceKey(kind, update.guildId(), update.userId(), update.channelId(),
                update.startMillis(), update.endMillis()).bind(key, 1);
        return key.executeUpdate() == 1;
    }

    @Override
    public long getMessageCount(long guildId, long userId) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(SQL_GET_MESSAGE_COUNT)) {
            statement.setLong(1, guildId);
            statement.setLong(2, userId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to query message count", e);
        }
    }

    @Override
    public List<UserMessageCount> getTopMessageCounts(long guildId, int limit) {
        List<UserMessageCount> rows = new ArrayList<>();
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(SQL_GET_TOP_MESSAGE)) {
            statement.setLong(1, guildId);
            statement.setInt(2, Math.max(1, limit));
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(new UserMessageCount(rs.getLong("user_id"), rs.getLong("message_count")));
                }
            }
            return rows;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to query top message counts", e);
        }
    }

    @Override
    public void incrementVoiceSeconds(long guildId, long userId, long seconds) {
        if (seconds <= 0) {
            return;
        }
        try {
            database.write("stats", "incrementVoiceSeconds", Priority.HIGH, connection -> {
                try (PreparedStatement statement = connection.prepareStatement(SQL_INCREMENT_VOICE)) {
                    statement.setLong(1, guildId);
                    statement.setLong(2, userId);
                    statement.setLong(3, seconds);
                    statement.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to track voice seconds", e);
        }
    }

    @Override
    public long getVoiceSeconds(long guildId, long userId) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(SQL_GET_VOICE_SECONDS)) {
            statement.setLong(1, guildId);
            statement.setLong(2, userId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to query voice seconds", e);
        }
    }

    @Override
    public List<UserVoiceTime> getTopVoiceSeconds(long guildId, int limit) {
        List<UserVoiceTime> rows = new ArrayList<>();
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(SQL_GET_TOP_VOICE)) {
            statement.setLong(1, guildId);
            statement.setInt(2, Math.max(1, limit));
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(new UserVoiceTime(rs.getLong("user_id"), rs.getLong("voice_seconds")));
                }
            }
            return rows;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to query top voice seconds", e);
        }
    }
}


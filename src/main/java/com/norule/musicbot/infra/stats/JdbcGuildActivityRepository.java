package com.norule.musicbot.infra.stats;

import com.norule.musicbot.storage.sqlite.SqliteDatabase;

import com.norule.musicbot.domain.stats.GuildActivityRepository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

public final class JdbcGuildActivityRepository implements GuildActivityRepository {
    private static final long DISCORD_EPOCH_MILLIS = 1_420_070_400_000L;
    private static final int MESSAGE = 1;
    private static final int VOICE = 2;
    private static final int MUSIC = 3;
    private static final int REPORT_QUERY_TIMEOUT_SECONDS = 15;

    private final ConnectionFactory connections;
    private final SqliteDatabase sqlite;
    private final boolean mysql;
    private final String upsertActivity;
    private final String insertMembership;

    public JdbcGuildActivityRepository(ConnectionFactory connections, boolean mysql) {
        this(connections, mysql, null);
    }

    public JdbcGuildActivityRepository(SqliteDatabase sqlite) {
        this(sqlite::open, false, sqlite);
    }

    private JdbcGuildActivityRepository(ConnectionFactory connections, boolean mysql, SqliteDatabase sqlite) {
        this.connections = connections;
        this.sqlite = sqlite;
        this.mysql = mysql;
        String insertActivity = """
                INSERT INTO guild_activity_hourly (guild_id, hour_bucket, kind, user_id, channel_id, quantity)
                VALUES (?, ?, ?, ?, ?, ?)
                """;
        upsertActivity = insertActivity + (mysql
                ? "ON DUPLICATE KEY UPDATE quantity = quantity + VALUES(quantity)"
                : "ON CONFLICT (guild_id, hour_bucket, kind, user_id, channel_id) DO UPDATE SET quantity = quantity + excluded.quantity");
        insertMembership = (mysql ? "INSERT IGNORE" : "INSERT OR IGNORE")
                + " INTO guild_activity_membership (guild_id, kind, at_millis, user_id) VALUES (?, ?, ?, ?)";
    }

    public void initialize(Statement statement) throws SQLException {
        statement.execute("""
                CREATE TABLE IF NOT EXISTS guild_activity_hourly (
                    guild_id BIGINT NOT NULL,
                    hour_bucket BIGINT NOT NULL,
                    kind INTEGER NOT NULL,
                    user_id BIGINT NOT NULL,
                    channel_id BIGINT NOT NULL,
                    quantity BIGINT NOT NULL,
                    PRIMARY KEY (guild_id, hour_bucket, kind, user_id, channel_id)
                )
                """ + (mysql ? " ENGINE=InnoDB" : ""));
        statement.execute("""
                CREATE TABLE IF NOT EXISTS guild_activity_membership (
                    guild_id BIGINT NOT NULL,
                    kind INTEGER NOT NULL,
                    at_millis BIGINT NOT NULL,
                    user_id BIGINT NOT NULL,
                    PRIMARY KEY (guild_id, kind, at_millis, user_id),
                    UNIQUE (guild_id, user_id, kind, at_millis)
                )
                """ + (mysql ? " ENGINE=InnoDB" : ""));
    }

    public void recordMessageChannel(Connection connection, long guildId, long channelId, long messageId) throws SQLException {
        if (channelId <= 0) {
            return;
        }
        long hour = ((messageId >>> 22) + DISCORD_EPOCH_MILLIS) / HOUR_MILLIS;
        try (PreparedStatement statement = connection.prepareStatement(upsertActivity)) {
            bind(statement, guildId, hour, MESSAGE, 0, channelId, 1).executeUpdate();
        }
    }

    @Override
    public void recordVoice(long guildId, long userId, long channelId, long startedAt, long endedAt) {
        try {
            write("recordVoice", true, connection -> {
                recordVoice(connection, guildId, userId, channelId, startedAt, endedAt);
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record voice activity", e);
        }
    }

    public void recordVoice(Connection connection, long guildId, long userId, long channelId,
                            long startedAt, long endedAt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(upsertActivity)) {
            for (long cursor = startedAt; cursor < endedAt; ) {
                long hour = cursor / HOUR_MILLIS;
                long end = Math.min(endedAt, (hour + 1) * HOUR_MILLIS);
                bind(statement, guildId, hour, VOICE, userId, channelId, end - cursor).addBatch();
                cursor = end;
            }
            statement.executeBatch();
        }
    }

    @Override
    public void recordMusic(long guildId, long requesterId, long playedAt) {
        try {
            write("recordMusic", false, connection -> {
                try (PreparedStatement statement = connection.prepareStatement(upsertActivity)) {
                    bind(statement, guildId, playedAt / HOUR_MILLIS, MUSIC, requesterId, 0, 1).executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record music activity", e);
        }
    }

    @Override
    public void recordMembership(long guildId, long userId, long at, boolean joined) {
        try {
            write("recordMembership", false, connection -> {
                recordMembership(connection, guildId, userId, at, joined);
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record membership activity", e);
        }
    }

    public void recordMembership(Connection connection, long guildId, long userId, long at,
                                 boolean joined) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(insertMembership)) {
            bind(statement, guildId, joined ? 1 : 2, at, userId).executeUpdate();
        }
    }

    private <T> T write(String operation, boolean transactional, SqliteDatabase.Work<T> work) throws SQLException {
        if (sqlite != null) {
            return sqlite.write("stats", operation, SqliteDatabase.Priority.HIGH, work);
        }
        try (Connection connection = connections.open()) {
            if (!transactional) {
                return work.run(connection);
            }
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }

    @Override
    public Snapshot read(long guildId, long firstDay, long endDay, long observedAt) {
        long firstHour = firstDay * 24;
        long endHour = Math.min(endDay * 24, observedAt / HOUR_MILLIS + 1);
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            Snapshot snapshot = new Snapshot(
                    readActivity(connection, divide("hour_bucket", 24), guildId, firstHour, endHour, observedAt),
                    readActivity(connection, "hour_bucket % 24", guildId, firstHour, endHour, observedAt),
                    readChannels(connection, guildId, firstHour, endHour),
                    readMembership(connection, guildId, firstDay * DAY_MILLIS, observedAt));
            connection.commit();
            return snapshot;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read guild activity", e);
        }
    }

    private List<Activity> readActivity(Connection connection, String bucket, long guildId,
                                        long firstHour, long endHour, long observedAt) throws SQLException {
        String messageHour = divide("(message_id >> 22) + " + DISCORD_EPOCH_MILLIS, HOUR_MILLIS);
        String sql = """
                SELECT %s AS bucket, COUNT(DISTINCT NULLIF(user_id, 0)),
                       SUM(messages), SUM(voice_millis), SUM(music_plays)
                FROM (
                    SELECT %s AS hour_bucket, user_id,
                           COUNT(*) AS messages, 0 AS voice_millis, 0 AS music_plays
                    FROM processed_messages
                    WHERE guild_id = ? AND message_id >= ? AND message_id < ?
                    GROUP BY %s, user_id
                    UNION ALL
                    SELECT hour_bucket, user_id, 0,
                           CASE WHEN kind = 2 THEN quantity ELSE 0 END,
                           CASE WHEN kind = 3 THEN quantity ELSE 0 END
                    FROM guild_activity_hourly
                    WHERE guild_id = ? AND hour_bucket >= ? AND hour_bucket < ? AND kind IN (2, 3)
                ) AS activity
                GROUP BY %s
                """.formatted(bucket, messageHour, messageHour, bucket);
        List<Activity> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = reportQuery(statement, guildId, snowflakeAt(firstHour * HOUR_MILLIS),
                     snowflakeAt(Math.min(observedAt + 1, endHour * HOUR_MILLIS)), guildId, firstHour, endHour)) {
            while (result.next()) {
                rows.add(new Activity(result.getLong(1), result.getLong(2), result.getLong(3),
                        result.getLong(4), result.getLong(5)));
            }
        }
        return rows;
    }

    private List<Channel> readChannels(Connection connection, long guildId, long firstHour, long endHour) throws SQLException {
        String sql = """
                SELECT channel_id, SUM(CASE WHEN kind = 1 THEN quantity ELSE 0 END),
                                   SUM(CASE WHEN kind = 2 THEN quantity ELSE 0 END)
                FROM guild_activity_hourly
                WHERE guild_id = ? AND hour_bucket >= ? AND hour_bucket < ? AND kind IN (1, 2)
                GROUP BY channel_id
                ORDER BY channel_id
                """;
        List<Channel> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = reportQuery(statement, guildId, firstHour, endHour)) {
            while (result.next()) {
                rows.add(new Channel(result.getLong(1), result.getLong(2), result.getLong(3)));
            }
        }
        return rows;
    }

    private List<Membership> readMembership(Connection connection, long guildId, long firstAt, long observedAt)
            throws SQLException {
        long sevenDays = 7 * DAY_MILLIS;
        long thirtyDays = 30 * DAY_MILLIS;
        String sql = """
                SELECT %s,
                       SUM(CASE WHEN kind = 1 THEN 1 ELSE 0 END),
                       SUM(CASE WHEN kind = 2 THEN 1 ELSE 0 END),
                       SUM(CASE WHEN kind = 1 AND at_millis <= ? THEN 1 ELSE 0 END),
                       SUM(CASE WHEN kind = 1 AND at_millis <= ? AND (first_exit IS NULL OR first_exit > at_millis + %d)
                                THEN 1 ELSE 0 END),
                       SUM(CASE WHEN kind = 1 AND at_millis <= ? THEN 1 ELSE 0 END),
                       SUM(CASE WHEN kind = 1 AND at_millis <= ? AND (first_exit IS NULL OR first_exit > at_millis + %d)
                                THEN 1 ELSE 0 END)
                FROM (
                    SELECT membership_event.kind, membership_event.at_millis,
                           CASE WHEN membership_event.kind = 1 THEN (
                               SELECT MIN(departure.at_millis)
                               FROM guild_activity_membership departure
                               WHERE departure.guild_id = membership_event.guild_id
                                 AND departure.user_id = membership_event.user_id
                                 AND departure.kind = 2 AND departure.at_millis >= membership_event.at_millis
                                 AND departure.at_millis <= membership_event.at_millis + %d
                           ) END AS first_exit
                    FROM guild_activity_membership membership_event
                    WHERE membership_event.guild_id = ? AND membership_event.kind IN (1, 2)
                      AND membership_event.at_millis BETWEEN ? AND ?
                ) AS membership
                GROUP BY %s
                """.formatted(divide("at_millis", DAY_MILLIS), sevenDays, thirtyDays, thirtyDays,
                divide("at_millis", DAY_MILLIS));
        List<Membership> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = reportQuery(statement, observedAt - sevenDays, observedAt - sevenDays,
                     observedAt - thirtyDays, observedAt - thirtyDays, guildId, firstAt, observedAt)) {
            while (result.next()) {
                rows.add(new Membership(result.getLong(1), result.getLong(2), result.getLong(3), result.getLong(4),
                        result.getLong(5), result.getLong(6), result.getLong(7)));
            }
        }
        return rows;
    }

    private String divide(String expression, long divisor) {
        return "(" + expression + ")" + (mysql ? " DIV " : " / ") + divisor;
    }

    private static long snowflakeAt(long millis) {
        return Math.max(0, millis - DISCORD_EPOCH_MILLIS) << 22;
    }

    private static ResultSet reportQuery(PreparedStatement statement, long... values) throws SQLException {
        statement.setQueryTimeout(REPORT_QUERY_TIMEOUT_SECONDS);
        return bind(statement, values).executeQuery();
    }

    private static PreparedStatement bind(PreparedStatement statement, long... values) throws SQLException {
        for (int i = 0; i < values.length; i++) {
            statement.setLong(i + 1, values[i]);
        }
        return statement;
    }

    @FunctionalInterface
    public interface ConnectionFactory {
        Connection open() throws SQLException;
    }
}

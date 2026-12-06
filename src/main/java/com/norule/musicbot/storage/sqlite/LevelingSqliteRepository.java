package com.norule.musicbot.storage.sqlite;

import com.norule.musicbot.domain.leveling.LevelFormula;
import com.norule.musicbot.domain.leveling.LevelOptions;
import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.domain.leveling.LevelSettings.Notification;
import com.norule.musicbot.domain.leveling.LevelSettings.RewardMode;
import com.norule.musicbot.domain.roles.RoleAssignmentReason;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

public final class LevelingSqliteRepository implements LevelRepository {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(LevelingSqliteRepository.class);
    private static final int PROFILE_BATCH_SIZE = 256;
    private final SqliteDatabase database;

    public LevelingSqliteRepository(SqliteDatabase database) {
        this.database = database;
        write("initializeSchema", connection -> {
            try (Statement schema = connection.createStatement()) {
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_settings (
                            guild_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL, enabled INTEGER NOT NULL,
                            zone TEXT NOT NULL, quadratic INTEGER NOT NULL, linear INTEGER NOT NULL,
                            base INTEGER NOT NULL, maximum_level INTEGER NOT NULL,
                            text_min INTEGER NOT NULL, text_max INTEGER NOT NULL, text_cooldown INTEGER NOT NULL,
                            text_length INTEGER NOT NULL, text_cap INTEGER NOT NULL, text_repeat INTEGER NOT NULL,
                            text_symbols INTEGER NOT NULL, voice_rate INTEGER NOT NULL, voice_humans INTEGER NOT NULL,
                            voice_cap INTEGER NOT NULL, voice_muted INTEGER NOT NULL, voice_self_deaf INTEGER NOT NULL,
                            voice_server_deaf INTEGER NOT NULL, voice_stage INTEGER NOT NULL, voice_private INTEGER NOT NULL,
                            excluded_channels TEXT NOT NULL, excluded_roles TEXT NOT NULL
                        )
                        """);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_profiles (
                            guild_id INTEGER NOT NULL, user_id INTEGER NOT NULL,
                            text_xp INTEGER NOT NULL DEFAULT 0 CHECK (text_xp >= 0),
                            voice_xp INTEGER NOT NULL DEFAULT 0 CHECK (voice_xp >= 0),
                            manual_xp INTEGER NOT NULL DEFAULT 0,
                            total_xp INTEGER GENERATED ALWAYS AS (text_xp + voice_xp + manual_xp) STORED,
                            level INTEGER NOT NULL DEFAULT 0, last_text_xp_at INTEGER, last_activity_at INTEGER,
                            created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,
                            present INTEGER NOT NULL DEFAULT 1, membership_at INTEGER NOT NULL DEFAULT 0,
                            PRIMARY KEY (guild_id, user_id), CHECK (total_xp >= 0 AND typeof(total_xp) = 'integer')
                        )
                        """);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_daily_stats (
                            guild_id INTEGER NOT NULL, day TEXT NOT NULL, user_id INTEGER NOT NULL,
                            text_xp INTEGER NOT NULL, voice_xp INTEGER NOT NULL, leveled_up INTEGER NOT NULL,
                            PRIMARY KEY (guild_id, day, user_id)
                        )
                        """);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_xp_transactions (
                            guild_id INTEGER NOT NULL, user_id INTEGER NOT NULL, event_key TEXT NOT NULL,
                            source TEXT NOT NULL, occurred_at INTEGER NOT NULL, amount INTEGER NOT NULL,
                            fingerprint TEXT, PRIMARY KEY (guild_id, event_key)
                        )
                        """);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_audit_logs (
                            id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, actor_id INTEGER NOT NULL,
                            action TEXT NOT NULL, occurred_at INTEGER NOT NULL, detail TEXT NOT NULL
                        )
                        """);
                schema.executeUpdate("CREATE INDEX IF NOT EXISTS idx_level_audit ON level_audit_logs(guild_id, id DESC)");
                migrateNoticeSettings(connection, schema);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_rewards (
                            guild_id INTEGER NOT NULL, role_id INTEGER NOT NULL, level INTEGER NOT NULL,
                            PRIMARY KEY (guild_id, role_id)
                        )
                        """);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_reward_grants (
                            guild_id INTEGER NOT NULL, user_id INTEGER NOT NULL, role_id INTEGER NOT NULL,
                            PRIMARY KEY (guild_id, user_id, role_id)
                        )
                        """);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_reward_failures (
                            guild_id INTEGER NOT NULL, role_id INTEGER NOT NULL, user_id INTEGER NOT NULL,
                            reason TEXT NOT NULL, PRIMARY KEY (guild_id, role_id),
                            FOREIGN KEY (guild_id, role_id) REFERENCES level_rewards ON DELETE CASCADE
                        )
                        """);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_notification_outbox (
                            guild_id INTEGER NOT NULL, job_key TEXT NOT NULL, user_id INTEGER NOT NULL,
                            kind TEXT NOT NULL, generation INTEGER NOT NULL, attempts INTEGER NOT NULL,
                            due_at INTEGER NOT NULL, channel_id INTEGER NOT NULL, old_level INTEGER NOT NULL,
                            level INTEGER NOT NULL, xp INTEGER NOT NULL, PRIMARY KEY (guild_id, job_key)
                        )
                        """);
                addColumn(connection, schema, "level_rewards", "rule_version", "INTEGER NOT NULL DEFAULT 0");
                addColumn(connection, schema, "level_rewards", "state", "TEXT NOT NULL DEFAULT 'UNVERIFIED'");
                addColumn(connection, schema, "level_rewards", "issue", "TEXT");
                addColumn(connection, schema, "level_reward_grants", "pending_add", "INTEGER NOT NULL DEFAULT 0");
                addColumn(connection, schema, "level_reward_grants", "intent_generation", "INTEGER");
                addColumn(connection, schema, "level_reward_grants", "intent_rule_version", "INTEGER");
                addColumn(connection, schema, "level_reward_grants", "intent_revision", "INTEGER");
                addColumn(connection, schema, "level_reward_grants", "intent_notice_key", "TEXT");
                addColumn(connection, schema, "level_notification_outbox", "wait_flags", "INTEGER NOT NULL DEFAULT 0");
                addColumn(connection, schema, "level_notification_outbox", "reward_reason", "TEXT");
                addColumn(connection, schema, "level_notification_outbox", "waiting_rules", "TEXT NOT NULL DEFAULT ''");
                schema.executeUpdate("CREATE INDEX IF NOT EXISTS idx_level_outbox_due ON level_notification_outbox(due_at)");
                schema.executeUpdate("""
                        CREATE INDEX IF NOT EXISTS idx_level_outbox_ready
                        ON level_notification_outbox(kind, due_at) WHERE wait_flags = 0
                        """);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_notice_rewards (
                            guild_id INTEGER NOT NULL, job_key TEXT NOT NULL, role_id INTEGER NOT NULL,
                            PRIMARY KEY (guild_id, job_key, role_id),
                            FOREIGN KEY (guild_id, job_key) REFERENCES level_notification_outbox ON DELETE CASCADE
                        )
                        """);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_notice_results (
                            id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, event_id TEXT NOT NULL,
                            user_id INTEGER NOT NULL, channel_id INTEGER NOT NULL, old_level INTEGER NOT NULL,
                            new_level INTEGER NOT NULL, updated_at INTEGER NOT NULL, status TEXT NOT NULL,
                            reason TEXT NOT NULL, UNIQUE (guild_id, event_id)
                        )
                        """);
                schema.executeUpdate("""
                        CREATE INDEX IF NOT EXISTS idx_level_notice_results
                        ON level_notice_results(guild_id, updated_at DESC, id DESC)
                        """);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_extra_settings (
                            guild_id INTEGER PRIMARY KEY, voice_seconds INTEGER NOT NULL, multiplier_cap REAL NOT NULL,
                            rank_background INTEGER NOT NULL, rank_accent INTEGER NOT NULL, rank_image TEXT NOT NULL
                        )
                        """);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_multipliers (
                            guild_id INTEGER NOT NULL, position INTEGER NOT NULL, scope TEXT NOT NULL,
                            target INTEGER NOT NULL, factor REAL NOT NULL, start_at TEXT, end_at TEXT,
                            PRIMARY KEY (guild_id, position)
                        )
                        """);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_excluded_members (
                            guild_id INTEGER NOT NULL, user_id INTEGER NOT NULL, PRIMARY KEY (guild_id, user_id)
                        )
                        """);
                schema.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS level_voice_sessions (
                            guild_id INTEGER NOT NULL, user_id INTEGER NOT NULL, day TEXT NOT NULL, revision INTEGER NOT NULL,
                            observed_at INTEGER NOT NULL, millis INTEGER NOT NULL, weighted_xp INTEGER NOT NULL,
                            PRIMARY KEY (guild_id, user_id)
                        )
                        """);
                schema.executeUpdate("CREATE INDEX IF NOT EXISTS idx_level_voice_observed ON level_voice_sessions(observed_at)");
                schema.executeUpdate("""
                        CREATE INDEX IF NOT EXISTS idx_level_recent_text ON level_xp_transactions
                            (guild_id, user_id, fingerprint, occurred_at) WHERE fingerprint IS NOT NULL
                        """);
                for (Ranking ranking : Ranking.values()) {
                    String column = xpColumn(ranking);
                    schema.executeUpdate("CREATE INDEX IF NOT EXISTS idx_level_" + column
                            + " ON level_profiles(guild_id, present, " + column + " DESC, user_id)");
                }
            }
            return null;
        });
    }

    private static void addColumn(Connection connection, Statement schema, String table, String column, String type)
            throws SQLException {
        if (scalar(connection, "SELECT COUNT(*) FROM pragma_table_info(?) WHERE name = ?", table, column) == 0) {
            schema.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
        }
    }

    private static void migrateNoticeSettings(Connection connection, Statement schema) throws SQLException {
        createDeliverySettings(schema, "level_delivery_settings");
        Set<String> existing = new HashSet<>();
        boolean hasDestinationDefault = false;
        try (PreparedStatement query = prepare(connection, "PRAGMA table_info(level_delivery_settings)");
             ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                String column = rows.getString("name");
                existing.add(column);
                if ("destination".equals(column)) hasDestinationDefault = "'ORIGINAL'".equals(rows.getString("dflt_value"));
            }
        }
        if (!hasDestinationDefault) {
            // Copy stored choices verbatim. Columns absent from older schemas get the new SQL defaults.
            createDeliverySettings(schema, "level_delivery_settings_new");
            String columns = List.of("guild_id", "reward_mode", "destination", "channel_id", "embed", "notice_when",
                    "milestone", "color", "image", "mention", "template", "title", "show_avatar", "show_xp",
                    "show_rank", "show_progress", "show_rewards", "delete_after", "specific_levels")
                    .stream().filter(existing::contains).collect(Collectors.joining(", "));
            schema.executeUpdate("INSERT INTO level_delivery_settings_new (" + columns + ") SELECT " + columns
                    + " FROM level_delivery_settings");
            schema.executeUpdate("DROP TABLE level_delivery_settings");
            schema.executeUpdate("ALTER TABLE level_delivery_settings_new RENAME TO level_delivery_settings");
        }
        // A previously private notification must not become a public message through migration.
        schema.executeUpdate("UPDATE level_delivery_settings SET destination = 'OFF' WHERE destination = 'DIRECT'");
    }

    private static void createDeliverySettings(Statement schema, String table) throws SQLException {
        schema.executeUpdate("""
                CREATE TABLE IF NOT EXISTS %s (
                    guild_id INTEGER PRIMARY KEY, reward_mode TEXT NOT NULL,
                    destination TEXT NOT NULL DEFAULT 'ORIGINAL', channel_id INTEGER NOT NULL,
                    embed INTEGER NOT NULL DEFAULT 1, notice_when TEXT NOT NULL, milestone INTEGER NOT NULL,
                    color INTEGER NOT NULL, image TEXT NOT NULL, mention INTEGER NOT NULL DEFAULT 0, template TEXT NOT NULL,
                    title TEXT NOT NULL DEFAULT '', show_avatar INTEGER NOT NULL DEFAULT 1,
                    show_xp INTEGER NOT NULL DEFAULT 1, show_rank INTEGER NOT NULL DEFAULT 1,
                    show_progress INTEGER NOT NULL DEFAULT 1, show_rewards INTEGER NOT NULL DEFAULT 0,
                    delete_after INTEGER NOT NULL DEFAULT 0, specific_levels TEXT NOT NULL DEFAULT ''
                )
                """.formatted(table));
    }

    @Override
    public List<Long> configuredGuilds() {
        return read(connection -> {
            try (Statement query = connection.createStatement();
                 ResultSet rows = query.executeQuery("SELECT guild_id FROM level_settings")) {
                List<Long> guilds = new ArrayList<>();
                while (rows.next()) {
                    guilds.add(rows.getLong(1));
                }
                return guilds;
            }
        });
    }

    @Override
    public SettingsVersion settings(long guildId) {
        return read(connection -> settings(connection, guildId));
    }

    private static SettingsVersion settings(Connection connection, long guildId) throws SQLException {
        try (PreparedStatement query = prepare(connection, """
                SELECT * FROM level_settings LEFT JOIN level_delivery_settings USING(guild_id) WHERE guild_id = ?
                """, guildId);
             ResultSet row = query.executeQuery()) {
            if (!row.next()) {
                return new SettingsVersion(LevelSettings.DEFAULT, 0);
            }
            LevelFormula formula = new LevelFormula(row.getInt("quadratic"), row.getInt("linear"),
                    row.getInt("base"), row.getInt("maximum_level"));
            var text = new LevelSettings.Text(row.getInt("text_min"), row.getInt("text_max"),
                    row.getInt("text_cooldown"), row.getInt("text_length"), row.getInt("text_cap"),
                    row.getInt("text_repeat"), row.getBoolean("text_symbols"));
            var voice = new LevelSettings.Voice(row.getInt("voice_rate"), row.getInt("voice_humans"),
                    row.getInt("voice_cap"), row.getBoolean("voice_muted"), row.getBoolean("voice_self_deaf"),
                    row.getBoolean("voice_server_deaf"), row.getBoolean("voice_stage"), row.getBoolean("voice_private"));
            RewardMode mode = row.getString("reward_mode") == null ? LevelSettings.DEFAULT.rewardMode()
                    : RewardMode.valueOf(row.getString("reward_mode"));
            Notification notification = row.getString("destination") == null ? LevelSettings.DEFAULT.notification()
                    : new Notification(LevelSettings.Destination.valueOf(row.getString("destination")), row.getLong("channel_id"),
                            row.getBoolean("embed"), LevelSettings.NoticeWhen.valueOf(row.getString("notice_when")),
                            row.getInt("milestone"), row.getInt("color"), row.getString("image"), row.getBoolean("mention"),
                            row.getString("template"), row.getString("title"), row.getBoolean("show_avatar"),
                            row.getBoolean("show_xp"), row.getBoolean("show_rank"), row.getBoolean("show_progress"),
                            row.getBoolean("show_rewards"), row.getInt("delete_after"),
                            ids(row.getString("specific_levels")).stream().map(Math::toIntExact).collect(Collectors.toUnmodifiableSet()));
            var settings = new LevelSettings(row.getBoolean("enabled"), ZoneId.of(row.getString("zone")), formula, text, voice,
                    ids(row.getString("excluded_channels")), ids(row.getString("excluded_roles")), mode, notification,
                    options(connection, guildId));
            return new SettingsVersion(settings, row.getLong("revision"));
        }
    }

    private static LevelOptions options(Connection connection, long guildId) throws SQLException {
        try (PreparedStatement query = prepare(connection, "SELECT * FROM level_extra_settings WHERE guild_id = ?", guildId);
             ResultSet row = query.executeQuery()) {
            if (!row.next()) return LevelOptions.DEFAULT;
            var style = new LevelOptions.RankStyle(row.getInt("rank_background"), row.getInt("rank_accent"), row.getString("rank_image"));
            List<LevelOptions.Multiplier> multipliers = new ArrayList<>();
            try (PreparedStatement rules = prepare(connection, "SELECT * FROM level_multipliers WHERE guild_id = ? ORDER BY position", guildId);
                 ResultSet multiplier = rules.executeQuery()) {
                while (multiplier.next()) {
                    String start = multiplier.getString("start_at");
                    String end = multiplier.getString("end_at");
                    multipliers.add(new LevelOptions.Multiplier(LevelOptions.Scope.valueOf(multiplier.getString("scope")),
                            multiplier.getLong("target"), multiplier.getDouble("factor"), start == null ? null : Instant.parse(start),
                            end == null ? null : Instant.parse(end)));
                }
            }
            Set<Long> excluded = new HashSet<>();
            try (PreparedStatement users = prepare(connection, "SELECT user_id FROM level_excluded_members WHERE guild_id = ?", guildId);
                 ResultSet member = users.executeQuery()) {
                while (member.next()) excluded.add(member.getLong(1));
            }
            return new LevelOptions(row.getInt("voice_seconds"), excluded, row.getDouble("multiplier_cap"), multipliers, style);
        }
    }

    private static void saveOptions(Connection connection, long guildId, LevelOptions options) throws SQLException {
        var style = options.rankStyle();
        execute(connection, """
                INSERT INTO level_extra_settings VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(guild_id) DO UPDATE SET voice_seconds=excluded.voice_seconds, multiplier_cap=excluded.multiplier_cap,
                    rank_background=excluded.rank_background, rank_accent=excluded.rank_accent, rank_image=excluded.rank_image
                """, guildId, options.voiceSettlementSeconds(), options.multiplierCap(), style.background(), style.accent(), style.image());
        execute(connection, "DELETE FROM level_multipliers WHERE guild_id = ?", guildId);
        int position = 0;
        for (var m : options.multipliers()) {
            execute(connection, "INSERT INTO level_multipliers VALUES (?, ?, ?, ?, ?, ?, ?)", guildId, position++, m.scope().name(),
                    m.target(), m.factor(), m.start() == null ? null : m.start().toString(), m.end() == null ? null : m.end().toString());
        }
        execute(connection, "DELETE FROM level_excluded_members WHERE guild_id = ?", guildId);
        for (long excluded : options.leaderboardExcludedMembers()) {
            execute(connection, "INSERT INTO level_excluded_members VALUES (?, ?)", guildId, excluded);
        }
    }

    @Override
    public SettingsVersion saveSettings(long guildId, long actorId, long revision, LevelSettings value, Instant now,
                                        List<VoiceCheckpoint> finalVoiceCheckpoints) {
        var levelUps = new ArrayList<NoticeResult>();
        SettingsVersion saved = write("saveSettings", connection -> {
            levelUps.clear();
            SettingsVersion previous = settings(connection, guildId);
            if (previous.revision() != revision) {
                throw new java.util.ConcurrentModificationException("Level settings changed");
            }
            if (previous.settings().equals(value)) {
                return previous;
            }
            for (VoiceCheckpoint checkpoint : finalVoiceCheckpoints) {
                checkpointVoice(connection, checkpoint, previous, levelUps);
            }
            LevelFormula formula = value.formula();
            var text = value.text();
            var voice = value.voice();
            execute(connection, """
                    INSERT INTO level_settings VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(guild_id) DO UPDATE SET
                        revision=excluded.revision, enabled=excluded.enabled, zone=excluded.zone,
                        quadratic=excluded.quadratic, linear=excluded.linear, base=excluded.base,
                        maximum_level=excluded.maximum_level, text_min=excluded.text_min, text_max=excluded.text_max,
                        text_cooldown=excluded.text_cooldown, text_length=excluded.text_length, text_cap=excluded.text_cap,
                        text_repeat=excluded.text_repeat, text_symbols=excluded.text_symbols, voice_rate=excluded.voice_rate,
                        voice_humans=excluded.voice_humans, voice_cap=excluded.voice_cap, voice_muted=excluded.voice_muted,
                        voice_self_deaf=excluded.voice_self_deaf, voice_server_deaf=excluded.voice_server_deaf,
                        voice_stage=excluded.voice_stage, voice_private=excluded.voice_private,
                        excluded_channels=excluded.excluded_channels, excluded_roles=excluded.excluded_roles
                    """, guildId, revision + 1, value.enabled(), value.zone().getId(), formula.quadratic(), formula.linear(),
                    formula.base(), formula.maximumLevel(), text.minimumXp(), text.maximumXp(), text.cooldownSeconds(),
                    text.minimumLength(), text.dailyCap(), text.duplicateSeconds(), text.allowNonAlphanumeric(),
                    voice.xpPerMinute(), voice.minimumHumans(), voice.dailyCap(), voice.allowSelfMute(),
                    voice.allowSelfDeafen(), voice.allowServerDeafen(), voice.allowStage(), voice.allowPrivateRooms(),
                    joinIds(value.excludedChannels()), joinIds(value.excludedRoles()));
            if (previous.settings().preservesVoiceProgress(value)) {
                execute(connection, "UPDATE level_voice_sessions SET revision = ? WHERE guild_id = ? AND revision = ?",
                        revision + 1, guildId, revision);
            }
            Notification notice = value.notification();
            execute(connection, """
                    INSERT INTO level_delivery_settings (guild_id, reward_mode, destination, channel_id, embed,
                        notice_when, milestone, color, image, mention, template, title, show_avatar, show_xp,
                        show_rank, show_progress, show_rewards, delete_after, specific_levels)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(guild_id) DO UPDATE SET reward_mode=excluded.reward_mode, destination=excluded.destination,
                        channel_id=excluded.channel_id, embed=excluded.embed, notice_when=excluded.notice_when,
                        milestone=excluded.milestone, color=excluded.color, image=excluded.image,
                        mention=excluded.mention, template=excluded.template, title=excluded.title,
                        show_avatar=excluded.show_avatar, show_xp=excluded.show_xp, show_rank=excluded.show_rank,
                        show_progress=excluded.show_progress, show_rewards=excluded.show_rewards,
                        delete_after=excluded.delete_after, specific_levels=excluded.specific_levels
                    """, guildId, value.rewardMode().name(), notice.destination().name(), notice.channelId(), notice.embed(),
                    notice.when().name(), notice.milestone(), notice.color(), notice.image(), notice.mention(), notice.template(),
                    notice.title(), notice.showAvatar(), notice.showXp(), notice.showRank(), notice.showProgress(),
                    notice.showRewards(), notice.deleteAfterSeconds(),
                    notice.specificLevels().stream().sorted().map(String::valueOf).collect(Collectors.joining(",")));
            if (!previous.settings().options().equals(value.options())) saveOptions(connection, guildId, value.options());
            boolean formulaChanged = !previous.settings().formula().equals(formula);
            if (formulaChanged) {
                formulaImpact(connection, guildId, formula, true);
            }
            if (value.enabled() && (!previous.settings().enabled() || formulaChanged || previous.settings().rewardMode() != value.rewardMode())) {
                enqueueGuildRoles(connection, guildId, now.toEpochMilli());
            }
            if (!value.enabled()) {
                cancelNotices(connection, guildId, null, now, NoticeReason.DISABLED);
                execute(connection, "DELETE FROM level_notification_outbox WHERE guild_id = ?", guildId);
            }
            audit(connection, guildId, actorId, "settings", now, Long.toString(revision + 1));
            return new SettingsVersion(value, revision + 1);
        });
        levelUps.forEach(LevelingSqliteRepository::logLevelUp);
        return saved;
    }

    @Override
    public FormulaImpact previewFormula(long guildId, LevelFormula formula) {
        return read(connection -> formulaImpact(connection, guildId, formula, false));
    }

    private static FormulaImpact formulaImpact(Connection connection, long guildId, LevelFormula formula, boolean apply)
            throws SQLException {
        long members = 0;
        long increases = 0;
        long decreases = 0;
        long lastId = 0;
        while (true) {
            List<RankedMember> batch = new ArrayList<>(PROFILE_BATCH_SIZE);
            try (PreparedStatement query = prepare(connection, """
                    SELECT user_id, level, total_xp FROM level_profiles
                    WHERE guild_id = ? AND user_id > ? ORDER BY user_id LIMIT ?
                    """, guildId, lastId, PROFILE_BATCH_SIZE); ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    batch.add(new RankedMember(rows.getLong(1), rows.getInt(2), rows.getLong(3)));
                }
            }
            if (batch.isEmpty()) {
                return new FormulaImpact(members, increases, decreases);
            }
            for (RankedMember profile : batch) {
                int newLevel = formula.levelFor(profile.xp());
                members++;
                increases += newLevel > profile.level() ? 1 : 0;
                decreases += newLevel < profile.level() ? 1 : 0;
                if (apply && newLevel != profile.level()) {
                    execute(connection, "UPDATE level_profiles SET level = ? WHERE guild_id = ? AND user_id = ?",
                            newLevel, guildId, profile.userId());
                }
            }
            lastId = batch.getLast().userId();
        }
    }

    @Override
    public List<Award> award(List<Award> awards) {
        var levelUps = new ArrayList<NoticeResult>();
        List<Award> committed = write("award", connection -> {
            levelUps.clear();
            List<Award> granted = new ArrayList<>(awards.size());
            var settings = new java.util.HashMap<Long, SettingsVersion>();
            for (Award award : awards) {
                SettingsVersion current = settings.get(award.guildId());
                if (current == null) {
                    current = settings(connection, award.guildId());
                    settings.put(award.guildId(), current);
                }
                if (current.settings().enabled() && current.revision() == award.settingsRevision()
                        && award(connection, award, current.settings(), levelUps)) {
                    granted.add(award);
                }
            }
            return List.copyOf(granted);
        });
        levelUps.forEach(LevelingSqliteRepository::logLevelUp);
        return committed;
    }

    @Override
    public List<VoiceProgress> recentVoiceProgress(Instant since, int limit) {
        return read(connection -> {
            List<VoiceProgress> progress = new ArrayList<>();
            try (PreparedStatement query = prepare(connection, """
                    SELECT voice.* FROM level_voice_sessions voice JOIN level_settings settings USING(guild_id)
                    WHERE settings.enabled = 1 AND voice.revision = settings.revision AND voice.observed_at > ?
                    ORDER BY voice.observed_at DESC LIMIT ?
                    """, since.toEpochMilli(), limit); ResultSet row = query.executeQuery()) {
                while (row.next()) {
                    progress.add(new VoiceProgress(row.getLong("guild_id"), row.getLong("user_id"), LocalDate.parse(row.getString("day")),
                            row.getLong("revision"), Instant.ofEpochMilli(row.getLong("observed_at")), row.getLong("millis"), row.getLong("weighted_xp")));
                }
            }
            return List.copyOf(progress);
        });
    }

    @Override
    public void checkpointVoice(List<VoiceCheckpoint> checkpoints, Instant expireBefore) {
        var levelUps = new ArrayList<NoticeResult>();
        write("checkpointVoice", connection -> {
            levelUps.clear();
            var guildSettings = new java.util.HashMap<Long, SettingsVersion>();
            for (VoiceCheckpoint checkpoint : checkpoints) {
                VoiceProgress progress = checkpoint.progress();
                SettingsVersion current = guildSettings.get(progress.guildId());
                if (current == null) {
                    current = settings(connection, progress.guildId());
                    guildSettings.put(progress.guildId(), current);
                }
                checkpointVoice(connection, checkpoint, current, levelUps);
            }
            execute(connection, """
                    DELETE FROM level_voice_sessions WHERE rowid IN (SELECT rowid FROM level_voice_sessions
                        WHERE observed_at < ? ORDER BY observed_at LIMIT 256)
                    """, expireBefore.toEpochMilli());
            return null;
        });
        levelUps.forEach(LevelingSqliteRepository::logLevelUp);
    }

    private static void checkpointVoice(Connection connection, VoiceCheckpoint checkpoint, SettingsVersion settings,
                                        List<NoticeResult> levelUps) throws SQLException {
        VoiceProgress progress = checkpoint.progress();
        if (!settings.settings().enabled() || settings.revision() != progress.revision()) return;
        int updated = execute(connection, """
                INSERT INTO level_voice_sessions VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(guild_id, user_id) DO UPDATE SET day=excluded.day, revision=excluded.revision,
                    observed_at=excluded.observed_at, millis=excluded.millis, weighted_xp=excluded.weighted_xp
                WHERE revision != excluded.revision OR observed_at < excluded.observed_at
                """, progress.guildId(), progress.userId(), progress.day().toString(), progress.revision(),
                progress.at().toEpochMilli(), progress.millis(), progress.weightedXp());
        if (updated != 0 && checkpoint.award() != null) {
            award(connection, checkpoint.award(), settings.settings(), levelUps);
        }
    }

    private static boolean award(Connection connection, Award award, LevelSettings rules, List<NoticeResult> levelUps)
            throws SQLException {
        long guild = award.guildId();
        long user = award.userId();
        long at = award.occurredAt().toEpochMilli();
        boolean text = award.source() == Source.TEXT;
        String day = award.day().toString();
        int previousLevel = 0;
        long previousXp = 0;
        long previousSourceXp = 0;
        try (PreparedStatement query = prepare(connection, """
                SELECT total_xp, text_xp, voice_xp, level, last_text_xp_at, present FROM level_profiles WHERE guild_id = ? AND user_id = ?
                """, guild, user); ResultSet profile = query.executeQuery()) {
            if (profile.next()) {
                if (!profile.getBoolean("present")) {
                    return false;
                }
                long lastText = profile.getLong("last_text_xp_at");
                if (text && !profile.wasNull() && at - lastText < award.cooldownSeconds() * 1000L) {
                    return false;
                }
                previousLevel = profile.getInt("level");
                previousXp = profile.getLong("total_xp");
                previousSourceXp = profile.getLong(text ? "text_xp" : "voice_xp");
            }
        }
        if (text && award.fingerprint() != null && scalar(connection, """
                SELECT EXISTS(SELECT 1 FROM level_xp_transactions
                    WHERE guild_id = ? AND user_id = ? AND fingerprint = ? AND occurred_at > ?)
                """, guild, user, award.fingerprint(), at - award.duplicateSeconds() * 1000L) == 1) {
            return false;
        }
        String sourceColumn = text ? "text_xp" : "voice_xp";
        long earned = scalar(connection, "SELECT " + sourceColumn
                + " FROM level_daily_stats WHERE guild_id = ? AND day = ? AND user_id = ?", guild, day, user);
        long available = Math.min(MAX_XP - previousXp, MAX_XP - previousSourceXp);
        long amount = Math.min(award.amount(), Math.min(award.dailyCap() - earned, available));
        if (amount <= 0 || execute(connection, """
                INSERT INTO level_xp_transactions(guild_id, user_id, event_key, source, occurred_at, amount, fingerprint)
                VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(guild_id, event_key) DO NOTHING
                """, guild, user, award.eventKey(), award.source().name(), at, amount, award.fingerprint()) == 0) {
            return false;
        }
        int level = rules.formula().levelFor(previousXp + amount);
        long textXp = text ? amount : 0;
        long voiceXp = text ? 0 : amount;
        execute(connection, """
                INSERT INTO level_profiles(guild_id, user_id, text_xp, voice_xp, level, last_text_xp_at,
                    last_activity_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(guild_id, user_id) DO UPDATE SET
                    text_xp = text_xp + excluded.text_xp, voice_xp = voice_xp + excluded.voice_xp,
                    level = excluded.level, last_text_xp_at = COALESCE(excluded.last_text_xp_at, last_text_xp_at),
                    last_activity_at = MAX(COALESCE(last_activity_at, 0), excluded.last_activity_at),
                    updated_at = MAX(updated_at, excluded.updated_at)
                """, guild, user, textXp, voiceXp, level, text ? at : null, at, at, at);
        execute(connection, """
                INSERT INTO level_daily_stats VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(guild_id, day, user_id) DO UPDATE SET text_xp = text_xp + excluded.text_xp,
                    voice_xp = voice_xp + excluded.voice_xp, leveled_up = MAX(leveled_up, excluded.leveled_up)
                """, guild, day, user, textXp, voiceXp, level > previousLevel);
        if (earned + amount == award.dailyCap()) {
            audit(connection, guild, 0, "xp_cap_reached", award.occurredAt(), user + " · " + award.source().name() + " · " + day);
        }
        if (level > previousLevel) {
            long total = previousXp + amount;
            if (scalar(connection, """
                    SELECT EXISTS(SELECT 1 FROM level_rewards reward WHERE guild_id = ? AND level <= ?
                        AND state NOT IN ('INVALID', 'DISABLED')
                        AND (? = 'STACK' OR level = (SELECT MAX(level) FROM level_rewards
                            WHERE guild_id = reward.guild_id AND level <= ? AND state != 'DISABLED'))
                        AND (level > ? OR NOT EXISTS (SELECT 1 FROM level_notification_outbox pending
                            WHERE pending.guild_id = reward.guild_id AND pending.job_key = 'roles:' || ?
                                AND pending.wait_flags != 0)))
                    """, guild, level, rules.rewardMode().name(), level, previousLevel, user) != 0) {
                enqueueRoles(connection, guild, user, at, award.channelId(), previousLevel, level, total);
            }
            Notification notice = rules.notification();
            NoticeReason reason = NoticeReason.LEVEL_UP;
            if (notice.destination() == LevelSettings.Destination.OFF) reason = NoticeReason.DISABLED;
            else if (!notice.matchesLevels(previousLevel, level)) reason = NoticeReason.CONDITION;
            String eventId = "notice:" + award.eventKey();
            if (reason == NoticeReason.LEVEL_UP) {
                execute(connection, """
                        INSERT INTO level_notification_outbox
                            (guild_id, job_key, user_id, kind, generation, attempts, due_at, channel_id, old_level, level, xp)
                        VALUES (?, ?, ?, 'NOTIFICATION', 1, 0, ?, ?, ?, ?, ?)
                        ON CONFLICT(guild_id, job_key) DO NOTHING
                        """, guild, eventId, user, at, award.channelId(), previousLevel, level, total);
            }
            var result = new NoticeResult(guild, eventId, user, award.channelId(), previousLevel, level, award.occurredAt(),
                    reason == NoticeReason.LEVEL_UP ? NoticeStatus.QUEUED : NoticeStatus.SKIPPED, reason);
            saveNoticeResult(connection, result);
            levelUps.add(result);
        }
        return true;
    }

    private static void logLevelUp(NoticeResult result) {
        LOGGER.debug("LEVEL_UP guildId={} userId={} channelId={} oldLevel={} newLevel={} eventId={} reason={}",
                result.guildId(), result.userId(), result.channelId(), result.oldLevel(), result.newLevel(),
                result.eventId(), NoticeReason.LEVEL_UP);
        logNotice(result);
    }

    @Override
    public void membership(long guildId, long userId, boolean present, Instant observedAt) {
        long at = observedAt.toEpochMilli();
        write("membership", connection -> {
            long state = scalar(connection, "SELECT present + 1 FROM level_profiles WHERE guild_id = ? AND user_id = ?",
                    guildId, userId);
            if (state == 0) return null;
            int changed = execute(connection, """
                    UPDATE level_profiles SET present = ?, membership_at = ?
                    WHERE guild_id = ? AND user_id = ? AND membership_at < ?
                    """, present, at, guildId, userId, at);
            if (changed != 0 && (state == 2) != present) {
                if (present) {
                    if (settings(connection, guildId).settings().enabled()) enqueueRoles(connection, guildId, userId, at);
                } else {
                    execute(connection, "DELETE FROM level_reward_grants WHERE guild_id = ? AND user_id = ?", guildId, userId);
                    cancelNotices(connection, guildId, userId, observedAt, NoticeReason.MEMBER_MISSING);
                    execute(connection, "DELETE FROM level_notification_outbox WHERE guild_id = ? AND user_id = ?", guildId, userId);
                }
            }
            return null;
        });
    }

    @Override
    public MemberRank rank(long guildId, long userId) {
        return read(connection -> rank(connection, guildId, userId));
    }

    @Override
    public RankSnapshot rankSnapshot(long guildId, long userId) {
        return read(connection -> {
            LevelSettings settings = settings(connection, guildId).settings();
            return new RankSnapshot(rank(connection, guildId, userId), settings.formula(), settings.options().rankStyle());
        });
    }

    private static MemberRank rank(Connection connection, long guildId, long userId) throws SQLException {
        try (PreparedStatement query = prepare(connection, """
                SELECT profile.*, CASE WHEN profile.present = 1 AND profile.total_xp > 0 AND NOT EXISTS (
                    SELECT 1 FROM level_excluded_members excluded WHERE excluded.guild_id = profile.guild_id
                        AND excluded.user_id = profile.user_id) THEN
                    1 + (SELECT COUNT(*) FROM level_profiles other WHERE other.guild_id = profile.guild_id
                        AND other.present = 1 AND NOT EXISTS (SELECT 1 FROM level_excluded_members excluded
                            WHERE excluded.guild_id = other.guild_id AND excluded.user_id = other.user_id)
                        AND (other.total_xp > profile.total_xp
                            OR (other.total_xp = profile.total_xp AND other.user_id < profile.user_id))) ELSE 0 END AS rank
                FROM level_profiles profile WHERE profile.guild_id = ? AND profile.user_id = ?
                """, guildId, userId); ResultSet row = query.executeQuery()) {
            if (!row.next()) {
                return new MemberRank(new Profile(userId, 0, 0, 0, 0, true), 0);
            }
            return new MemberRank(profile(row, userId), row.getLong("rank"));
        }
    }

    @Override
    public Leaderboard leaderboard(long guildId, Ranking ranking, LocalDate from, LocalDate through, int page, int size) {
        return leaderboard(guildId, ranking, from, through, page, size, 0);
    }

    @Override
    public Leaderboard leaderboard(long guildId, Ranking ranking, LocalDate from, LocalDate through, int page, int size,
                                   long targetUser) {
        return read(connection -> {
            String column = xpColumn(ranking);
            String unexcluded = "NOT EXISTS (SELECT 1 FROM level_excluded_members excluded WHERE excluded.guild_id = profile.guild_id AND excluded.user_id = profile.user_id)";
            String rowsSql = "SELECT user_id, level, " + column + " AS xp FROM level_profiles profile WHERE guild_id = ? AND present = 1 AND " + unexcluded;
            Object[] parameters = {guildId};
            if (from != null) {
                String amount = ranking == Ranking.TOTAL ? "daily.text_xp + daily.voice_xp" : "daily." + column;
                rowsSql = "SELECT profile.user_id, profile.level, SUM(" + amount + ") AS xp "
                        + "FROM level_daily_stats daily JOIN level_profiles profile USING(guild_id, user_id) "
                        + "WHERE daily.guild_id = ? AND profile.present = 1 AND daily.day BETWEEN ? AND ? AND " + unexcluded + " GROUP BY profile.user_id";
                parameters = new Object[] {guildId, from.toString(), through.toString()};
            }
            long total = scalar(connection, "SELECT COUNT(*) FROM (" + rowsSql + ") WHERE xp > 0", parameters);
            long position = 0;
            if (targetUser > 0) {
                Object[] rankParameters = Arrays.copyOf(parameters, parameters.length + 1);
                rankParameters[parameters.length] = targetUser;
                position = scalar(connection, "SELECT position FROM (SELECT user_id, ROW_NUMBER() OVER (ORDER BY xp DESC, user_id) AS position "
                        + "FROM (" + rowsSql + ") WHERE xp > 0) WHERE user_id = ?", rankParameters);
            }
            long selected = position > 0 ? (position - 1) / size + 1 : page;
            int clamped = (int) Math.min(selected, Math.max(1L, (total + size - 1) / size));
            Object[] pageParameters = Arrays.copyOf(parameters, parameters.length + 2);
            pageParameters[parameters.length] = size;
            pageParameters[parameters.length + 1] = (clamped - 1L) * size;
            List<RankedMember> result = new ArrayList<>(size);
            try (PreparedStatement query = prepare(connection, "SELECT * FROM (" + rowsSql
                    + ") WHERE xp > 0 ORDER BY xp DESC, user_id LIMIT ? OFFSET ?", pageParameters);
                 ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    result.add(new RankedMember(rows.getLong(1), rows.getInt(2), rows.getLong(3)));
                }
            }
            return new Leaderboard(List.copyOf(result), total, clamped, size, position);
        });
    }

    @Override
    public List<DayStats> dailyStats(long guildId, LocalDate from, LocalDate through) {
        return read(connection -> {
            List<DayStats> days = new ArrayList<>();
            try (PreparedStatement query = prepare(connection, """
                    SELECT day, SUM(text_xp), SUM(voice_xp), SUM(leveled_up) FROM level_daily_stats
                    WHERE guild_id = ? AND day BETWEEN ? AND ? GROUP BY day ORDER BY day
                    """, guildId, from.toString(), through.toString()); ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    days.add(new DayStats(LocalDate.parse(rows.getString(1)), rows.getLong(2), rows.getLong(3), rows.getLong(4)));
                }
            }
            return List.copyOf(days);
        });
    }

    @Override
    public List<LevelCount> levelDistribution(long guildId) {
        return read(connection -> {
            List<LevelCount> counts = new ArrayList<>();
            try (PreparedStatement query = prepare(connection, """
                    SELECT level, COUNT(*) FROM level_profiles WHERE guild_id = ? AND present = 1 AND total_xp > 0
                    GROUP BY level ORDER BY level
                    """, guildId); ResultSet rows = query.executeQuery()) {
                while (rows.next()) counts.add(new LevelCount(rows.getInt(1), rows.getLong(2)));
            }
            return List.copyOf(counts);
        });
    }

    @Override
    public Profile adjust(long guildId, long actorId, long userId, Adjustment operation, long amount, String key, Instant now) {
        return write("adjust", connection -> {
            Profile previous = profile(connection, guildId, userId);
            long total = switch (operation) {
                case ADD -> Math.min(MAX_XP, previous.totalXp() + amount);
                case REMOVE -> Math.max(0, previous.totalXp() - amount);
                case SET -> amount;
                case RESET -> 0;
            };
            long at = now.toEpochMilli();
            int inserted = execute(connection, """
                    INSERT INTO level_xp_transactions(guild_id, user_id, event_key, source, occurred_at, amount)
                    VALUES (?, ?, ?, 'MANUAL', ?, ?) ON CONFLICT(guild_id, event_key) DO NOTHING
                    """, guildId, userId, "manual:" + key, at, total - previous.totalXp());
            if (inserted == 0) {
                return previous;
            }
            LevelSettings rules = settings(connection, guildId).settings();
            int level = rules.formula().levelFor(total);
            long text = operation == Adjustment.RESET ? 0 : previous.textXp();
            long voice = operation == Adjustment.RESET ? 0 : previous.voiceXp();
            long manual = total - text - voice;
            execute(connection, """
                    INSERT INTO level_profiles(guild_id, user_id, text_xp, voice_xp, manual_xp, level, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(guild_id, user_id) DO UPDATE SET
                        text_xp = excluded.text_xp, voice_xp = excluded.voice_xp, manual_xp = excluded.manual_xp,
                        level = excluded.level, updated_at = MAX(updated_at, excluded.updated_at)
                    """, guildId, userId, text, voice, manual, level, at, at);
            if (operation == Adjustment.RESET) {
                execute(connection, "DELETE FROM level_daily_stats WHERE guild_id = ? AND user_id = ?", guildId, userId);
                cancelNotices(connection, guildId, userId, now, NoticeReason.PROFILE_RESET);
                execute(connection, "DELETE FROM level_notification_outbox WHERE guild_id = ? AND user_id = ? AND kind = 'NOTIFICATION'", guildId, userId);
            }
            if (rules.enabled() && previous.present() && (previous.level() != level || operation == Adjustment.RESET)) {
                enqueueRoles(connection, guildId, userId, at);
            }
            audit(connection, guildId, actorId, "xp_" + operation.name().toLowerCase(java.util.Locale.ROOT), now,
                    userId + " " + previous.totalXp() + " → " + total);
            return new Profile(userId, text, voice, manual, level, previous.present());
        });
    }

    @Override
    public SettingsVersion resetGuild(long guildId, long actorId, long revision, String key, Instant now) {
        return write("resetGuild", connection -> {
            SettingsVersion version = settings(connection, guildId);
            int inserted = execute(connection, """
                    INSERT INTO level_xp_transactions(guild_id, user_id, event_key, source, occurred_at, amount)
                    VALUES (?, 0, ?, 'MANUAL', ?, 0) ON CONFLICT(guild_id, event_key) DO NOTHING
                    """, guildId, "reset:" + key, now.toEpochMilli());
            if (inserted == 0) return version;
            if (revision == 0 || revision != version.revision()) {
                throw new java.util.ConcurrentModificationException("Level settings changed");
            }
            execute(connection, """
                    UPDATE level_profiles SET text_xp = 0, voice_xp = 0, manual_xp = 0, level = 0,
                        last_text_xp_at = NULL, last_activity_at = NULL, updated_at = ? WHERE guild_id = ?
                    """, now.toEpochMilli(), guildId);
            execute(connection, "DELETE FROM level_daily_stats WHERE guild_id = ?", guildId);
            cancelNotices(connection, guildId, null, now, NoticeReason.PROFILE_RESET);
            execute(connection, "DELETE FROM level_notification_outbox WHERE guild_id = ?", guildId);
            execute(connection, "UPDATE level_settings SET revision = revision + 1 WHERE guild_id = ?", guildId);
            if (version.settings().enabled()) enqueueGuildRoles(connection, guildId, now.toEpochMilli());
            audit(connection, guildId, actorId, "xp_reset_all", now, "");
            return new SettingsVersion(version.settings(), revision + 1);
        });
    }

    @Override
    public List<Profile> profiles(long guildId, long afterId, int limit) {
        return read(connection -> {
            List<Profile> result = new ArrayList<>(limit);
            try (PreparedStatement query = prepare(connection, """
                    SELECT * FROM level_profiles WHERE guild_id = ? AND user_id > ? ORDER BY user_id LIMIT ?
                    """, guildId, afterId, limit); ResultSet rows = query.executeQuery()) {
                while (rows.next()) result.add(profile(rows, rows.getLong("user_id")));
            }
            return List.copyOf(result);
        });
    }

    @Override
    public List<Audit> audits(long guildId, long beforeId, int limit) {
        return read(connection -> {
            List<Audit> result = new ArrayList<>(limit);
            try (PreparedStatement query = prepare(connection, """
                    SELECT id, actor_id, action, occurred_at, detail FROM level_audit_logs
                    WHERE guild_id = ? AND id < ? ORDER BY id DESC LIMIT ?
                    """, guildId, beforeId, limit); ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    result.add(new Audit(rows.getLong(1), rows.getLong(2), rows.getString(3),
                            Instant.ofEpochMilli(rows.getLong(4)), rows.getString(5)));
                }
            }
            return List.copyOf(result);
        });
    }

    @Override
    public List<Reward> rewards(long guildId) {
        return read(connection -> rewards(connection, guildId));
    }

    private static List<Reward> rewards(Connection connection, long guildId) throws SQLException {
        List<Reward> result = new ArrayList<>();
        try (PreparedStatement query = prepare(connection, """
                SELECT level, role_id FROM level_rewards WHERE guild_id = ? ORDER BY level, role_id
                """, guildId); ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                result.add(new Reward(rows.getInt(1), rows.getLong(2)));
            }
        }
        return List.copyOf(result);
    }

    @Override
    public List<RewardRule> rewardRules(long guildId) {
        return read(connection -> {
            List<RewardRule> result = new ArrayList<>();
            try (PreparedStatement query = prepare(connection, """
                    SELECT level, role_id, rule_version, state, issue FROM level_rewards
                    WHERE guild_id = ? ORDER BY level, role_id
                    """, guildId); ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String issue = rows.getString(5);
                    result.add(new RewardRule(new Reward(rows.getInt(1), rows.getLong(2)), rows.getLong(3),
                            RewardState.valueOf(rows.getString(4)), issue == null ? null : RoleAssignmentReason.valueOf(issue)));
                }
            }
            return List.copyOf(result);
        });
    }

    @Override
    public List<Long> rewardGuilds(long afterId, int limit) {
        return read(connection -> {
            List<Long> result = new ArrayList<>();
            try (PreparedStatement query = prepare(connection, """
                    SELECT DISTINCT guild_id FROM level_rewards WHERE guild_id > ? ORDER BY guild_id LIMIT ?
                    """, afterId, limit); ResultSet rows = query.executeQuery()) {
                while (rows.next()) result.add(rows.getLong(1));
            }
            return List.copyOf(result);
        });
    }

    @Override
    public boolean updateRewardState(long guildId, long revision, RewardRule expected, RewardState state,
                                     RoleAssignmentReason reason, Instant now) {
        if (expected.state() == RewardState.DISABLED || expected.state() == state && expected.reason() == reason) return false;
        return write("updateRewardState", connection -> {
            if (settings(connection, guildId).revision() != revision) return false;
            int changed = execute(connection, """
                    UPDATE level_rewards SET state = ?, issue = ?
                    WHERE guild_id = ? AND role_id = ? AND rule_version = ? AND state = ? AND issue IS ?
                    """, state.name(), reason == null ? null : reason.name(), guildId, expected.reward().roleId(),
                    expected.version(), expected.state().name(), expected.reason() == null ? null : expected.reason().name());
            if (changed == 0) return false;
            if (state == RewardState.ACTIVE || state == RewardState.INVALID) {
                int resumed = execute(connection, """
                        UPDATE level_notification_outbox SET due_at = ?, attempts = 0, wait_flags = 0, generation = random()
                        WHERE guild_id = ? AND kind = 'ROLES' AND (wait_flags & ?) != 0 AND instr(waiting_rules, ?) > 0
                        """, now.toEpochMilli(), guildId, RewardWait.RULE.bit(), "," + expected.reward().roleId() + ",");
                if (resumed > 0) LOGGER.debug("LEVEL_REWARD_RECOVERY_QUEUED guildId={} roleId={} jobs={}",
                        guildId, expected.reward().roleId(), resumed);
            }
            return true;
        });
    }

    @Override
    public void updateReward(long guildId, long actorId, Reward reward, boolean add, Instant now) {
        updateReward(guildId, actorId, -1, List.of(), reward, add, now);
    }

    @Override
    public void updateReward(long guildId, long actorId, long revision, List<Reward> expected,
                             Reward reward, boolean add, Instant now) {
        write("updateReward", connection -> {
            if (revision >= 0 && (settings(connection, guildId).revision() != revision
                    || !rewards(connection, guildId).equals(expected))) {
                throw new java.util.ConcurrentModificationException("Level rewards changed");
            }
            if (add && scalar(connection, "SELECT COUNT(*) FROM level_rewards WHERE guild_id = ?", guildId) >= 100
                    && scalar(connection, "SELECT COUNT(*) FROM level_rewards WHERE guild_id = ? AND role_id = ?", guildId, reward.roleId()) == 0) {
                throw new IllegalArgumentException("Too many level rewards");
            }
            int changed = add ? execute(connection, """
                    INSERT INTO level_rewards(guild_id, role_id, level, rule_version) VALUES (?, ?, ?, random())
                    ON CONFLICT(guild_id, role_id) DO UPDATE SET level = excluded.level,
                        rule_version = excluded.rule_version,
                        state = CASE WHEN state = 'DISABLED' THEN state ELSE 'UNVERIFIED' END, issue = NULL
                    WHERE level != excluded.level
                    """, guildId, reward.roleId(), reward.level()) : execute(connection, """
                    DELETE FROM level_rewards WHERE guild_id = ? AND role_id = ? AND level = ?
                    """, guildId, reward.roleId(), reward.level());
            if (changed > 0) {
                if (add) execute(connection, "DELETE FROM level_reward_failures WHERE guild_id = ? AND role_id = ?",
                        guildId, reward.roleId());
                if (settings(connection, guildId).settings().enabled()) {
                    enqueueGuildRoles(connection, guildId, now.toEpochMilli());
                }
                audit(connection, guildId, actorId, add ? "reward_add" : "reward_remove", now,
                        reward.level() + " " + reward.roleId());
            }
            return null;
        });
    }

    @Override
    public void setRewardEnabled(long guildId, long actorId, long revision, RewardRule expected, boolean enabled, Instant now) {
        write("setRewardEnabled", connection -> {
            RewardState next = enabled ? RewardState.UNVERIFIED : RewardState.DISABLED;
            boolean wasEnabled = expected.state() != RewardState.DISABLED;
            if (settings(connection, guildId).revision() != revision || execute(connection, """
                    UPDATE level_rewards SET state = ?, issue = NULL, rule_version = random()
                    WHERE guild_id = ? AND role_id = ? AND rule_version = ? AND (state != 'DISABLED') = ?
                    """, next.name(), guildId, expected.reward().roleId(), expected.version(), wasEnabled) == 0) {
                throw new java.util.ConcurrentModificationException("Level reward changed");
            }
            execute(connection, "DELETE FROM level_reward_failures WHERE guild_id = ? AND role_id = ?",
                    guildId, expected.reward().roleId());
            // Supersede existing work only. Enabling a rule does not enqueue historical grants.
            execute(connection, """
                    UPDATE level_notification_outbox SET generation = random(), due_at = ?, attempts = 0, wait_flags = 0
                    WHERE guild_id = ? AND kind = 'ROLES' AND EXISTS (SELECT 1 FROM level_profiles profile
                        WHERE profile.guild_id = level_notification_outbox.guild_id
                            AND profile.user_id = level_notification_outbox.user_id AND profile.level >= ?)
                    """, now.toEpochMilli(), guildId, expected.reward().level());
            audit(connection, guildId, actorId, enabled ? "reward_enable" : "reward_disable", now,
                    Long.toString(expected.reward().roleId()));
            return null;
        });
    }

    @Override
    public void syncRoles(long guildId, long userId, Instant now) {
        write("syncRoles", connection -> {
            if (settings(connection, guildId).settings().enabled() && profile(connection, guildId, userId).present()) {
                enqueueRoles(connection, guildId, userId, now.toEpochMilli());
            }
            return null;
        });
    }

    @Override
    public Set<Long> managedRoles(long guildId, long userId) {
        return rewardGrants(guildId, userId, false);
    }

    @Override
    public Set<Long> pendingRoleGrants(long guildId, long userId) {
        return rewardGrants(guildId, userId, true);
    }

    private Set<Long> rewardGrants(long guildId, long userId, boolean pending) {
        return read(connection -> {
            Set<Long> result = new HashSet<>();
            try (PreparedStatement query = prepare(connection, """
                    SELECT role_id FROM level_reward_grants WHERE guild_id = ? AND user_id = ? AND pending_add = ?
                    """, guildId, userId, pending); ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    result.add(rows.getLong(1));
                }
            }
            return Set.copyOf(result);
        });
    }

    @Override
    public void roleGrant(long guildId, long userId, long roleId, boolean granted) {
        write("roleGrant", connection -> granted ? insertRoleGrant(connection, guildId, userId, roleId) : execute(connection, """
                DELETE FROM level_reward_grants WHERE guild_id = ? AND user_id = ? AND role_id = ?
                """, guildId, userId, roleId));
    }

    private static int insertRoleGrant(Connection connection, long guildId, long userId, long roleId) throws SQLException {
        return execute(connection, """
                INSERT INTO level_reward_grants (guild_id, user_id, role_id, pending_add) SELECT ?, ?, ?, 0 WHERE EXISTS (
                    SELECT 1 FROM level_profiles WHERE guild_id = ? AND user_id = ? AND present = 1)
                ON CONFLICT (guild_id, user_id, role_id) DO UPDATE SET pending_add = 0, intent_generation = NULL,
                    intent_rule_version = NULL, intent_revision = NULL, intent_notice_key = NULL WHERE pending_add = 1
                """, guildId, userId, roleId, guildId, userId);
    }

    @Override
    public boolean beginRoleGrant(Job job, long revision, RewardRule rule) {
        return write("beginRoleGrant", connection -> {
            if (!jobCurrent(connection, job) || settings(connection, job.guildId()).revision() != revision
                    || scalar(connection, """
                    SELECT EXISTS(SELECT 1 FROM level_rewards reward JOIN level_profiles profile USING(guild_id)
                        WHERE reward.guild_id = ? AND reward.role_id = ? AND reward.rule_version = ?
                            AND reward.state = 'ACTIVE' AND profile.user_id = ? AND profile.present = 1
                            AND reward.level <= profile.level)
                    """, job.guildId(), rule.reward().roleId(), rule.version(), job.userId()) == 0) return false;
            execute(connection, """
                    INSERT INTO level_reward_grants(guild_id, user_id, role_id, pending_add,
                        intent_generation, intent_rule_version, intent_revision, intent_notice_key) VALUES (?, ?, ?, 1, ?, ?, ?, ?)
                    ON CONFLICT DO UPDATE SET intent_generation = excluded.intent_generation,
                        intent_rule_version = excluded.intent_rule_version, intent_revision = excluded.intent_revision,
                        intent_notice_key = excluded.intent_notice_key
                    WHERE pending_add = 1
                    """, job.guildId(), job.userId(), rule.reward().roleId(), job.generation(), rule.version(), revision,
                    rewardNotice(connection, job, rule.reward().roleId()));
            return true;
        });
    }

    @Override
    public void discardRoleIntent(long guildId, long userId, long roleId) {
        write("discardRoleIntent", connection -> execute(connection, """
                DELETE FROM level_reward_grants WHERE guild_id = ? AND user_id = ? AND role_id = ? AND pending_add = 1
                """, guildId, userId, roleId));
    }

    @Override
    public String recordRewardGrant(Job job, long roleId) {
        return recordRewardGrant(job, roleId, -1);
    }

    @Override
    public String recordRewardGrant(Job job, long roleId, long revision) {
        return write("recordRewardGrant", connection -> {
            boolean current = jobCurrent(connection, job);
            String notice;
            if (revision < 0) {
                if (!current) return null;
                notice = rewardNotice(connection, job, roleId);
            } else {
                // An earlier generation may have applied the role while a newer level-up queued a new job.
                // Attribute the grant only to the notice captured before that external request.
                try (var query = prepare(connection, """
                        SELECT grants.intent_notice_key, grants.intent_revision, grants.intent_rule_version = reward.rule_version
                        FROM level_reward_grants grants LEFT JOIN level_rewards reward USING (guild_id, role_id)
                        WHERE grants.guild_id = ? AND grants.user_id = ? AND grants.role_id = ? AND grants.pending_add = 1
                            AND (? OR grants.intent_generation = ?)
                        """, job.guildId(), job.userId(), roleId, current, job.generation());
                     var row = query.executeQuery()) {
                    if (!row.next()) return null;
                    notice = row.getLong(2) == settings(connection, job.guildId()).revision() && row.getBoolean(3)
                            ? row.getString(1) : null;
                }
            }
            if (current && (revision < 0 || settings(connection, job.guildId()).revision() == revision)) {
                execute(connection, "DELETE FROM level_reward_failures WHERE guild_id = ? AND role_id = ? AND user_id = ?",
                        job.guildId(), roleId, job.userId());
            }
            if (insertRoleGrant(connection, job.guildId(), job.userId(), roleId) == 0 || notice == null) return null;
            int added = execute(connection, """
                    INSERT INTO level_notice_rewards (guild_id, job_key, role_id)
                    SELECT guild_id, job_key, ? FROM level_notification_outbox
                    WHERE guild_id = ? AND user_id = ? AND job_key = ? AND kind = 'NOTIFICATION'
                    ON CONFLICT DO NOTHING
                    """, roleId, job.guildId(), job.userId(), notice);
            return added == 0 ? null : notice;
        });
    }

    private static String rewardNotice(Connection connection, Job job, long roleId) throws SQLException {
        try (var query = prepare(connection, """
                SELECT notice.job_key FROM level_notification_outbox notice JOIN level_rewards reward USING(guild_id)
                WHERE notice.guild_id = ? AND notice.user_id = ? AND notice.kind = 'NOTIFICATION'
                    AND reward.role_id = ? AND reward.level > notice.old_level AND reward.level <= notice.level
                ORDER BY notice.level, notice.due_at, notice.job_key LIMIT 1
                """, job.guildId(), job.userId(), roleId); var row = query.executeQuery()) {
            return row.next() ? row.getString(1) : null;
        }
    }

    @Override
    public void recordRewardFailure(Job job, long roleId, RoleAssignmentReason reason) {
        write("recordRewardFailure", connection -> execute(connection, """
                INSERT INTO level_reward_failures (guild_id, role_id, user_id, reason)
                SELECT reward.guild_id, reward.role_id, pending.user_id, ?
                FROM level_rewards reward JOIN level_notification_outbox pending USING (guild_id)
                WHERE reward.guild_id = ? AND reward.role_id = ? AND pending.job_key = ?
                    AND pending.generation = ? AND pending.attempts = ?
                ON CONFLICT (guild_id, role_id) DO UPDATE SET user_id = excluded.user_id, reason = excluded.reason
                """, reason.name(), job.guildId(), roleId, job.key(), job.generation(), job.attempts()));
    }

    @Override
    public Map<Long, RoleAssignmentReason> rewardFailures(long guildId) {
        return read(connection -> {
            Map<Long, RoleAssignmentReason> result = new HashMap<>();
            try (PreparedStatement query = prepare(connection, """
                    SELECT role_id, reason FROM level_reward_failures WHERE guild_id = ?
                    """, guildId); ResultSet rows = query.executeQuery()) {
                while (rows.next()) result.put(rows.getLong(1), RoleAssignmentReason.valueOf(rows.getString(2)));
            }
            return Map.copyOf(result);
        });
    }

    @Override
    public Set<Long> notificationRewards(Job job) {
        return read(connection -> {
            Set<Long> result = new HashSet<>();
            try (PreparedStatement query = prepare(connection, """
                    SELECT role_id FROM level_notice_rewards WHERE guild_id = ? AND job_key = ?
                    """, job.guildId(), job.key()); ResultSet rows = query.executeQuery()) {
                while (rows.next()) result.add(rows.getLong(1));
            }
            return Set.copyOf(result);
        });
    }

    @Override
    public List<NoticeResult> recentNotices(long guildId) {
        return read(connection -> {
            List<NoticeResult> result = new ArrayList<>();
            try (PreparedStatement query = prepare(connection, """
                    SELECT result.*, pending.reward_reason FROM level_notice_results result
                    LEFT JOIN level_notification_outbox pending ON pending.guild_id = result.guild_id
                        AND pending.job_key = result.event_id
                        AND EXISTS (SELECT 1 FROM level_delivery_settings settings WHERE settings.guild_id = result.guild_id
                            AND settings.notice_when = 'REWARD' AND settings.destination != 'OFF')
                        AND NOT EXISTS (SELECT 1 FROM level_notice_rewards grant WHERE grant.guild_id = result.guild_id
                            AND grant.job_key = result.event_id)
                    WHERE result.guild_id = ? ORDER BY updated_at DESC, id DESC LIMIT 20
                    """, guildId); ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String reason = rows.getString("reason");
                    if (NoticeReason.REWARD_PENDING.name().equals(rows.getString("reward_reason"))
                            && NoticeStatus.QUEUED.name().equals(rows.getString("status"))) reason = NoticeReason.REWARD_PENDING.name();
                    result.add(new NoticeResult(guildId, rows.getString("event_id"), rows.getLong("user_id"),
                            rows.getLong("channel_id"), rows.getInt("old_level"), rows.getInt("new_level"),
                            Instant.ofEpochMilli(rows.getLong("updated_at")), NoticeStatus.valueOf(rows.getString("status")),
                            "DM_CLOSED".equals(reason) ? NoticeReason.DISCORD_ERROR : NoticeReason.valueOf(reason)));
                }
            }
            return List.copyOf(result);
        });
    }

    @Override
    public List<Job> pendingJobs(Instant now, int limit) {
        return pendingJobs(now, limit, null, Set.of(), 0);
    }

    @Override
    public List<Job> pendingJobs(Instant now, int limit, JobKind kind, Set<Long> busyGuilds, long afterGuildId) {
        String excluded = busyGuilds.isEmpty() ? "" : " AND pending.guild_id NOT IN ("
                + String.join(",", java.util.Collections.nCopies(busyGuilds.size(), "?")) + ")";
        List<Object> arguments = new ArrayList<>();
        arguments.add(now.toEpochMilli());
        if (kind != null) arguments.add(kind.name());
        arguments.addAll(busyGuilds);
        if (kind != null) arguments.add(afterGuildId);
        arguments.add(limit);
        String order = kind == null ? "" : "guild_order, guild_id <= ?, guild_id, ";
        return read(connection -> {
            List<Job> result = new ArrayList<>(limit);
            String ready = """
                    SELECT pending.*, ROW_NUMBER() OVER (PARTITION BY guild_id ORDER BY due_at, level, job_key) AS guild_order
                    FROM level_notification_outbox pending WHERE due_at <= ? AND wait_flags = 0
                    """;
            String rewardDependency = """
                     AND (pending.kind = 'ROLES' OR NOT EXISTS (
                        SELECT 1 FROM level_notification_outbox roles WHERE roles.guild_id = pending.guild_id
                            AND roles.job_key = 'roles:' || pending.user_id AND roles.wait_flags = 0
                            AND EXISTS (
                                SELECT 1 FROM level_delivery_settings settings WHERE settings.guild_id = pending.guild_id
                                    AND settings.notice_when = 'REWARD' AND settings.destination != 'OFF')
                            AND EXISTS (SELECT 1 FROM level_rewards reward WHERE reward.guild_id = pending.guild_id
                                AND reward.level > pending.old_level AND reward.level <= pending.level
                                AND reward.state NOT IN ('INVALID', 'DISABLED'))
                            AND NOT EXISTS (SELECT 1 FROM level_notice_rewards grant
                                WHERE grant.guild_id = pending.guild_id AND grant.job_key = pending.job_key)))
                    """;
            String sql = "SELECT * FROM (" + ready + (kind == null ? "" : " AND pending.kind = ?")
                    + excluded + rewardDependency + ") ORDER BY " + order + "due_at, kind DESC, guild_id, level, job_key LIMIT ?";
            try (PreparedStatement query = prepare(connection, sql, arguments.toArray()); ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    result.add(new Job(rows.getLong("guild_id"), rows.getLong("user_id"), rows.getString("job_key"),
                            JobKind.valueOf(rows.getString("kind")), rows.getLong("generation"), rows.getInt("attempts"),
                            rows.getLong("channel_id"), rows.getInt("old_level"), rows.getInt("level"), rows.getLong("xp"),
                            Instant.ofEpochMilli(rows.getLong("due_at"))));
                }
            }
            return List.copyOf(result);
        });
    }

    @Override
    public OutboxCounts outboxCounts() {
        return read(connection -> {
            try (var query = connection.createStatement(); var rows = query.executeQuery("""
                    SELECT COUNT(*), COALESCE(SUM(wait_flags != 0), 0) FROM level_notification_outbox
                    """)) {
                rows.next();
                return new OutboxCounts(rows.getLong(1) - rows.getLong(2), rows.getLong(2));
            }
        });
    }

    @Override
    public NoticeReason notificationRewardReason(Job job) {
        return read(connection -> {
            try (PreparedStatement query = prepare(connection, """
                    SELECT reward_reason FROM level_notification_outbox WHERE guild_id = ? AND job_key = ?
                    """, job.guildId(), job.key()); ResultSet rows = query.executeQuery()) {
                if (rows.next() && rows.getString(1) != null) {
                    NoticeReason reason = NoticeReason.valueOf(rows.getString(1));
                    return reason == NoticeReason.REWARD_PENDING ? NoticeReason.REWARD_FAILED : reason;
                }
            }
            boolean invalid = scalar(connection, """
                    SELECT EXISTS(SELECT 1 FROM level_rewards WHERE guild_id = ? AND level > ? AND level <= ?
                        AND state IN ('INVALID', 'DISABLED'))
                    """, job.guildId(), job.oldLevel(), job.level()) != 0;
            return invalid ? NoticeReason.REWARD_INVALID : NoticeReason.NO_REWARD;
        });
    }

    @Override
    public void resumeRoles(long guildId, Long userId, int waitFlags, Instant now) {
        int changed = write("resumeRoles", connection -> resumeRoles(connection, guildId, userId, waitFlags, now));
        if (changed > 0) LOGGER.debug("LEVEL_REWARD_RECOVERY_QUEUED guildId={} userId={} jobs={}", guildId, userId, changed);
    }

    private static int resumeRoles(Connection connection, long guildId, Long userId, int waitFlags, Instant now)
            throws SQLException {
        return execute(connection, """
                UPDATE level_notification_outbox SET due_at = ?, attempts = 0, wait_flags = 0, generation = random()
                WHERE guild_id = ? AND kind = 'ROLES' AND (wait_flags & ?) != 0 AND (? IS NULL OR user_id = ?)
                """, now.toEpochMilli(), guildId, waitFlags, userId, userId);
    }

    @Override
    public boolean finishRoles(Job job, long revision, Instant retryAt, int waitFlags,
                               Set<Long> waitingRules, Map<Long, NoticeReason> outcomes, Instant now) {
        return write("finishRoles", connection -> {
            if (!jobCurrent(connection, job) || settings(connection, job.guildId()).revision() != revision) return false;
            for (var entry : outcomes.entrySet()) {
                execute(connection, """
                        UPDATE level_notification_outbox AS notice SET reward_reason = ?
                        WHERE guild_id = ? AND user_id = ? AND kind = 'NOTIFICATION' AND EXISTS (
                            SELECT 1 FROM level_rewards reward WHERE reward.guild_id = notice.guild_id
                                AND (reward.role_id = ? OR ? = 0) AND reward.level > notice.old_level AND reward.level <= notice.level)
                            AND ? >= CASE reward_reason WHEN 'REWARD_PERMISSION_BLOCKED' THEN 4
                                WHEN 'REWARD_FAILED' THEN 3 WHEN 'REWARD_INVALID' THEN 2
                                WHEN 'REWARD_ALREADY_GRANTED' THEN 1 ELSE 0 END
                        """, entry.getValue().name(), job.guildId(), job.userId(), entry.getKey(), entry.getKey(),
                        switch (entry.getValue()) {
                            case REWARD_PERMISSION_BLOCKED -> 4;
                            case REWARD_FAILED -> 3;
                            case REWARD_INVALID -> 2;
                            case REWARD_ALREADY_GRANTED -> 1;
                            default -> 0;
                        });
            }
            if (retryAt == null && waitFlags == 0) {
                execute(connection, "DELETE FROM level_notification_outbox WHERE guild_id = ? AND job_key = ?", job.guildId(), job.key());
            } else {
                execute(connection, """
                        UPDATE level_notification_outbox SET attempts = attempts + 1, due_at = ?, wait_flags = ?, waiting_rules = ?
                        WHERE guild_id = ? AND job_key = ?
                        """, (retryAt == null ? now : retryAt).toEpochMilli(), retryAt != null ? 0 : waitFlags,
                        waitingRules.stream().map(String::valueOf).collect(Collectors.joining(",", ",", ",")),
                        job.guildId(), job.key());
            }
            return true;
        });
    }

    @Override
    public boolean jobCurrent(Job job) {
        return read(connection -> jobCurrent(connection, job));
    }

    private static boolean jobCurrent(Connection connection, Job job) throws SQLException {
        return scalar(connection, """
                SELECT EXISTS(SELECT 1 FROM level_notification_outbox
                    WHERE guild_id = ? AND job_key = ? AND generation = ? AND attempts = ? AND wait_flags = 0)
                """, job.guildId(), job.key(), job.generation(), job.attempts()) != 0;
    }

    @Override
    public boolean finishJob(Job job, Instant retryAt, NoticeResult result) {
        boolean changed = write("finishJob", connection -> {
            int updated = retryAt == null ? execute(connection, """
                    DELETE FROM level_notification_outbox
                    WHERE guild_id = ? AND job_key = ? AND generation = ? AND attempts = ?
                    """, job.guildId(), job.key(), job.generation(), job.attempts()) : execute(connection, """
                    UPDATE level_notification_outbox SET attempts = attempts + 1, due_at = ?
                    WHERE guild_id = ? AND job_key = ? AND generation = ? AND attempts = ?
                    """, retryAt.toEpochMilli(), job.guildId(), job.key(), job.generation(), job.attempts());
            if (updated != 0 && result != null) saveNoticeResult(connection, result);
            return updated != 0;
        });
        if (changed && result != null) logNotice(result);
        return changed;
    }

    private static void saveNoticeResult(Connection connection, NoticeResult result) throws SQLException {
        execute(connection, """
                INSERT INTO level_notice_results (guild_id, event_id, user_id, channel_id, old_level, new_level,
                    updated_at, status, reason) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(guild_id, event_id) DO UPDATE SET channel_id=excluded.channel_id,
                    updated_at=excluded.updated_at, status=excluded.status, reason=excluded.reason
                """, result.guildId(), result.eventId(), result.userId(), result.channelId(), result.oldLevel(),
                result.newLevel(), result.at().toEpochMilli(), result.status().name(), result.reason().name());
        execute(connection, """
                DELETE FROM level_notice_results WHERE id IN (
                    SELECT id FROM level_notice_results WHERE guild_id = ?
                    ORDER BY updated_at DESC, id DESC LIMIT -1 OFFSET 40)
                """, result.guildId());
    }

    private static void cancelNotices(Connection connection, long guildId, Long userId, Instant now, NoticeReason reason)
            throws SQLException {
        execute(connection, """
                UPDATE level_notice_results SET status = 'SKIPPED', reason = ?, updated_at = ?
                WHERE guild_id = ? AND (? IS NULL OR user_id = ?)
                    AND status IN ('QUEUED', 'RETRY')
                """, reason.name(), now.toEpochMilli(), guildId, userId, userId);
    }

    private static void logNotice(NoticeResult result) {
        boolean abnormalSkip = result.status() == NoticeStatus.SKIPPED && switch (result.reason()) {
            case GUILD_UNAVAILABLE, CHANNEL_MISSING, UNSUPPORTED_CHANNEL, CANNOT_SEND, MISSING_EMBED_PERMISSION,
                    DISCORD_PERMISSION, TIMEOUT, DISCORD_ERROR, ROLE_UNAVAILABLE, REWARD_INVALID,
                    REWARD_PERMISSION_BLOCKED, REWARD_FAILED -> true;
            default -> false;
        };
        var log = abnormalSkip || result.status() == NoticeStatus.FAILED || result.status() == NoticeStatus.RETRY
                ? LOGGER.atWarn() : LOGGER.atDebug();
        log.log("LEVEL_NOTIFICATION_{} guildId={} userId={} channelId={} oldLevel={} newLevel={} eventId={} reason={}",
                result.status(), result.guildId(), result.userId(), result.channelId(), result.oldLevel(), result.newLevel(),
                result.eventId(), result.reason());
    }

    private static void enqueueRoles(Connection connection, long guildId, long userId, long at) throws SQLException {
        enqueueRoles(connection, guildId, userId, at, 0, 0, 0, 0);
    }

    private static void enqueueRoles(Connection connection, long guildId, long userId, long at, long channelId,
                                     int oldLevel, int level, long xp) throws SQLException {
        execute(connection, """
                INSERT INTO level_notification_outbox
                    (guild_id, job_key, user_id, kind, generation, attempts, due_at, channel_id, old_level, level, xp)
                VALUES (?, ?, ?, 'ROLES', random(), 0, ?, ?, ?, ?, ?)
                ON CONFLICT(guild_id, job_key) DO UPDATE SET generation = excluded.generation, attempts = 0,
                    due_at = MIN(due_at, excluded.due_at), channel_id = excluded.channel_id,
                    old_level = excluded.old_level, level = excluded.level, xp = excluded.xp, wait_flags = 0
                """, guildId, "roles:" + userId, userId, at, channelId, oldLevel, level, xp);
    }

    private static void enqueueGuildRoles(Connection connection, long guildId, long at) throws SQLException {
        execute(connection, """
                INSERT INTO level_notification_outbox
                    (guild_id, job_key, user_id, kind, generation, attempts, due_at, channel_id, old_level, level, xp)
                    SELECT guild_id, 'roles:' || user_id, user_id, 'ROLES', random(), 0, ?, 0, 0, 0, 0 FROM level_profiles
                    WHERE guild_id = ? AND present = 1 AND (EXISTS (
                        SELECT 1 FROM level_rewards reward WHERE reward.guild_id = level_profiles.guild_id
                            AND reward.level <= level_profiles.level AND reward.state NOT IN ('INVALID', 'DISABLED')) OR EXISTS (
                        SELECT 1 FROM level_reward_grants grants WHERE grants.guild_id = level_profiles.guild_id
                            AND grants.user_id = level_profiles.user_id))
                ON CONFLICT(guild_id, job_key) DO UPDATE SET generation = excluded.generation, attempts = 0,
                    due_at = MIN(due_at, excluded.due_at), wait_flags = 0
                """, at, guildId);
    }

    private static void audit(Connection connection, long guildId, long actorId, String action, Instant now, String detail)
            throws SQLException {
        execute(connection, "INSERT INTO level_audit_logs(guild_id, actor_id, action, occurred_at, detail) VALUES (?, ?, ?, ?, ?)",
                guildId, actorId, action, now.toEpochMilli(), detail);
    }

    private static Profile profile(Connection connection, long guildId, long userId) throws SQLException {
        try (PreparedStatement query = prepare(connection, "SELECT * FROM level_profiles WHERE guild_id = ? AND user_id = ?",
                guildId, userId); ResultSet row = query.executeQuery()) {
            return row.next() ? profile(row, userId) : new Profile(userId, 0, 0, 0, 0, true);
        }
    }

    private static Profile profile(ResultSet row, long userId) throws SQLException {
        return new Profile(userId, row.getLong("text_xp"), row.getLong("voice_xp"), row.getLong("manual_xp"),
                row.getInt("level"), row.getBoolean("present"));
    }

    private static String xpColumn(Ranking ranking) {
        return switch (ranking) {
            case TOTAL -> "total_xp";
            case TEXT -> "text_xp";
            case VOICE -> "voice_xp";
        };
    }

    private static Set<Long> ids(String value) {
        return value.isEmpty() ? Set.of() : Arrays.stream(value.split(",")).map(Long::parseLong).collect(Collectors.toUnmodifiableSet());
    }

    private static String joinIds(Set<Long> ids) {
        return ids.stream().sorted().map(String::valueOf).collect(Collectors.joining(","));
    }

    private static long scalar(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement query = prepare(connection, sql, parameters); ResultSet row = query.executeQuery()) {
            return row.next() ? row.getLong(1) : 0;
        }
    }

    private static int execute(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, parameters)) {
            return statement.executeUpdate();
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... parameters) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            return statement;
        } catch (SQLException failure) {
            statement.close();
            throw failure;
        }
    }

    private <T> T read(SqlWork<T> work) {
        return transaction("BEGIN", work);
    }

    private <T> T write(String operation, SqliteDatabase.Work<T> work) {
        try {
            return database.write("leveling", operation, SqliteDatabase.Priority.CRITICAL, work);
        } catch (SQLException failure) {
            throw new IllegalStateException("Leveling database operation failed", failure);
        }
    }

    private <T> T transaction(String begin, SqlWork<T> work) {
        try (Connection connection = database.open(); Statement transaction = connection.createStatement()) {
            transaction.execute(begin);
            try {
                T result = work.run(connection);
                transaction.execute("COMMIT");
                return result;
            } catch (SQLException | RuntimeException failure) {
                try {
                    transaction.execute("ROLLBACK");
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Leveling database operation failed", failure);
        }
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection connection) throws SQLException;
    }
}

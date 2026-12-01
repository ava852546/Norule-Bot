package com.norule.musicbot.storage.sqlite;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine.Change;
import com.norule.musicbot.service.selfrole.SelfRoleRepository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public final class SelfRoleSqliteRepository implements SelfRoleRepository {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long DAY = TimeUnit.DAYS.toMillis(1);
    private final SqliteDatabase database;

    public SelfRoleSqliteRepository(SqliteDatabase database) {
        this.database = database;
        database.initializeSchema("""
                CREATE TABLE IF NOT EXISTS self_role_schema (version INTEGER PRIMARY KEY)
                """);
        transaction(connection -> {
            if (!query(connection, "SELECT version FROM self_role_schema WHERE version=1", rs -> rs.getInt(1)).isEmpty()) return null;
            try (var ddl = connection.createStatement()) {
                ddl.execute("""
                        CREATE TABLE self_role_settings (
                          guild TEXT PRIMARY KEY, retention INTEGER NOT NULL, payload TEXT NOT NULL
                        )
                        """);
                ddl.execute("""
                        CREATE TABLE self_role_panels (
                          guild TEXT NOT NULL, id TEXT NOT NULL, version INTEGER NOT NULL, payload TEXT NOT NULL,
                          PRIMARY KEY (guild, id)
                        )
                        """);
                ddl.execute("""
                        CREATE TABLE self_role_panel_items (
                          guild TEXT NOT NULL, panel TEXT NOT NULL, role TEXT NOT NULL, position INTEGER NOT NULL,
                          payload TEXT NOT NULL, PRIMARY KEY(guild, panel, role),
                          FOREIGN KEY(guild, panel) REFERENCES self_role_panels(guild, id) ON DELETE CASCADE
                        )
                        """);
                ddl.execute("""
                        CREATE TABLE self_role_groups (
                          guild TEXT NOT NULL, id TEXT NOT NULL, position INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(guild, id),
                          FOREIGN KEY(guild) REFERENCES self_role_settings(guild) ON DELETE CASCADE
                        )
                        """);
                ddl.execute("""
                        CREATE TABLE self_role_group_members (
                          guild TEXT NOT NULL, group_id TEXT NOT NULL, role TEXT NOT NULL, PRIMARY KEY(guild, group_id, role),
                          FOREIGN KEY(guild, group_id) REFERENCES self_role_groups(guild, id) ON DELETE CASCADE
                        )
                        """);
                ddl.execute("""
                        CREATE TABLE self_role_rules (
                          guild TEXT NOT NULL, role TEXT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(guild, role),
                          FOREIGN KEY(guild) REFERENCES self_role_settings(guild) ON DELETE CASCADE
                        )
                        """);
                ddl.execute("""
                        CREATE TABLE self_role_assignments (
                          guild TEXT NOT NULL, member TEXT NOT NULL, role TEXT NOT NULL, assigned_at INTEGER NOT NULL,
                          PRIMARY KEY(guild, member, role)
                        )
                        """);
                ddl.execute("""
                        CREATE TABLE self_role_operations (
                          guild TEXT NOT NULL, id TEXT NOT NULL, member TEXT NOT NULL, started_at INTEGER NOT NULL, payload TEXT NOT NULL,
                          finished INTEGER NOT NULL DEFAULT 0, check_after INTEGER NOT NULL, PRIMARY KEY(guild, id)
                        )
                        """);
                ddl.execute("CREATE INDEX self_role_pending ON self_role_operations(finished, check_after)");
                ddl.execute("CREATE INDEX self_role_member_pending ON self_role_operations(guild, member, finished)");
                ddl.execute("""
                        CREATE TABLE self_role_audit_logs (
                          guild TEXT NOT NULL, operation TEXT NOT NULL, member TEXT NOT NULL, panel TEXT NOT NULL,
                          role TEXT NOT NULL, added INTEGER NOT NULL, at INTEGER NOT NULL,
                          PRIMARY KEY(guild, operation, role)
                        )
                        """);
                ddl.execute("CREATE INDEX self_role_audit_guild_time ON self_role_audit_logs(guild, at DESC)");
                ddl.execute("INSERT INTO self_role_schema(version) VALUES(1)");
            }
            return null;
        });
        database.initializeSchema("""
                CREATE TABLE IF NOT EXISTS self_role_panel_lifecycle (
                  guild TEXT NOT NULL, panel TEXT NOT NULL, next_attempt INTEGER NOT NULL, payload TEXT NOT NULL,
                  PRIMARY KEY(guild, panel),
                  FOREIGN KEY(guild, panel) REFERENCES self_role_panels(guild, id) ON DELETE CASCADE
                )
                """, """
                CREATE INDEX IF NOT EXISTS self_role_panel_cleanup_due ON self_role_panel_lifecycle(next_attempt)
                """);
    }

    @Override
    public List<Panel> panels(String guild) {
        try (Connection c = open()) {
            var panels = query(c, "SELECT payload FROM self_role_panels WHERE guild=? ORDER BY id",
                    rs -> decode(rs.getString(1), Panel.class), guild);
            var items = new java.util.HashMap<String, List<Item>>();
            query(c, "SELECT panel,payload FROM self_role_panel_items WHERE guild=? ORDER BY panel,position", rs -> {
                items.computeIfAbsent(rs.getString(1), ignored -> new ArrayList<>()).add(decode(rs.getString(2), Item.class));
                return Boolean.TRUE;
            }, guild);
            return panels.stream().map(panel -> panel.configured(panel.id(), panel.name(), panel.enabled(),
                    items.getOrDefault(panel.id(), List.of()))).toList();
        } catch (SQLException failure) {
            throw new IllegalStateException("Self-role panel read failed", failure);
        }
    }

    @Override
    public Settings settings(String guild) {
        try (Connection c = open()) {
            var stored = query(c, "SELECT payload FROM self_role_settings WHERE guild=?",
                    rs -> decode(rs.getString(1), Settings.class), guild);
            if (stored.isEmpty()) return Settings.defaults();
            Settings base = stored.getFirst();
            var groups = query(c, "SELECT payload FROM self_role_groups WHERE guild=? ORDER BY position",
                    rs -> decode(rs.getString(1), Group.class), guild);
            var rules = query(c, "SELECT payload FROM self_role_rules WHERE guild=? ORDER BY role",
                    rs -> decode(rs.getString(1), Rule.class), guild);
            return new Settings(base.revision(), base.globalLimit(), base.retentionDays(), base.removeUnqualified(),
                    groups, rules, base.cooldownSeconds());
        } catch (SQLException failure) {
            throw new IllegalStateException("Self-role settings read failed", failure);
        }
    }

    @Override
    public void savePanel(String guild, Panel panel) {
        savePanel(guild, panel, null);
    }

    @Override
    public void savePanel(String guild, Panel panel, PanelLifecycle lifecycle) {
        transaction(c -> {
            execute(c, """
                    INSERT INTO self_role_panels(guild,id,version,payload) VALUES(?,?,?,?)
                    ON CONFLICT(guild,id) DO UPDATE SET version=excluded.version,payload=excluded.payload
                    """, guild, panel.id(), panel.version(),
                    encode(panel.configured(panel.id(), panel.name(), panel.enabled(), List.of())));
            execute(c, "DELETE FROM self_role_panel_items WHERE guild=? AND panel=?", guild, panel.id());
            int position = 0;
            for (Item item : panel.items()) {
                execute(c, "INSERT INTO self_role_panel_items VALUES(?,?,?,?,?)",
                        guild, panel.id(), item.roleId(), position++, encode(item));
            }
            if (lifecycle != null) saveLifecycle(c, guild, panel.id(), lifecycle);
            return null;
        });
    }

    @Override
    public Map<String, PanelLifecycle> panelLifecycles(String guild) {
        var lifecycles = new HashMap<String, PanelLifecycle>();
        read("SELECT panel,payload FROM self_role_panel_lifecycle WHERE guild=?", rs -> {
            lifecycles.put(rs.getString(1), decode(rs.getString(2), PanelLifecycle.class));
            return Boolean.TRUE;
        }, guild);
        return Map.copyOf(lifecycles);
    }

    @Override
    public void savePanelLifecycle(String guild, String panel, PanelLifecycle lifecycle) {
        transaction(c -> {
            saveLifecycle(c, guild, panel, lifecycle);
            return null;
        });
    }

    private static void saveLifecycle(Connection c, String guild, String panel, PanelLifecycle lifecycle)
            throws SQLException {
        if (lifecycle.equals(PanelLifecycle.initial())) {
            execute(c, "DELETE FROM self_role_panel_lifecycle WHERE guild=? AND panel=?", guild, panel);
            return;
        }
        execute(c, """
                INSERT INTO self_role_panel_lifecycle(guild,panel,next_attempt,payload) VALUES(?,?,?,?)
                ON CONFLICT(guild,panel) DO UPDATE SET next_attempt=excluded.next_attempt,payload=excluded.payload
                """, guild, panel, lifecycle.nextAttempt(), encode(lifecycle));
    }

    @Override
    public List<PanelWork> duePanelCleanup(long now, int limit) {
        return read("""
                SELECT guild,panel FROM self_role_panel_lifecycle WHERE next_attempt<=?
                ORDER BY next_attempt,guild,panel LIMIT ?
                """, rs -> new PanelWork(rs.getString(1), rs.getString(2)), now, limit);
    }

    @Override
    public void deletePanel(String guild, String panel) {
        transaction(c -> execute(c, "DELETE FROM self_role_panels WHERE guild=? AND id=?", guild, panel));
    }

    @Override
    public void saveSettings(String guild, Settings settings) {
        transaction(c -> {
            execute(c, """
                    INSERT INTO self_role_settings(guild,retention,payload) VALUES(?,?,?)
                    ON CONFLICT(guild) DO UPDATE SET retention=excluded.retention,payload=excluded.payload
                    """, guild, settings.retentionDays(), encode(new Settings(settings.revision(), settings.globalLimit(),
                    settings.retentionDays(), settings.removeUnqualified(), List.of(), List.of(), settings.cooldownSeconds())));
            execute(c, "DELETE FROM self_role_groups WHERE guild=?", guild);
            execute(c, "DELETE FROM self_role_rules WHERE guild=?", guild);
            int position = 0;
            for (Group group : settings.groups()) {
                execute(c, "INSERT INTO self_role_groups VALUES(?,?,?,?)", guild, group.id(), position++, encode(group));
                for (String role : group.roleIds()) {
                    execute(c, "INSERT INTO self_role_group_members VALUES(?,?,?)", guild, group.id(), role);
                }
            }
            for (Rule rule : settings.rules()) {
                execute(c, "INSERT INTO self_role_rules VALUES(?,?,?)", guild, rule.roleId(), encode(rule));
            }
            return null;
        });
    }

    @Override
    public boolean begin(Operation operation) {
        return transaction(c -> execute(c, """
                INSERT OR IGNORE INTO self_role_operations(guild,id,member,started_at,payload,check_after) VALUES(?,?,?,?,?,?)
                """, operation.guildId(), operation.id(), operation.memberId(), operation.startedAt(), encode(operation),
                operation.startedAt() + 60_000)) == 1;
    }

    @Override
    public boolean hasPending(String guild, String member) {
        return !read("SELECT 1 FROM self_role_operations WHERE guild=? AND member=? AND finished=0 LIMIT 1",
                rs -> rs.getInt(1), guild, member).isEmpty();
    }

    @Override
    public void finish(Operation operation, Set<String> actual) {
        transaction(c -> {
            int state = actual.containsAll(operation.change().add())
                    && operation.change().remove().stream().noneMatch(actual::contains) ? 1 : 2;
            if (execute(c, "UPDATE self_role_operations SET finished=? WHERE guild=? AND id=? AND finished=0",
                    state, operation.guildId(), operation.id()) == 0) return null;
            for (String role : operation.change().add()) {
                if (actual.contains(role)) record(c, operation, role, true);
            }
            for (String role : operation.change().remove()) {
                if (!actual.contains(role)) record(c, operation, role, false);
            }
            return null;
        });
    }

    private static void record(Connection c, Operation op, String role, boolean add) throws SQLException {
        if (add) {
            execute(c, "INSERT OR REPLACE INTO self_role_assignments VALUES(?,?,?,?)",
                    op.guildId(), op.memberId(), role, op.startedAt());
        } else {
            execute(c, "DELETE FROM self_role_assignments WHERE guild=? AND member=? AND role=?",
                    op.guildId(), op.memberId(), role);
        }
        execute(c, "INSERT INTO self_role_audit_logs VALUES(?,?,?,?,?,?,?)",
                op.guildId(), op.id(), op.memberId(), op.panel(), role, add ? 1 : 0, op.startedAt());
    }

    @Override
    public List<Operation> pending(String guild, int limit) {
        return read("SELECT payload FROM self_role_operations WHERE guild=? AND finished=0 ORDER BY started_at LIMIT ?",
                rs -> decode(rs.getString(1), Operation.class), guild, limit);
    }

    @Override
    public List<Operation> due(long now, int limit) {
        return read("SELECT payload FROM self_role_operations WHERE finished=0 AND check_after<=? ORDER BY check_after LIMIT ?",
                rs -> decode(rs.getString(1), Operation.class), now, limit);
    }

    @Override
    public void defer(Operation operation, long until) {
        transaction(c -> execute(c, "UPDATE self_role_operations SET check_after=? WHERE guild=? AND id=? AND finished=0",
                until, operation.guildId(), operation.id()));
    }

    @Override
    public List<Audit> audit(String guild, String member, String role, long since, int limit) {
        return read("""
                SELECT member,panel,role,added,at FROM self_role_audit_logs
                WHERE guild=? AND at>=? AND (?='' OR member=?) AND (?='' OR role=?)
                ORDER BY at DESC LIMIT ?
                """, rs -> new Audit(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getLong(5)),
                guild, since, member, member, role, role, limit);
    }

    @Override
    public Totals totals(String guild, long since) {
        return read("""
                SELECT COALESCE(SUM(added),0), COALESCE(SUM(1-added),0)
                FROM self_role_audit_logs WHERE guild=? AND at>=?
                """, rs -> new Totals(rs.getLong(1), rs.getLong(2)), guild, since).getFirst();
    }

    @Override
    public void prune(long now) {
        transaction(c -> {
            execute(c, """
                    DELETE FROM self_role_audit_logs AS log
                    WHERE log.at < ? - ? * COALESCE((SELECT retention FROM self_role_settings s WHERE s.guild=log.guild),90)
                    """, now, DAY);
            execute(c, "DELETE FROM self_role_operations WHERE started_at < ? AND finished<>0", now - 7 * DAY);
            execute(c, "DELETE FROM self_role_assignments WHERE assigned_at < ?", now - 365 * DAY);
            return null;
        });
    }

    private Connection open() throws SQLException {
        Connection c = database.open();
        try (var setup = c.createStatement()) {
            setup.execute("PRAGMA foreign_keys=ON");
            setup.execute("PRAGMA busy_timeout=1500");
            return c;
        } catch (SQLException failure) {
            c.close();
            throw failure;
        }
    }

    private <T> List<T> read(String sql, Row<T> row, Object... values) {
        try (Connection c = open()) {
            return query(c, sql, row, values);
        } catch (SQLException failure) {
            throw new IllegalStateException("Self-role read failed", failure);
        }
    }

    private <T> T transaction(Work<T> work) {
        try (Connection c = open()) {
            c.setAutoCommit(false);
            try {
                T value = work.run(c);
                c.commit();
                return value;
            } catch (RuntimeException | SQLException failure) {
                c.rollback();
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Self-role write failed", failure);
        }
    }

    private static <T> List<T> query(Connection c, String sql, Row<T> read, Object... values) throws SQLException {
        try (var statement = prepare(c, sql, values); var rows = statement.executeQuery()) {
            List<T> result = new ArrayList<>();
            while (rows.next()) result.add(read.get(rows));
            return List.copyOf(result);
        }
    }

    private static int execute(Connection c, String sql, Object... values) throws SQLException {
        try (var statement = prepare(c, sql, values)) {
            return statement.executeUpdate();
        }
    }

    private static PreparedStatement prepare(Connection c, String sql, Object... values) throws SQLException {
        PreparedStatement statement = c.prepareStatement(sql);
        try {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            return statement;
        } catch (SQLException failure) {
            statement.close();
            throw failure;
        }
    }

    private static String encode(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Invalid self-role data", failure);
        }
    }

    private static <T> T decode(String value, Class<T> type) {
        try {
            return JSON.readValue(value, type);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Invalid stored self-role data", failure);
        }
    }

    @FunctionalInterface private interface Work<T> { T run(Connection c) throws SQLException; }
    @FunctionalInterface private interface Row<T> { T get(ResultSet row) throws SQLException; }
}

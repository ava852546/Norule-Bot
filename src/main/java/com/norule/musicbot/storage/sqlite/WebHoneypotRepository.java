package com.norule.musicbot.storage.sqlite;

import com.norule.musicbot.domain.honeypot.HoneypotSettings.Scoring;
import com.norule.musicbot.domain.honeypot.RequestDetection.Rule;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

public final class WebHoneypotRepository {
    private static final String FEATURE = "web-honeypot";
    private static final String LIVE = "('pending','active','removing','ownership_lost','review')";
    private final SqliteDatabase database;

    public record Event(long id, long occurred, String ip, boolean verified, String method, String path,
                        String rule, int score, int total, String action, boolean dropListed) { }

    public record Block(String id, String ip, String zone, String ruleset, String expression, String remoteId,
                        String source, String reason, long eventId, long created, long expires, long changed,
                        String state, int attempts, String accountId, String listName, String listId,
                        String itemId, String operationId, long confirmed) {
        public boolean legacy() { return accountId.isEmpty(); }

        public boolean canRequestRemoval() {
            return !legacy() && ("pending".equals(state) && listId.isEmpty()
                    || !itemId.isEmpty() && ("active".equals(state) || "review".equals(state)
                            || ("removing".equals(state) && attempts > 0)));
        }
    }

    public record Notice(long id, String kind, String ip, String rule, String path, int score,
                         long expires, int attempts, String scope) { }

    public record Bucket(String label, long count) { }

    public WebHoneypotRepository(SqliteDatabase database) {
        this.database = database;
    }

    public void initialize() throws IOException, SQLException {
        String[] schema;
        try (var input = getClass().getResourceAsStream("/db/honeypot-v1.sql")) {
            if (input == null) throw new IOException("Missing Honeypot schema");
            schema = new String(input.readAllBytes(), StandardCharsets.UTF_8).split(";");
        }
        database.write(FEATURE, "schema-v2", SqliteDatabase.Priority.CRITICAL, db -> {
            try (var statement = db.createStatement()) {
                for (String sql : schema) {
                    if (!sql.isBlank()) statement.execute(sql);
                }
                var columns = new java.util.HashSet<String>();
                try (var rows = statement.executeQuery("PRAGMA table_info(web_honeypot_blocks)")) {
                    while (rows.next()) columns.add(rows.getString("name"));
                }
                for (String column : List.of("account_id", "list_name", "list_id", "item_id", "operation_id")) {
                    if (!columns.contains(column)) {
                        statement.execute("ALTER TABLE web_honeypot_blocks ADD COLUMN " + column + " TEXT NOT NULL DEFAULT ''");
                    }
                }
            }
            return null;
        });
    }

    public Event record(long now, String ip, boolean verified, String method, Rule rule, String safePath, String fingerprint,
                        Scoring scoring, boolean enforceEligible, boolean eligible, boolean dropListed) throws SQLException {
        return database.write(FEATURE, "event", SqliteDatabase.Priority.LOW, db -> {
            int score = 0;
            long boundary = now - scoring.windowSeconds();
            if (eligible) {
                score = update(db, """
                        INSERT INTO web_honeypot_risk_scores(ip, verified, fingerprint, occurred, score)
                        VALUES (?, ?, ?, ?, ?) ON CONFLICT(ip, verified, fingerprint) DO UPDATE SET
                        occurred=excluded.occurred, score=excluded.score WHERE occurred <= ?
                        """, ip, verified, fingerprint, now, rule.score(), boundary) == 0 ? 0 : rule.score();
            }
            int total = (int) scalar(db, """
                    SELECT COALESCE(SUM(score),0) FROM web_honeypot_risk_scores WHERE ip=? AND verified=? AND occurred>?
                    """, ip, verified, boundary);
            String action = total >= scoring.threshold() && score > 0 && eligible && (rule.score() >= 80 || total > score)
                    ? (enforceEligible ? "candidate" : "would-block") : "recorded";
            update(db, """
                    INSERT INTO web_honeypot_events(occurred,ip,verified,method,path,rule,score,total,action,drop_listed)
                    VALUES (?,?,?,?,?,?,?,?,?,?)
                    """, now, ip, verified, method, safePath, rule.id(), score, total, action, dropListed);
            long id = scalar(db, "SELECT last_insert_rowid()");
            return new Event(id, now, ip, verified, method, safePath, rule.id(), score, total, action, dropListed);
        });
    }

    public boolean reserve(Block block, int perMinute, int capacity, long now) throws SQLException {
        return database.write(FEATURE, "block-reserve", SqliteDatabase.Priority.NORMAL, db -> {
            if (scalar(db, "SELECT COUNT(*) FROM web_honeypot_blocks WHERE state IN " + LIVE) >= capacity
                    || scalar(db, "SELECT COUNT(*) FROM web_honeypot_blocks WHERE created > ?", now - 60) >= perMinute) {
                return false;
            }
            boolean added = update(db, """
                    INSERT OR IGNORE INTO web_honeypot_blocks
                    (id,ip,zone,expression,source,reason,event_id,created,expires,changed,account_id,list_name,state)
                    VALUES (?,?,'',?,?,?,?,?,?,?,?,?,'pending')
                    """, block.id(), block.ip(), block.expression(), block.source(), block.reason(),
                    block.eventId() == 0 ? null : block.eventId(), block.created(), block.expires(), now, block.accountId(), block.listName()) == 1;
            if (added && block.eventId() != 0) {
                update(db, "UPDATE web_honeypot_events SET action='pending' WHERE id=?", block.eventId());
            }
            return added;
        });
    }

    public void bindList(Block block, String listId, long now) throws SQLException {
        write("block-bind-list", "UPDATE web_honeypot_blocks SET list_id=?, changed=? WHERE id=?", listId, now, block.id());
    }

    public void operation(Block block, String operationId, long retryAt) throws SQLException {
        write("block-operation", "UPDATE web_honeypot_blocks SET operation_id=?,retry_at=? WHERE id=?",
                operationId, retryAt, block.id());
    }

    public void transition(Block block, String state, String itemId, int attempts, long retryAt, long now,
                           Notice notice) throws SQLException {
        database.write(FEATURE, "block-state", SqliteDatabase.Priority.NORMAL, db -> {
            update(db, """
                    UPDATE web_honeypot_blocks SET state=?,item_id=?,attempts=?,retry_at=?,changed=?,
                        operation_id=CASE WHEN ? AND NOT (state='pending' AND ?='removing') THEN operation_id ELSE '' END,
                        confirmed=CASE WHEN ?='active' AND confirmed=0 THEN ? ELSE confirmed END WHERE id=?
                    """, state, itemId, attempts, retryAt, now,
                    "pending".equals(state) || "removing".equals(state) || "review".equals(state), state, state, now, block.id());
            if (block.eventId() != 0) {
                update(db, "UPDATE web_honeypot_events SET action=? WHERE id=?", state, block.eventId());
            }
            Notice delivery = notice;
            if (delivery != null && block.eventId() != 0) {
                try (var query = statement(db, "SELECT path,total FROM web_honeypot_events WHERE id=?", block.eventId());
                     var row = query.executeQuery()) {
                    if (row.next()) {
                        delivery = new Notice(0, delivery.kind(), delivery.ip(), delivery.rule(), row.getString("path"),
                                row.getInt("total"), delivery.expires(), 0, delivery.scope());
                    }
                }
            }
            if (delivery != null) insertNotice(db, delivery, now);
            return null;
        });
    }

    public long activeCount() throws SQLException {
        try (var db = database.open()) {
            return scalar(db, "SELECT COUNT(*) FROM web_honeypot_blocks WHERE state IN ('active','removing') AND confirmed<>0");
        }
    }

    public List<Block> managed() throws SQLException {
        return blocks("WHERE state IN " + LIVE, "ORDER BY retry_at, created LIMIT 1000");
    }

    public List<Block> history(int limit, int offset) throws SQLException {
        return blocks("", "ORDER BY created DESC,id LIMIT ? OFFSET ?", limit, offset);
    }

    private List<Block> blocks(String where, String order, Object... args) throws SQLException {
        try (var db = database.open(); var query = statement(db, "SELECT * FROM web_honeypot_blocks " + where + " " + order, args);
             var rows = query.executeQuery()) {
            List<Block> blocks = new ArrayList<>();
            while (rows.next()) {
                blocks.add(new Block(rows.getString("id"), rows.getString("ip"), rows.getString("zone"),
                        rows.getString("ruleset"), rows.getString("expression"), rows.getString("remote_id"),
                        rows.getString("source"), rows.getString("reason"), rows.getLong("event_id"),
                        rows.getLong("created"), rows.getLong("expires"), rows.getLong("changed"),
                        rows.getString("state"), rows.getInt("attempts"), rows.getString("account_id"),
                        rows.getString("list_name"), rows.getString("list_id"), rows.getString("item_id"),
                        rows.getString("operation_id"), rows.getLong("confirmed")));
            }
            return blocks;
        }
    }

    public List<Block> ready(long now, boolean autoUnban, String accountId, String listName) throws SQLException {
        return blocks("""
                WHERE id=(SELECT id FROM web_honeypot_blocks
                    WHERE account_id=? AND list_name=? AND (state IN ('pending','removing')
                        OR (state='active' AND ? AND expires<>0 AND expires<=?))
                    ORDER BY (operation_id<>'' AND attempts=0) DESC, retry_at, created LIMIT 1)
                    AND retry_at<=?
                """, "", accountId, listName, autoUnban, now, now);
    }

    public List<Block> active(String accountId, String listName) throws SQLException {
        return blocks("WHERE account_id=? AND list_name=? AND state='active'", "ORDER BY created", accountId, listName);
    }

    public List<Event> events(long from, long to, String ip, String rule, int limit, int offset) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT * FROM web_honeypot_events WHERE occurred>=? AND occurred<=?");
        List<Object> params = new ArrayList<>(List.of(from, to));
        if (!ip.isEmpty()) {
            sql.append(" AND ip=?");
            params.add(ip);
        }
        if (!rule.isEmpty()) {
            sql.append(" AND rule=?");
            params.add(rule);
        }
        sql.append(" ORDER BY occurred DESC,id DESC LIMIT ? OFFSET ?");
        params.add(limit);
        params.add(offset);
        try (var db = database.open(); var query = statement(db, sql.toString(), params.toArray());
             var rows = query.executeQuery()) {
            List<Event> events = new ArrayList<>();
            while (rows.next()) events.add(new Event(rows.getLong("id"), rows.getLong("occurred"), rows.getString("ip"),
                    rows.getBoolean("verified"), rows.getString("method"), rows.getString("path"), rows.getString("rule"),
                    rows.getInt("score"), rows.getInt("total"), rows.getString("action"), rows.getBoolean("drop_listed")));
            return events;
        }
    }

    public long blockCount(long from) throws SQLException {
        try (var db = database.open()) {
            return scalar(db, "SELECT COUNT(DISTINCT ip) FROM web_honeypot_blocks WHERE confirmed>=? AND confirmed<>0", from);
        }
    }

    public List<Bucket> trend(long from, int bucketSeconds) throws SQLException {
        return buckets("""
                SELECT CAST(occurred / ? * ? AS TEXT), COUNT(*) FROM web_honeypot_events WHERE occurred>=?
                GROUP BY 1 ORDER BY occurred
                """, bucketSeconds, bucketSeconds, from);
    }

    public List<Bucket> top(long from, boolean sources) throws SQLException {
        String field = sources ? "ip" : "rule";
        return buckets("SELECT " + field + ", COUNT(*) FROM web_honeypot_events WHERE occurred>=? GROUP BY "
                + field + " ORDER BY 2 DESC, 1 LIMIT 10", from);
    }

    private List<Bucket> buckets(String sql, Object... args) throws SQLException {
        List<Bucket> values = new ArrayList<>();
        try (var db = database.open(); var query = statement(db, sql, args); var rows = query.executeQuery()) {
            while (rows.next()) values.add(new Bucket(rows.getString(1), rows.getLong(2)));
        }
        return values;
    }

    public void audit(long now, String actor, String operation, String target) throws SQLException {
        write("audit", "INSERT INTO web_honeypot_audit_logs(occurred,actor,operation,target) VALUES (?,?,?,?)",
                now, actor, operation, target);
    }

    public List<String> whitelist() throws SQLException {
        try (var db = database.open()) {
            return whitelist(db);
        }
    }

    public void syncWhitelist(List<String> networks) throws SQLException {
        database.write(FEATURE, "whitelist-sync", SqliteDatabase.Priority.NORMAL, db -> {
            if (networks.equals(whitelist(db))) return null;
            update(db, "DELETE FROM web_honeypot_whitelist");
            try (var change = statement(db, "INSERT INTO web_honeypot_whitelist(network) VALUES (?)")) {
                for (String network : networks) {
                    change.setString(1, network);
                    change.addBatch();
                }
                change.executeBatch();
            }
            return null;
        });
    }

    private static List<String> whitelist(Connection db) throws SQLException {
        var networks = new ArrayList<String>();
        try (var query = statement(db, "SELECT network FROM web_honeypot_whitelist ORDER BY network");
             var rows = query.executeQuery()) {
            while (rows.next()) networks.add(rows.getString("network"));
        }
        return networks;
    }

    public void notify(Notice notice, long now) throws SQLException {
        database.write(FEATURE, "notification", SqliteDatabase.Priority.LOW, db -> {
            insertNotice(db, notice, now);
            return null;
        });
    }

    private static void insertNotice(Connection db, Notice notice, long now) throws SQLException {
        // Bound the outbox during remote failure. Confirmed operations take priority over detection notices.
        if (scalar(db, "SELECT COUNT(*) FROM web_honeypot_notification_jobs") >= 1000) {
            if ("detected".equals(notice.kind())) return;
            update(db, """
                    DELETE FROM web_honeypot_notification_jobs WHERE id=(
                        SELECT id FROM web_honeypot_notification_jobs ORDER BY (kind='detected') DESC,id LIMIT 1)
                    """);
        }
        update(db, """
                INSERT INTO web_honeypot_notification_jobs(kind,ip,rule,path,score,expires,due,scope) VALUES (?,?,?,?,?,?,?,?)
                """, notice.kind(), notice.ip(), notice.rule(), notice.path(), notice.score(), notice.expires(), now,
                notice.scope());
    }

    public Notice nextNotice(long now) throws SQLException {
        try (var db = database.open(); var query = statement(db,
                "SELECT * FROM web_honeypot_notification_jobs WHERE due<=? ORDER BY (kind='detected'),id LIMIT 1", now);
             var rows = query.executeQuery()) {
            return rows.next() ? new Notice(rows.getLong("id"), rows.getString("kind"), rows.getString("ip"),
                    rows.getString("rule"), rows.getString("path"), rows.getInt("score"), rows.getLong("expires"),
                    rows.getInt("attempts"), rows.getString("scope")) : null;
        }
    }

    public void finishNotice(Notice notice, boolean done, long retryAt) throws SQLException {
        if (done) write("notification-finish", "DELETE FROM web_honeypot_notification_jobs WHERE id=?", notice.id());
        else write("notification-retry", "UPDATE web_honeypot_notification_jobs SET attempts=attempts+1,due=? WHERE id=?",
                retryAt, notice.id());
    }

    public void prune(long now, int eventDays, int blockDays, int reset) throws SQLException {
        database.write(FEATURE, "retention", SqliteDatabase.Priority.LOW, db -> {
            update(db, "DELETE FROM web_honeypot_events WHERE occurred < ?", now - eventDays * 86_400L);
            update(db, "DELETE FROM web_honeypot_events WHERE id <= (SELECT MAX(id)-100000 FROM web_honeypot_events)");
            update(db, "DELETE FROM web_honeypot_risk_scores WHERE occurred <= ?", now - reset);
            update(db, "DELETE FROM web_honeypot_blocks WHERE state NOT IN " + LIVE + " AND changed < ?", now - blockDays * 86_400L);
            update(db, "DELETE FROM web_honeypot_audit_logs WHERE occurred < ?", now - blockDays * 86_400L);
            return null;
        });
    }

    private void write(String operation, String sql, Object... args) throws SQLException {
        database.write(FEATURE, operation, SqliteDatabase.Priority.NORMAL, db -> update(db, sql, args));
    }

    private static int update(Connection db, String sql, Object... args) throws SQLException {
        try (var statement = statement(db, sql, args)) {
            return statement.executeUpdate();
        }
    }

    private static long scalar(Connection db, String sql, Object... args) throws SQLException {
        try (var query = statement(db, sql, args); ResultSet rows = query.executeQuery()) {
            return rows.next() ? rows.getLong(1) : 0;
        }
    }

    private static PreparedStatement statement(Connection db, String sql, Object... args) throws SQLException {
        PreparedStatement statement = db.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            return statement;
        } catch (SQLException failure) {
            statement.close();
            throw failure;
        }
    }
}

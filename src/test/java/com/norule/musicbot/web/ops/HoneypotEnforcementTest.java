package com.norule.musicbot.web.ops;

import com.norule.musicbot.domain.honeypot.HoneypotSettings;
import com.norule.musicbot.domain.honeypot.HoneypotSettings.*;
import com.norule.musicbot.domain.honeypot.RequestDetection.Rule;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository;
import com.norule.musicbot.web.adapter.HoneypotCloudflareClient;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class HoneypotEnforcementTest {
    private static final String ACCOUNT = "a".repeat(32);
    private static final String ZONE = "f".repeat(32);
    private static final String RULESET = "b".repeat(32);
    private static final String MANAGED_RULE = "c".repeat(32);
    private static final String FOREIGN_RULE = "d".repeat(32);
    private static final String OPERATION = "e".repeat(32);
    private static final String IP = "9.9.9.9";
    private static final long NOW = 1_800_000_000L;

    @TempDir Path directory;
    private WebHoneypotRepository repository;

    @BeforeEach
    void migrate() throws Exception {
        repository = new WebHoneypotRepository(new SqliteDatabase(directory.resolve("bot.db")));
        repository.initialize();
    }

    @Test
    void monitorScoresAndNeverWritesEvenWithAutomaticListCreation() throws Exception {
        var transport = new FakeCloudflare();
        transport.listExists = false;
        var worker = worker(transport);
        var settings = settings(Mode.MONITOR, true);
        var low = repository.record(NOW, IP, true, "GET", Rule.ADMIN, "/admin", "one", settings.scoring(),
                false, true, false);
        var repeat = repository.record(NOW + 1, IP, true, "GET", Rule.ADMIN, "/admin", "one", settings.scoring(),
                false, true, false);
        var high = repository.record(NOW + 2, IP, true, "GET", Rule.SENSITIVE, "/.env", "two", settings.scoring(),
                false, true, false);
        assertEquals("recorded", low.action());
        assertEquals(0, repeat.score());
        assertEquals("would-block", high.action());
        assertFalse(worker.reserve(settings, null, IP, "owner", 60, NOW));
        worker.tick(settings, true, NOW, true);
        assertEquals("LIST_NOT_FOUND", worker.health());
        assertEquals(0, transport.listPosts);
        assertEquals(0, transport.posts);
        assertTrue(repository.managed().isEmpty());
    }

    @Test
    void verifiesAsyncAddAndExpiryAndOnlyNotifiesAfterConfirmation() throws Exception {
        var transport = new FakeCloudflare();
        var worker = worker(transport);
        var settings = settings(Mode.ENFORCE);
        assertTrue(worker.reserve(settings, null, IP, "owner", 60, NOW));
        assertFalse(worker.reserve(settings, null, "::ffff:9.9.9.9", "owner", 60, NOW));
        worker.tick(settings, true, NOW, false);
        assertEquals("pending", state());
        assertEquals(OPERATION, repository.managed().getFirst().operationId());
        assertNull(repository.nextNotice(NOW));
        worker.tick(settings, true, NOW + 2, false);
        assertEquals("pending", state());
        transport.complete();
        worker(transport).tick(settings, true, NOW + 7, false);
        assertEquals("active", state());
        var active = repository.managed().getFirst();
        assertEquals(MANAGED_RULE, active.itemId());
        assertEquals(RULESET, active.listId());
        assertEquals("", active.remoteId());
        assertEquals(1, transport.posts);
        var blocked = repository.nextNotice(NOW + 7);
        assertEquals("blocked", blocked.kind());
        repository.finishNotice(blocked, true, 0);

        worker.tick(settings(Mode.MONITOR), true, NOW + 61, false);
        assertTrue(transport.deleted.isEmpty());
        assertEquals("active", state());
        worker.tick(settings, true, NOW + 77, false);
        assertEquals(List.of(MANAGED_RULE), transport.deleted);
        assertEquals("removing", state());
        assertNull(repository.nextNotice(NOW + 77));
        transport.complete();
        worker.tick(settings, true, NOW + 79, false);
        assertEquals("removed", state());
        assertEquals("unblocked", repository.nextNotice(NOW + 79).kind());
        assertEquals(List.of(FOREIGN_RULE), transport.remote.stream().map(item -> item.getString("id")).toList());
    }

    @Test
    void recoversLostAddAndDeleteResponsesWithoutRepeatingWrites() throws Exception {
        var transport = new FakeCloudflare();
        var worker = worker(transport);
        var settings = settings(Mode.ENFORCE);
        assertTrue(worker.reserve(settings, null, IP, "owner", 120, NOW));
        transport.loseReply = true;
        worker.tick(settings, true, NOW, false);
        assertEquals("pending", state());
        assertNull(repository.nextNotice(NOW));
        var restarted = worker(transport);
        restarted.tick(settings, true, NOW + 15, false);
        assertEquals("active", state());
        assertEquals(1, transport.posts);
        var block = repository.managed().getFirst();
        assertTrue(restarted.requestRemoval(block.id(), NOW + 16));
        transport.loseReply = true;
        restarted.tick(settings, true, NOW + 16, false);
        assertEquals("removing", state());
        worker(transport).tick(settings, true, NOW + 32, false);
        assertEquals("removed", state());
        assertEquals(List.of(MANAGED_RULE), transport.deleted);
    }

    @Test
    void honorsRetryAfterAndRetriesServerErrorsAfterReadingTheList() throws Exception {
        var transport = new FakeCloudflare();
        var worker = worker(transport);
        var settings = settings(Mode.ENFORCE);
        assertTrue(worker.reserve(settings, null, IP, "owner", 600, NOW));
        transport.rejectNextWrite = 429;
        worker.tick(settings, true, NOW, false);
        assertEquals("CLOUDFLARE_RATE_LIMITED", worker.health());
        worker.tick(settings, true, NOW + 119, false);
        assertEquals(1, transport.posts);
        transport.rejectNextWrite = 500;
        worker.tick(settings, true, NOW + 120, false);
        assertEquals("CLOUDFLARE_UNAVAILABLE", worker.health());
        worker.tick(settings, true, NOW + 149, false);
        assertEquals(2, transport.posts);
        int reads = transport.fullReads;
        worker.tick(settings, true, NOW + 150, false);
        assertTrue(transport.fullReads > reads);
        assertEquals(3, transport.posts);
        assertEquals("pending", state());
        transport.complete();
        worker.tick(settings, true, NOW + 152, false);
        assertEquals("active", state());
    }

    @Test
    void existingIpOnLaterPageStaysExternal() throws Exception {
        var transport = new FakeCloudflare();
        transport.remote.add(DataObject.empty().put("id", MANAGED_RULE).put("ip", "9.9.9.0/24")
                .put("comment", "another system"));
        var worker = worker(transport);
        assertTrue(worker.reserve(settings(Mode.ENFORCE), null, IP, "owner", 60, NOW));
        worker.tick(settings(Mode.ENFORCE), true, NOW, false);
        assertEquals("external", state());
        assertEquals(0, transport.posts);
        assertFalse(worker.requestRemoval(repository.history(1, 0).getFirst().id(), NOW + 1));
        assertTrue(transport.deleted.isEmpty());
        assertNull(repository.nextNotice(NOW));
    }

    @Test
    void changedOwnershipPreventsDeletion() throws Exception {
        var transport = new FakeCloudflare();
        var worker = worker(transport);
        var settings = settings(Mode.ENFORCE);
        assertTrue(worker.reserve(settings, null, IP, "owner", 60, NOW));
        worker.tick(settings, true, NOW, false);
        transport.complete();
        worker.tick(settings, true, NOW + 2, false);
        assertEquals("active", state());
        transport.remote.getLast().put("comment", "another system");
        assertTrue(worker.requestRemoval(repository.managed().getFirst().id(), NOW + 3));
        worker.tick(settings, true, NOW + 3, false);
        assertEquals("ownership_lost", state());
        assertTrue(transport.deleted.isEmpty());
    }

    @Test
    void listReadinessAndWafVerificationGateWrites() throws Exception {
        var transport = new FakeCloudflare();
        var worker = worker(transport);
        var settings = settings(Mode.ENFORCE, true);
        transport.listExists = false;
        worker.tick(settings, false, NOW, true);
        assertEquals("LIST_NOT_FOUND", worker.health());
        assertEquals(0, transport.listPosts);
        transport.wafStatus = 403;
        worker.tick(settings, true, NOW + 1, true);
        assertEquals("LIST_READY", worker.listHealth());
        assertEquals("WAF_RULE_UNVERIFIED", worker.health());
        assertEquals(1, transport.listPosts);

        assertTrue(worker.reserve(settings, null, IP, "owner", 120, NOW));
        worker.tick(settings, true, NOW + 2, true);
        assertEquals(0, transport.posts);
        transport.wafStatus = 404;
        worker.tick(settings, true, NOW + 3, true);
        assertEquals("WAF_RULE_MISSING", worker.health());
        transport.wafStatus = 200;
        worker.tick(settings, true, NOW + 18, true);
        assertEquals("READY", worker.health());
        assertEquals(1, transport.posts);
    }

    @Test
    void reportsMissingCredentialsAndListPermissionFailure() throws Exception {
        var transport = new FakeCloudflare();
        var worker = worker(transport);
        assertEquals("CONFIG_INVALID", new Cloudflare(true, "account-ip-list", "mock", "bad",
                "norule_honeypot", false, List.of("dash.example.com"), 5, 3).configurationStatus());
        assertEquals("ACCOUNT_ID_MISSING", new Cloudflare(true, "account-ip-list", "mock", "",
                "norule_honeypot", false, List.of("dash.example.com"), 5, 3).configurationStatus());
        assertEquals("TOKEN_MISSING", new Cloudflare(true, "account-ip-list", "", ACCOUNT,
                "norule_honeypot", false, List.of("dash.example.com"), 5, 3).configurationStatus());
        transport.listStatus = 403;
        worker.tick(settings(Mode.ENFORCE), true, NOW, true);
        assertEquals("LIST_PERMISSION_DENIED", worker.health());
        assertEquals(0, transport.posts);
    }

    @Test
    void migratesLegacyRowsOnSharedDatabaseAndLeavesDiscordDataAndOutboxIntact() throws Exception {
        var database = new SqliteDatabase(directory.resolve("legacy.db"));
        var discord = new com.norule.musicbot.storage.sqlite.HoneypotSqliteRepository(database);
        discord.appendTriggerEvent(123, 456, 789, "123", "recorded", 0, false, "", NOW * 1000);
        try (var stream = getClass().getResourceAsStream("/db/honeypot-v1.sql")) {
            database.initializeSchema(new String(stream.readAllBytes(), StandardCharsets.UTF_8).split(";"));
        }
        database.write("test", "seed-v1", SqliteDatabase.Priority.NORMAL, connection -> {
            try (var statement = connection.createStatement()) {
                statement.executeUpdate("""
                        INSERT INTO web_honeypot_blocks(id,ip,zone,ruleset,expression,remote_id,source,reason,created,expires,changed,state)
                        VALUES ('legacy','9.9.9.9','zone','ruleset','expr','old-rule','owner','manual',1,2,1,'active')
                        """);
                statement.executeUpdate("""
                        INSERT INTO web_honeypot_notification_jobs(kind,ip,rule,path,score,expires,due,scope)
                        VALUES ('blocked','9.9.9.9','manual','',0,2,1,'dash.example.com')
                        """);
            }
            return null;
        });
        repository = new WebHoneypotRepository(database);
        repository.initialize();
        repository.initialize();
        var transport = new FakeCloudflare();
        var worker = worker(transport);
        worker.tick(settings(Mode.ENFORCE), true, NOW, true);
        assertFalse(worker.requestRemoval("legacy", NOW));
        assertEquals("old-rule", repository.managed().getFirst().remoteId());
        assertEquals("", repository.managed().getFirst().itemId());
        assertEquals("blocked", repository.nextNotice(NOW).kind());
        assertTrue(transport.deleted.isEmpty());
        try (var connection = database.open(); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT guild_id,user_id FROM honeypot_events")) {
            assertTrue(rows.next());
            assertEquals(123, rows.getLong("guild_id"));
            assertEquals(456, rows.getLong("user_id"));
            assertFalse(rows.next());
        }
    }

    private String state() throws Exception {
        return repository.history(1, 0).getFirst().state();
    }

    private HoneypotEnforcement worker(FakeCloudflare transport) {
        return new HoneypotEnforcement(repository, new HoneypotCloudflareClient(transport::send));
    }

    private static HoneypotSettings settings(Mode mode) {
        return settings(mode, false);
    }

    private static HoneypotSettings settings(Mode mode, boolean autoCreate) {
        return new HoneypotSettings(mode, new Proxy(List.of(), "X-Forwarded-For", ""), EnumSet.allOf(Rule.class),
                new Scoring(100, 600, 1800), new Enforcement(60, false, true, 5, 25),
                new Cloudflare(true, "account-ip-list", "mock", ACCOUNT, "norule_honeypot", autoCreate,
                        List.of("dash.example.com"), 5, 3),
                new Notification(true, "123", false, true, true, true, 30), List.of(), 90, 365, true, true, false);
    }

    private static final class FakeCloudflare {
        final List<DataObject> remote = new ArrayList<>(List.of(DataObject.empty().put("id", FOREIGN_RULE)
                .put("ip", "8.8.8.8").put("comment", "other-system")));
        final List<String> deleted = new ArrayList<>();
        int posts;
        int listPosts;
        int fullReads;
        int rejectNextWrite;
        int wafStatus = 200;
        int listStatus = 200;
        boolean loseReply;
        boolean listExists = true;
        Runnable outstanding;

        void complete() {
            outstanding.run();
            outstanding = null;
        }

        HttpResponse<byte[]> send(HttpRequest request) throws IOException, InterruptedException {
            String path = request.uri().getPath();
            String query = request.uri().getRawQuery();
            String method = request.method();
            Object result;
            var envelope = DataObject.empty().put("success", true);
            if (path.endsWith("/rules/lists")) {
                if (listStatus != 200) return rejected(request, listStatus);
                var list = DataObject.empty().put("id", RULESET).put("kind", "ip").put("name", "norule_honeypot");
                if ("POST".equals(method)) {
                    assertEquals("ip", DataObject.fromJson(readBody(request)).getString("kind"));
                    listPosts++;
                    listExists = true;
                    result = list;
                } else {
                    assertTrue(path.contains("/accounts/" + ACCOUNT));
                    result = listExists ? List.of(list.toMap()) : List.of();
                }
            } else if (path.endsWith("/zones")) {
                assertTrue(query.contains("account.id=" + ACCOUNT));
                result = List.of(Map.of("id", ZONE, "name", "example.com", "status", "active"));
                envelope.put("result_info", Map.of("total_pages", 1));
            } else if (path.endsWith("/entrypoint")) {
                assertEquals("GET", method);
                assertTrue(path.contains("/zones/" + ZONE + "/"));
                if (wafStatus != 200) return rejected(request, wafStatus);
                result = Map.of("kind", "zone", "phase", "http_request_firewall_custom", "rules",
                        List.of(Map.of("action", "block",
                                "expression", "(ip.src in $norule_honeypot and http.host eq \"dash.example.com\")")));
            } else if (path.endsWith("/bulk_operations/" + OPERATION)) {
                result = Map.of("id", OPERATION, "status", outstanding == null ? "completed" : "running");
            } else {
                assertTrue(path.endsWith("/rules/lists/" + RULESET + "/items"));
                switch (method) {
                    case "GET" -> {
                        if (query.contains("per_page=500")) fullReads++;
                        if (!query.contains("cursor=") && remote.size() > 1) {
                            envelope.put("result_info", Map.of("cursors", Map.of("after", "next+/=")));
                            result = List.of(remote.getFirst().toMap());
                        } else {
                            result = remote.stream().skip(query.contains("cursor=") ? 1 : 0).map(DataObject::toMap).toList();
                        }
                    }
                    case "POST" -> {
                        posts++;
                        if (rejectNextWrite != 0) {
                            int status = rejectNextWrite;
                            rejectNextWrite = 0;
                            return rejected(request, status);
                        }
                        var item = net.dv8tion.jda.api.utils.data.DataArray.fromJson(readBody(request)).getObject(0);
                        assertTrue(item.getString("comment").startsWith("norule-honeypot-"));
                        outstanding = () -> remote.add(item.put("id", MANAGED_RULE));
                        result = Map.of("operation_id", OPERATION);
                    }
                    case "DELETE" -> {
                        String id = DataObject.fromJson(readBody(request)).getArray("items").getObject(0).getString("id");
                        deleted.add(id);
                        outstanding = () -> remote.removeIf(item -> id.equals(item.getString("id")));
                        result = Map.of("operation_id", OPERATION);
                    }
                    default -> throw new AssertionError(method);
                }
                if (loseReply && !"GET".equals(method)) {
                    loseReply = false;
                    complete();
                    throw new java.net.http.HttpTimeoutException("response lost");
                }
            }
            envelope.put("result", result);
            return new Reply(request, 200, envelope.toString().getBytes(StandardCharsets.UTF_8),
                    HttpHeaders.of(Map.of(), (k, v) -> true));
        }

        private static Reply rejected(HttpRequest request, int status) {
            return new Reply(request, status, new byte[0],
                    HttpHeaders.of(status == 429 ? Map.of("Retry-After", List.of("120")) : Map.of(), (k, v) -> true));
        }

        private static String readBody(HttpRequest request) throws IOException, InterruptedException {
            var result = new CompletableFuture<String>();
            var bytes = new java.io.ByteArrayOutputStream();
            request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
                public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                public void onNext(ByteBuffer buffer) {
                    byte[] chunk = new byte[buffer.remaining()];
                    buffer.get(chunk);
                    bytes.writeBytes(chunk);
                }
                public void onError(Throwable error) { result.completeExceptionally(error); }
                public void onComplete() { result.complete(bytes.toString(StandardCharsets.UTF_8)); }
            });
            try {
                return result.get(2, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException error) {
                throw new IOException(error);
            }
        }
    }

    private record Reply(HttpRequest request, int statusCode, byte[] body, HttpHeaders headers)
            implements HttpResponse<byte[]> {
        public Optional<HttpResponse<byte[]>> previousResponse() { return Optional.empty(); }
        public Optional<SSLSession> sslSession() { return Optional.empty(); }
        public URI uri() { return request.uri(); }
        public HttpClient.Version version() { return HttpClient.Version.HTTP_2; }
    }
}

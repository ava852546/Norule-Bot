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
    private static final String ZONE = "a".repeat(32);
    private static final String RULESET = "b".repeat(32);
    private static final String MANAGED_RULE = "c".repeat(32);
    private static final String FOREIGN_RULE = "d".repeat(32);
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
    void monitorScoresAndDeduplicatesWithoutCreatingCloudflareRules() throws Exception {
        var transport = new FakeCloudflare();
        var worker = worker(transport);
        Scoring scoring = new Scoring(30, 600, 1800);
        var low = repository.record(NOW, IP, true, "GET", Rule.ADMIN, "/admin", "one", scoring, false, true, false);
        assertEquals("recorded", low.action());
        var repeat = repository.record(NOW + 1, IP, true, "GET", Rule.ADMIN, "/admin", "one", scoring, false, true, false);
        assertEquals(0, repeat.score());
        var high = repository.record(NOW + 2, IP, true, "GET", Rule.SENSITIVE, "/.env", "two", scoring, false, true, false);
        assertEquals("would-block", high.action());
        assertEquals(130, high.total());
        worker.tick(settings(Mode.MONITOR), false, NOW + 2, true);
        assertEquals(0, transport.posts);
        assertTrue(repository.managed().isEmpty());
    }

    @Test
    void recoversAnAmbiguousCreateAfterRestartAndOnlyDeletesOwnExpiredRule() throws Exception {
        var transport = new FakeCloudflare();
        var worker = worker(transport);
        var settings = settings(Mode.ENFORCE);
        assertTrue(worker.reserve(settings, null, IP, "owner", 60, NOW));
        assertFalse(worker.reserve(settings, null, IP, "owner", 60, NOW));
        transport.loseCreateReply = true;
        assertThrows(IllegalStateException.class, () -> worker.tick(settings, true, NOW, false));
        assertEquals("pending", repository.managed().getFirst().state());

        var restarted = worker(transport);
        restarted.tick(settings, true, NOW + 16, false);
        var active = repository.managed().getFirst();
        assertEquals("active", active.state());
        assertEquals(MANAGED_RULE, active.remoteId());
        assertEquals(1, transport.posts);
        assertTrue(active.expression().contains("http.host in {\"dash.example.com\"}"));
        assertNotNull(repository.nextNotice(NOW + 16));

        restarted.tick(settings(Mode.MONITOR), false, NOW + 61, false);
        assertEquals(List.of(MANAGED_RULE), transport.deleted);
        assertEquals("removed", repository.history(10, 0).getFirst().state());
        assertTrue(transport.remote.stream().anyMatch(rule -> FOREIGN_RULE.equals(rule.getString("id"))));
    }

    @Test
    void honorsRateLimitAndRefusesDeletionAfterAnExternalRuleEdit() throws Exception {
        var transport = new FakeCloudflare();
        var worker = worker(transport);
        var settings = settings(Mode.ENFORCE);
        assertTrue(worker.reserve(settings, null, IP, "owner", 60, NOW));
        transport.limitNext = true;
        assertThrows(IllegalStateException.class, () -> worker.tick(settings, true, NOW, false));
        worker.tick(settings, true, NOW + 119, false);
        assertEquals(0, transport.posts);
        worker.tick(settings, true, NOW + 120, false);
        assertEquals("cancelled", repository.history(10, 0).getFirst().state());

        worker.reserve(settings, null, IP, "owner", 120, NOW + 121);
        worker.tick(settings, true, NOW + 121, false);
        var managed = repository.managed().getFirst();
        transport.remote.stream().filter(rule -> MANAGED_RULE.equals(rule.getString("id"))).findFirst()
                .orElseThrow().put("expression", "http.host eq \"other.example.com\"");
        assertTrue(worker.requestRemoval(managed.id(), NOW + 122));
        assertThrows(IllegalStateException.class, () -> worker.tick(settings, false, NOW + 122, false));
        assertTrue(transport.deleted.isEmpty());
        assertEquals("ownership_lost", repository.managed().getFirst().state());
    }

    private HoneypotEnforcement worker(FakeCloudflare transport) {
        return new HoneypotEnforcement(repository, new HoneypotCloudflareClient(transport::send));
    }

    private static HoneypotSettings settings(Mode mode) {
        return new HoneypotSettings(mode, new Proxy(List.of(), "X-Forwarded-For", ""), EnumSet.allOf(Rule.class),
                new Scoring(100, 600, 1800), new Enforcement(60, false, true, 5, 25),
                new Cloudflare(true, "mock", ZONE, List.of("dash.example.com"), 5, 3),
                new Notification(true, "123", false, true, true, true, 30), List.of(), 90, 365, true, true, false);
    }

    private static final class FakeCloudflare {
        final List<DataObject> remote = new ArrayList<>(List.of(DataObject.empty().put("id", FOREIGN_RULE)
                .put("ref", "other-system").put("action", "block").put("expression", "ip.src eq 8.8.8.8")));
        final List<String> deleted = new ArrayList<>();
        int posts;
        boolean loseCreateReply;
        boolean limitNext;

        HttpResponse<byte[]> send(HttpRequest request) throws IOException, InterruptedException {
            if (limitNext) {
                limitNext = false;
                return new Reply(request, 429, new byte[0], HttpHeaders.of(Map.of("Retry-After", List.of("120")), (k, v) -> true));
            }
            switch (request.method()) {
                case "POST" -> {
                    posts++;
                    var body = DataObject.fromJson(readBody(request));
                    remote.add(body.put("id", MANAGED_RULE));
                    if (loseCreateReply) throw new IOException("response lost");
                }
                case "DELETE" -> {
                    String id = request.uri().getPath().substring(request.uri().getPath().lastIndexOf('/') + 1);
                    deleted.add(id);
                    remote.removeIf(rule -> rule.getString("id").equals(id));
                }
                default -> { }
            }
            DataObject result = DataObject.empty().put("kind", "zone").put("phase", "http_request_firewall_custom")
                    .put("id", RULESET).put("rules", remote.stream().map(DataObject::toMap).toList());
            byte[] body = DataObject.empty().put("success", true).put("result", result)
                    .toString().getBytes(StandardCharsets.UTF_8);
            return new Reply(request, 200, body, HttpHeaders.of(Map.of(), (k, v) -> true));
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

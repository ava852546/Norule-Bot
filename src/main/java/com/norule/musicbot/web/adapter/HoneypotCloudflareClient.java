package com.norule.musicbot.web.adapter;

import com.norule.musicbot.domain.honeypot.HoneypotSettings.Cloudflare;
import com.norule.musicbot.domain.honeypot.IpNetwork;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class HoneypotCloudflareClient {
    private static final String API = "https://api.cloudflare.com/client/v4/";
    private static final String PHASE = "http_request_firewall_custom";
    private static final String PREFIX = "norule-honeypot-";
    private static final int MAX_RESPONSE = 4 * 1024 * 1024;

    private final Transport transport;

    public HoneypotCloudflareClient() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        this.transport = request -> {
            var future = client.sendAsync(request, ignored -> new BoundedBody());
            try {
                return future.get(request.timeout().orElseThrow().toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException expired) {
                future.cancel(true);
                throw new IOException("CLOUDFLARE_TIMEOUT");
            } catch (InterruptedException stopped) {
                future.cancel(true);
                throw stopped;
            } catch (ExecutionException failure) {
                throw new IOException("CLOUDFLARE_TRANSPORT");
            }
        };
    }

    public HoneypotCloudflareClient(Transport transport) {
        this.transport = transport;
    }

    @FunctionalInterface
    public interface Transport {
        HttpResponse<byte[]> send(HttpRequest request) throws IOException, InterruptedException;
    }

    public record Item(String id, IpNetwork network, String comment) { }

    public enum Operation { PENDING, COMPLETED, FAILED }

    public static final class Failure extends IOException {
        private final int status;
        private final long retryAfter;

        Failure(int status, long retryAfter) {
            super("CLOUDFLARE_" + status);
            this.status = status;
            this.retryAfter = retryAfter;
        }

        public int status() { return status; }
        public long retryAfter() { return retryAfter; }
    }

    public String findList(Cloudflare config) throws IOException, InterruptedException {
        // This endpoint returns all account lists. Item pagination uses a separate cursor API.
        String found = "";
        for (DataObject list : objects(call(config, "GET", lists(config), null))) {
            if (!config.listName().equals(list.getString("name"))) continue;
            if (!found.isEmpty() || !"ip".equals(list.getString("kind"))) throw new IOException("LIST_INVALID");
            found = id(list.getString("id"));
        }
        return found;
    }

    public void createList(Cloudflare config) throws IOException, InterruptedException {
        call(config, "POST", lists(config), DataObject.empty().put("kind", "ip")
                .put("name", config.listName()).put("description", "Norule-Bot Web Honeypot").toString());
    }

    public void checkItems(Cloudflare config, String listId) throws IOException, InterruptedException {
        call(config, "GET", itemsPath(config, listId) + "?per_page=1", null).getArray("result");
    }

    public List<Item> items(Cloudflare config, String listId) throws IOException, InterruptedException {
        List<Item> items = new ArrayList<>();
        var cursors = new HashSet<String>();
        String cursor = "";
        do {
            String path = itemsPath(config, listId) + "?per_page=500"
                    + (cursor.isEmpty() ? "" : "&cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8));
            DataObject page = call(config, "GET", path, null);
            for (DataObject item : objects(page)) {
                items.add(new Item(id(item.getString("id")), IpNetwork.parse(item.getString("ip")),
                        item.getString("comment", "")));
            }
            cursor = page.optObject("result_info").flatMap(info -> info.optObject("cursors"))
                    .map(value -> value.getString("after", "")).orElse("");
            if (!cursor.isEmpty() && (!cursors.add(cursor) || cursors.size() >= 5500)) {
                throw new IOException("CLOUDFLARE_PAGINATION");
            }
        } while (!cursor.isEmpty());
        return items;
    }

    public String add(Cloudflare config, String listId, String localId, String ip)
            throws IOException, InterruptedException {
        var body = DataArray.empty().add(DataObject.empty().put("ip", IpNetwork.literal(ip).getHostAddress())
                .put("comment", ownerComment(localId)));
        return operationId(call(config, "POST", itemsPath(config, listId), body.toString()));
    }

    public String delete(Cloudflare config, String listId, String itemId)
            throws IOException, InterruptedException {
        var body = DataObject.empty().put("items", DataArray.empty().add(DataObject.empty().put("id", id(itemId))));
        return operationId(call(config, "DELETE", itemsPath(config, listId), body.toString()));
    }

    public Operation operation(Cloudflare config, String operationId) throws IOException, InterruptedException {
        var result = call(config, "GET", lists(config) + "/bulk_operations/" + id(operationId), null).getObject("result");
        if (!operationId.equals(result.getString("id"))) throw new IOException("CLOUDFLARE_OPERATION_ID");
        return switch (result.getString("status")) {
            case "pending", "running" -> Operation.PENDING;
            case "completed" -> Operation.COMPLETED;
            case "failed" -> Operation.FAILED;
            default -> throw new IOException("CLOUDFLARE_OPERATION_STATUS");
        };
    }

    public String wafStatus(Cloudflare config) throws IOException, InterruptedException {
        try {
            List<DataObject> zones = zones(config);
            for (String host : config.hosts()) {
                var zone = zones.stream().filter(value -> {
                    String name = value.getString("name");
                    return host.equals(name) || host.endsWith("." + name);
                }).max(Comparator.comparingInt(value -> value.getString("name").length()));
                if (zone.isEmpty() || !"active".equals(zone.get().getString("status", ""))) return "WAF_RULE_UNVERIFIED";
                if (!hasWafRule(config, id(zone.get().getString("id")), host)) return "WAF_RULE_MISSING";
            }
            return "READY";
        } catch (Failure rejected) {
            if (rejected.status() == 401 || rejected.status() == 403) return "WAF_RULE_UNVERIFIED";
            if (rejected.status() == 404) return "WAF_RULE_MISSING";
            throw rejected;
        }
    }

    private List<DataObject> zones(Cloudflare config) throws IOException, InterruptedException {
        List<DataObject> zones = new ArrayList<>();
        for (int page = 1; page <= 100; page++) {
            var response = call(config, "GET", "zones?account.id=" + id(config.accountId())
                    + "&per_page=50&page=" + page, null);
            zones.addAll(objects(response));
            if (page >= response.getObject("result_info").getInt("total_pages")) return zones;
        }
        throw new IOException("CLOUDFLARE_PAGINATION");
    }

    private boolean hasWafRule(Cloudflare config, String zone, String host) throws IOException, InterruptedException {
        var entrypoint = call(config, "GET", "zones/" + zone + "/rulesets/phases/" + PHASE + "/entrypoint", null)
                .getObject("result");
        if (!PHASE.equals(entrypoint.getString("phase")) || !"zone".equals(entrypoint.getString("kind"))) {
            throw new IOException("CLOUDFLARE_SCOPE");
        }
        String expected = "ip.src in $" + config.listName() + " and http.host eq \"" + host + "\"";
        var rules = entrypoint.getArray("rules");
        for (int i = 0; i < rules.length(); i++) {
            var rule = rules.getObject(i);
            if (!rule.getBoolean("enabled", true)) continue;
            String action = rule.getString("action");
            // A preceding Skip may bypass this phase. Require the block above any such rule.
            if ("skip".equals(action)) return false;
            String expression = rule.getString("expression").strip().replaceAll("\\s+", " ");
            if ("block".equals(action) && (expected.equals(expression) || ("(" + expected + ")").equals(expression))) {
                return true;
            }
        }
        return false;
    }

    public static String ownerComment(String localId) {
        return PREFIX + id(localId);
    }

    private static List<DataObject> objects(DataObject response) {
        var array = response.getArray("result");
        List<DataObject> values = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) values.add(array.getObject(i));
        return values;
    }

    private static String operationId(DataObject response) {
        return id(response.getObject("result").getString("operation_id"));
    }

    private static String lists(Cloudflare config) {
        return "accounts/" + id(config.accountId()) + "/rules/lists";
    }

    private static String itemsPath(Cloudflare config, String listId) {
        return lists(config) + "/" + id(listId) + "/items";
    }

    private DataObject call(Cloudflare config, String method, String path, String body)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(API + path))
                .timeout(Duration.ofSeconds(config.timeoutSeconds()))
                .header("Authorization", "Bearer " + config.token()).header("Accept", "application/json");
        if (body != null) builder.header("Content-Type", "application/json");
        HttpResponse<byte[]> reply = transport.send(builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build());
        int code = reply.statusCode();
        if (code < 200 || code >= 300) {
            throw new Failure(code, reply.headers().firstValue("Retry-After")
                    .map(HoneypotCloudflareClient::retrySeconds).orElse(0L));
        }
        try {
            var response = DataObject.fromJson(new String(reply.body(), StandardCharsets.UTF_8));
            if (!response.getBoolean("success", false)) throw new IOException("CLOUDFLARE_RESPONSE");
            return response;
        } catch (RuntimeException invalid) {
            throw new IOException("CLOUDFLARE_RESPONSE");
        }
    }

    private static String id(String value) {
        if (!value.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("CLOUDFLARE_ID");
        return value;
    }

    private static long retrySeconds(String value) {
        try {
            return Math.max(1, Long.parseLong(value));
        } catch (NumberFormatException ignored) {
            try {
                return Math.max(1, ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond()
                        - Instant.now().getEpochSecond());
            } catch (java.time.DateTimeException invalid) {
                return 0;
            }
        }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> body = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private long size;

        @Override
        public CompletionStage<byte[]> getBody() { return body.getBody(); }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            body.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) size += buffer.remaining();
            if (size > MAX_RESPONSE) {
                subscription.cancel();
                body.onError(new IOException("CLOUDFLARE_BODY_LIMIT"));
            } else {
                body.onNext(buffers);
            }
        }

        @Override
        public void onError(Throwable error) { body.onError(error); }

        @Override
        public void onComplete() { body.onComplete(); }
    }
}

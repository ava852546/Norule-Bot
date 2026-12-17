package com.norule.musicbot.web.adapter;

import com.norule.musicbot.domain.honeypot.HoneypotSettings.Cloudflare;
import com.norule.musicbot.domain.honeypot.IpNetwork;
import net.dv8tion.jda.api.utils.data.DataObject;

import java.io.IOException;
import java.net.URI;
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
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

public final class HoneypotCloudflareClient {
    private static final String API = "https://api.cloudflare.com/client/v4/zones/";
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

    public record Rule(String id, String ref, String expression, String action, boolean enabled) {
        public boolean matches(String localId, String expected) {
            return ref.equals(PREFIX + localId) && enabled && action.equals("block") && expression.equals(expected);
        }
    }

    public record Ruleset(String id, List<Rule> rules) { }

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

    public static String expression(String ip, List<String> hosts) {
        String address = IpNetwork.literal(ip).getHostAddress();
        if (hosts.isEmpty() || hosts.stream().anyMatch(host -> !host.matches("[a-z0-9.-]{1,253}"))) {
            throw new IllegalArgumentException("INVALID_HOSTS");
        }
        return "(http.host in {" + hosts.stream().map(host -> "\"" + host + "\"").collect(Collectors.joining(" "))
                + "} and ip.src eq " + address + ")";
    }

    public Ruleset inspect(Cloudflare config) throws IOException, InterruptedException {
        DataObject result = call(config, "GET", "/rulesets/phases/" + PHASE + "/entrypoint", null);
        if (!PHASE.equals(result.getString("phase", "")) || !"zone".equals(result.getString("kind", ""))) {
            throw new IOException("CLOUDFLARE_SCOPE");
        }
        // Absence of the rules array is ambiguous and cannot prove that a resource was removed.
        var rules = result.getArray("rules");
        if (rules.length() > 1000) throw new IOException("CLOUDFLARE_CAPACITY");
        List<Rule> parsed = new ArrayList<>();
        for (int i = 0; i < rules.length(); i++) {
            var rule = rules.getObject(i);
            parsed.add(new Rule(id(rule.getString("id")), rule.getString("ref", ""), rule.getString("expression", ""),
                    rule.getString("action", ""), rule.getBoolean("enabled", true)));
        }
        return new Ruleset(id(result.getString("id")), List.copyOf(parsed));
    }

    public void create(Cloudflare config, String ruleset, String localId, String expression)
            throws IOException, InterruptedException {
        String ref = PREFIX + localId;
        call(config, "POST", "/rulesets/" + id(ruleset) + "/rules", DataObject.empty()
                .put("ref", ref).put("description", ref).put("action", "block").put("enabled", true)
                .put("expression", expression));
    }

    public void delete(Cloudflare config, String ruleset, Rule rule)
            throws IOException, InterruptedException {
        call(config, "DELETE", "/rulesets/" + id(ruleset) + "/rules/" + id(rule.id()), null);
    }

    private DataObject call(Cloudflare config, String method, String path, DataObject body)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(API + id(config.zone()) + path))
                .timeout(Duration.ofSeconds(config.timeoutSeconds()))
                .header("Authorization", "Bearer " + config.token()).header("Accept", "application/json");
        if (body != null) builder.header("Content-Type", "application/json");
        HttpResponse<byte[]> reply = transport.send(builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.toString())).build());
        int code = reply.statusCode();
        if (code < 200 || code >= 300) {
            throw new Failure(code, reply.headers().firstValue("Retry-After")
                    .map(HoneypotCloudflareClient::retrySeconds).orElse(0L));
        }
        try {
            var response = DataObject.fromJson(new String(reply.body(), StandardCharsets.UTF_8));
            if (!response.getBoolean("success", false)) throw new IOException("CLOUDFLARE_RESPONSE");
            return response.getObject("result");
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

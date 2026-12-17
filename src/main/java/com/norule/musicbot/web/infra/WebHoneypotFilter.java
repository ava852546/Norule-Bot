package com.norule.musicbot.web.infra;

import com.norule.musicbot.domain.honeypot.HoneypotSettings;
import com.norule.musicbot.domain.honeypot.HoneypotSettings.Mode;
import com.norule.musicbot.domain.honeypot.IpNetwork;
import com.norule.musicbot.domain.honeypot.RequestDetection.Result;
import com.norule.musicbot.web.ops.WebHoneypotOps;
import com.norule.musicbot.web.ops.WebHoneypotOps.Observation;
import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

final class WebHoneypotFilter extends Filter {
    private final WebHoneypotOps ops;
    private static final String EDGE_PROOF = "X-Norule-Edge-Proof";

    record Source(InetAddress ip, boolean verified) { }

    WebHoneypotFilter(WebHoneypotOps ops) {
        this.ops = ops;
    }

    @Override
    public String description() { return "Dashboard Honeypot"; }

    @Override
    public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
        HoneypotSettings settings = ops.settings();
        if (settings == null || settings.mode() == Mode.DISABLED) {
            chain.doFilter(exchange);
            return;
        }

        Source source = null;
        Result result = null;
        String dashboard = "";
        try {
            String host = exchange.getRequestHeaders().getFirst("Host");
            dashboard = ops.dashboardHost();
            boolean matchingHost = host != null && !dashboard.isEmpty()
                    && (host.equalsIgnoreCase(dashboard) || host.equalsIgnoreCase(dashboard + ":443"))
                    && matchesProof(exchange.getRequestHeaders().get(EDGE_PROOF), settings.proxy().edgeProof());
            source = source(exchange.getRemoteAddress(), exchange.getRequestHeaders().get(settings.proxy().header()),
                    settings.proxy().trusted(), matchingHost);
            if (source.verified()) ops.verified(settings, dashboard);
            var uri = exchange.getRequestURI();
            result = ops.inspect(exchange.getRequestMethod(), uri.getRawPath(), uri.getRawQuery(), settings);
        } catch (RuntimeException failure) {
            ops.detectionFailed();
        }

        try {
            if (result != null && result.trap()) {
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
            } else {
                chain.doFilter(exchange);
            }
        } finally {
            if (result != null && source != null && source.ip() != null
                    && (result.rule() != null || result.oauth() || result.apiCandidate())) {
                ops.offer(new Observation(settings, source.ip(), source.verified(), result, exchange.getResponseCode(),
                        java.time.Instant.now().getEpochSecond(), dashboard));
            }
        }
    }

    static boolean matchesProof(List<String> supplied, String expected) {
        return expected.length() == 64 && supplied != null && supplied.size() == 1
                && supplied.getFirst().length() == 64
                && MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                        supplied.getFirst().getBytes(StandardCharsets.UTF_8));
    }

    // Nginx replaces this header with a single authenticated address. Chains and duplicate headers
    // are ambiguous at this boundary, even when the socket peer is in the allowlist.
    static Source source(InetSocketAddress socket, List<String> header, List<IpNetwork> trusted, boolean hostMatches) {
        InetAddress peer = socket == null ? null : socket.getAddress();
        if (peer == null || !hostMatches || header == null || header.size() != 1
                || trusted.stream().noneMatch(network -> network.contains(peer))) return new Source(peer, false);
        try {
            InetAddress visitor = IpNetwork.literal(header.getFirst().trim());
            if (IpNetwork.publicAddress(visitor) && trusted.stream().noneMatch(network -> network.contains(visitor))) {
                return new Source(visitor, true);
            }
        } catch (IllegalArgumentException invalid) {
            // Ignore a malformed assertion and keep the socket peer for observation.
        }
        return new Source(peer, false);
    }
}

package com.norule.musicbot.web.infra;

import com.norule.musicbot.domain.honeypot.IpNetwork;
import com.norule.musicbot.domain.honeypot.RequestDetection;
import com.norule.musicbot.domain.honeypot.RequestDetection.Rule;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.EnumSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WebHoneypotFilterTest {
    private final RequestDetection detection = new RequestDetection();
    private final EnumSet<Rule> rules = EnumSet.allOf(Rule.class);

    @Test
    void onlyAcceptsOnePublicIpFromTheConfiguredSocketAndHost() {
        var loopback = new InetSocketAddress(IpNetwork.literal("127.0.0.1"), 1234);
        var dockerNat = new InetSocketAddress(IpNetwork.literal("172.18.0.1"), 1234);
        var direct = new InetSocketAddress(IpNetwork.literal("9.9.9.9"), 1234);
        var trusted = List.of(IpNetwork.parse("127.0.0.1/32"));

        var ipv6 = WebHoneypotFilter.source(loopback, List.of("2606:4700:4700::1111"), trusted, true);
        assertTrue(ipv6.verified());
        assertEquals(IpNetwork.literal("2606:4700:4700::1111"), ipv6.ip());
        var mapped = WebHoneypotFilter.source(loopback, List.of("::ffff:9.9.9.9"), trusted, true);
        assertEquals("9.9.9.9", mapped.ip().getHostAddress());
        assertFalse(WebHoneypotFilter.source(direct, List.of("8.8.8.8"), trusted, true).verified());
        assertFalse(WebHoneypotFilter.source(loopback, List.of("8.8.8.8", "9.9.9.9"), trusted, true).verified());
        assertFalse(WebHoneypotFilter.source(loopback, List.of("8.8.8.8, 9.9.9.9"), trusted, true).verified());
        assertFalse(WebHoneypotFilter.source(loopback, List.of("192.168.0.2"), trusted, true).verified());
        assertFalse(WebHoneypotFilter.source(loopback, List.of("8.8.8.8"), trusted, false).verified());
        assertFalse(WebHoneypotFilter.source(loopback, List.of("2130706433"), trusted, true).verified());
        String clientIp = "9.9.9.9";
        assertFalse(WebHoneypotFilter.source(dockerNat, List.of(clientIp), trusted, true).verified());
        assertTrue(WebHoneypotFilter.source(dockerNat, List.of(clientIp),
                List.of(IpNetwork.parse("172.18.0.1/32")), true).verified());
        assertEquals(clientIp, WebHoneypotFilter.source(dockerNat, List.of(clientIp),
                List.of(IpNetwork.parse("172.18.0.1/32")), true).ip().getHostAddress());
        assertTrue(WebHoneypotFilter.source(loopback, List.of("2001:4860:4860::8888"), trusted, true).verified());
        assertThrows(IllegalArgumentException.class, () -> IpNetwork.literal("999.9.9.9"));
        assertThrows(IllegalArgumentException.class, () -> IpNetwork.parse("::ffff:9.9.9.9/24"));
        assertEquals("9.9.9.0/24", IpNetwork.parse("::ffff:9.9.9.9/120").canonical());
        String proof = "ab".repeat(32);
        assertTrue(WebHoneypotFilter.matchesProof(List.of(proof), proof));
        assertFalse(WebHoneypotFilter.matchesProof(List.of(proof, proof), proof));
        assertFalse(WebHoneypotFilter.matchesProof(List.of("bb".repeat(32)), proof));
        assertFalse(WebHoneypotFilter.matchesProof(List.of(proof), ""));
    }

    @Test
    void matchesNormalizedRequestsAndChoosesOneHighestConfidenceRule() {
        assertEquals(Rule.SENSITIVE, detection.inspect("GET", "/%252EENV", null, rules).rule());
        assertEquals(Rule.WORDPRESS, detection.inspect("GET", "/WP-LOGIN.PHP", null, rules).rule());
        var trap = detection.inspect("GET", RequestDetection.TRAP, "query-is-not-recorded", rules);
        assertTrue(trap.trap());
        assertEquals(Rule.TRAP, trap.rule());
        assertFalse(detection.inspect("GET", RequestDetection.TRAP, null, EnumSet.noneOf(Rule.class)).trap());
    }

    @Test
    void leavesOauthAndDashboardContentAlone() {
        assertNull(detection.inspect("GET", "/auth/callback", "code=opaque", rules).rule());
        assertNull(detection.inspect("GET", "/web/dashboard/_nuxt/chunk.js", null, rules).rule());
        assertNull(detection.inspect("POST", "/api/short", "url=https%3A%2F%2Fexample.com", rules).rule());
        assertFalse(detection.inspect("GET", "/random-404", null, rules).apiCandidate());
        assertFalse(detection.inspect("GET", "/api/guild/123/settings/overview", null, rules).apiCandidate());
        assertTrue(detection.inspect("GET", "/api/missing", null, rules).apiCandidate());
        assertEquals(Rule.MALFORMED, detection.inspect("GET", "/" + "a".repeat(2048), null, rules).rule());
    }
}

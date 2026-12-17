package com.norule.musicbot.config;

import com.norule.musicbot.domain.honeypot.HoneypotSettings.Mode;
import com.norule.musicbot.domain.honeypot.IpNetwork;
import com.norule.musicbot.domain.honeypot.RequestDetection.Rule;
import com.norule.musicbot.web.adapter.HoneypotDropFeed;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HoneypotConfigFileTest {
    @TempDir Path directory;

    @Test
    void bootstrapsMonitorAndPersistsSafeOwnerEditsWithoutExpandingSecrets() throws Exception {
        Path yaml = directory.resolve("config").resolve("honeypot.yml");
        String token = "mock_token_12345678901234567890";
        var file = new HoneypotConfigFile(yaml, Map.of("CF_API_TOKEN", token)::get);
        assertEquals(Mode.MONITOR, file.load().mode());
        assertEquals(token, file.load().cloudflare().token());
        assertFalse(file.load().toString().contains(token));
        file.update(Map.of("mode", "enforce", "threshold", 140, "rules", Map.of("wordpress", false)));
        file.whitelist("::ffff:9.9.9.9", true);
        var reloaded = file.load();
        assertEquals(Mode.ENFORCE, reloaded.mode());
        assertEquals(140, reloaded.scoring().threshold());
        assertFalse(reloaded.rules().contains(Rule.WORDPRESS));
        assertTrue(reloaded.whitelist().getFirst().contains(IpNetwork.literal("9.9.9.9")));
        assertFalse(Files.readString(yaml).contains(token));
        assertTrue(Files.readString(yaml).contains("$" + "{CF_API_TOKEN}"));
        file.whitelist("9.9.9.9/32", false);
        assertTrue(file.load().whitelist().isEmpty());
    }

    @Test
    void rejectsBadConfigVersionsAndDangerousSettingsWithoutOverwriting() throws Exception {
        Path yaml = directory.resolve("honeypot.yml");
        var file = new HoneypotConfigFile(yaml, name -> null);
        file.load();
        String original = Files.readString(yaml);
        assertThrows(IllegalArgumentException.class, () -> file.update(Map.of("threshold", 0)));
        assertEquals(original, Files.readString(yaml));
        Files.writeString(yaml, original.replace("trusted-proxies: []", "trusted-proxies: [0.0.0.0/0]"));
        assertThrows(IllegalArgumentException.class, file::load);
        Files.writeString(yaml, original.replace("version: 1", "version: 9"));
        assertThrows(IllegalArgumentException.class, file::load);
    }

    @Test
    void permitsRealIpHeaderOnlyWithTheSameTrustedProxyBoundary() throws Exception {
        Path yaml = directory.resolve("honeypot.yml");
        var file = new HoneypotConfigFile(yaml, Map.of("NORULE_HONEYPOT_EDGE_PROOF", "ab".repeat(32))::get);
        file.load();
        String original = Files.readString(yaml);
        Files.writeString(yaml, original
                .replace("trusted-proxies: []", "trusted-proxies: [172.18.0.1/32]")
                .replace("client-ip-header: X-Forwarded-For", "client-ip-header: X-Real-IP"));
        var loaded = file.load();
        assertEquals("X-Real-IP", loaded.proxy().header());
        assertEquals("ab".repeat(32), loaded.proxy().edgeProof());
        assertEquals(1, loaded.proxy().trusted().size());
    }

    @Test
    void usesOnlyFreshOptionalDropFeedForContext() throws Exception {
        Files.writeString(directory.resolve("drop_v4.json"), """
                {"cidr":"9.9.9.0/24","sblid":"TEST"}
                {"type":"metadata","timestamp":123456}
                """);
        var fresh = HoneypotDropFeed.load(directory, 124_000);
        assertTrue(fresh.matches(IpNetwork.literal("9.9.9.9"), 124_000));
        assertFalse(fresh.matches(IpNetwork.literal("8.8.8.8"), 124_000));
        assertFalse(fresh.matches(IpNetwork.literal("9.9.9.9"), 123_456 + 93_601));
    }
}

package com.norule.musicbot.domain.honeypot;

import java.util.List;
import java.util.Set;

public record HoneypotSettings(Mode mode, Proxy proxy, Set<RequestDetection.Rule> rules, Scoring scoring,
                               Enforcement enforcement, Cloudflare cloudflare, Notification notification,
                               List<IpNetwork> whitelist, int eventDays, int blockDays, boolean logErrors,
                               boolean dashboard, boolean spamhausDrop) {
    public enum Mode { DISABLED, MONITOR, ENFORCE }

    public record Proxy(List<IpNetwork> trusted, String header, String edgeProof) {
        @Override
        public String toString() {
            return "Proxy[header=" + header + ", edgeProofConfigured=" + !edgeProof.isEmpty() + "]";
        }
    }

    public record Scoring(int threshold, int windowSeconds, int resetSeconds) { }

    public record Enforcement(int durationSeconds, boolean permanent, boolean autoUnban,
                              int perMinute, int maxActive) { }

    public record Cloudflare(boolean enabled, String token, String zone, List<String> hosts,
                             int timeoutSeconds, int maxRetries) {
        public boolean configured() {
            return enabled && !token.isEmpty() && !zone.isEmpty() && !hosts.isEmpty();
        }

        @Override
        public String toString() {
            return "Cloudflare[configured=" + configured() + "]";
        }
    }

    public record Notification(boolean enabled, String channel, boolean detection, boolean block,
                               boolean unblock, boolean error, int cooldownSeconds) { }
}

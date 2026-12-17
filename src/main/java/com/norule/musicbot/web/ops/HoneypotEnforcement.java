package com.norule.musicbot.web.ops;

import com.norule.musicbot.domain.honeypot.HoneypotSettings;
import com.norule.musicbot.domain.honeypot.IpNetwork;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository.Block;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository.Event;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository.Notice;
import com.norule.musicbot.web.adapter.HoneypotCloudflareClient;
import com.norule.musicbot.web.adapter.HoneypotCloudflareClient.Ruleset;
import com.norule.musicbot.web.adapter.HoneypotCloudflareClient.Rule;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

final class HoneypotEnforcement {
    private final WebHoneypotRepository repository;
    private final HoneypotCloudflareClient client;
    private volatile String health = "CLOUDFLARE_UNCHECKED";
    private long retryAt;
    private long nextSync;

    HoneypotEnforcement(WebHoneypotRepository repository, HoneypotCloudflareClient client) {
        this.repository = repository;
        this.client = client;
    }

    String health() { return health; }

    void changed() {
        health = "CLOUDFLARE_UNCHECKED";
        nextSync = 0;
        // Keep provider-wide Retry-After across reloads.
    }

    boolean reserve(HoneypotSettings settings, Event event, String ip, String actor, int seconds, long now)
            throws SQLException {
        var policy = settings.enforcement();
        if (event == null && seconds != 0 && (seconds < 60 || seconds > 2_592_000)) {
            throw new IllegalArgumentException("INVALID_DURATION");
        }
        long expires = event != null ? (policy.permanent() ? 0 : now + policy.durationSeconds())
                : (seconds == 0 ? 0 : now + seconds);
        if (expires == 0 && !policy.permanent()) throw new IllegalArgumentException("INVALID_DURATION");
        var config = settings.cloudflare();
        Block block = new Block(UUID.randomUUID().toString().replace("-", ""), ip, config.zone(), "",
                HoneypotCloudflareClient.expression(ip, config.hosts()), "", event == null ? actor : "automatic",
                event == null ? "manual" : event.rule(), event == null ? 0 : event.id(), now, expires, now, "pending", 0);
        return repository.reserve(block, policy.perMinute(), policy.maxActive(), now);
    }

    boolean requestRemoval(String id, long now) throws SQLException {
        for (Block block : repository.managed()) {
            if (block.id().equals(id)) {
                repository.transition(block, "removing", block.remoteId(), 0, 0, now, null);
                return true;
            }
        }
        return false;
    }

    void probe(HoneypotSettings settings, long now) throws InterruptedException {
        if (now < retryAt) throw new IllegalStateException(health);
        try {
            client.inspect(settings.cloudflare());
            health = "OK";
        } catch (IOException | IllegalArgumentException | net.dv8tion.jda.api.exceptions.ParsingException failure) {
            recordFailure(failure, now, 1);
            throw new IllegalStateException(health);
        }
    }

    void tick(HoneypotSettings settings, boolean canCreate, long now, boolean force)
            throws SQLException, InterruptedException {
        if (!settings.cloudflare().configured() || now < retryAt) return;
        List<Block> jobs = repository.ready(now, settings.enforcement().autoUnban(), true);
        if (!force && jobs.isEmpty() && now < nextSync) return;
        Block job = null;
        try {
            var config = settings.cloudflare();
            Ruleset snapshot = client.inspect(config);
            health = "OK";
            for (Block block : jobs) {
                job = block;
                if (!block.zone().equals(config.zone())) {
                    mark(block, "ownership_lost", block.remoteId(), now, null);
                    job = null;
                    continue;
                }
                // Read the current remote state before every write, including retry after an ambiguous response.
                apply(settings, block, snapshot, canCreate, now);
                job = null;
                // Each subsequent operation needs its own fresh snapshot; keep one write per tick.
                return;
            }
            nextSync = now + 60;
            for (Block block : repository.managed()) {
                if ("active".equals(block.state()) && block.zone().equals(config.zone())) {
                    job = block;
                    var owned = find(block, snapshot);
                    if (owned == null) mark(block, "removed", block.remoteId(), now, notice(settings, block, "unblocked"));
                    job = null;
                }
            }
        } catch (OwnershipChanged mismatch) {
            if (job != null) mark(job, "ownership_lost", job.remoteId(), now, null);
            health = "CLOUDFLARE_OWNERSHIP";
            retryAt = now + 60;
            throw new IllegalStateException(health);
        } catch (IOException | IllegalArgumentException | net.dv8tion.jda.api.exceptions.ParsingException failure) {
            int attempts = job == null ? 1 : job.attempts() + 1;
            int status = recordFailure(failure, now, attempts);
            if (job != null) {
                boolean retryable = status == 0 || status == 429 || status >= 500;
                String state = retryable && attempts <= settings.cloudflare().maxRetries()
                        ? ("active".equals(job.state()) ? "removing" : job.state()) : "review";
                repository.transition(job, state, job.remoteId(), attempts, retryAt, now, null);
            }
            throw new IllegalStateException(health);
        }
    }

    private int recordFailure(Exception failure, long now, int attempts) {
        int status = failure instanceof HoneypotCloudflareClient.Failure response ? response.status() : 0;
        long requested = failure instanceof HoneypotCloudflareClient.Failure response ? response.retryAfter() : 0;
        long delay = Math.max(requested, Math.min(300, 15L << Math.min(attempts - 1, 5)));
        retryAt = now + Math.min(delay, Long.MAX_VALUE - now);
        health = status == 429 ? "CLOUDFLARE_RATE_LIMIT" : (status == 401 || status == 403
                ? "CLOUDFLARE_AUTH" : "CLOUDFLARE_UNAVAILABLE");
        return status;
    }

    private void apply(HoneypotSettings settings, Block block, Ruleset snapshot, boolean canCreate, long now)
            throws IOException, SQLException, InterruptedException, OwnershipChanged {
        Rule owned = find(block, snapshot);
        var config = settings.cloudflare();
        if ("pending".equals(block.state())) {
            if (owned == null && canCreate && eligible(settings, block, now)) {
                if (snapshot.rules().stream().anyMatch(rule -> rule.enabled() && "block".equals(rule.action())
                        && block.expression().equals(rule.expression()))) {
                    mark(block, "external", "", now, null);
                    return;
                }
                if (block.ruleset().isEmpty()) repository.attachRuleset(block, snapshot.id(), now);
                client.create(config, snapshot.id(), block.id(), block.expression());
                owned = find(block, client.inspect(config), snapshot.id());
                if (owned == null) throw new IOException("CLOUDFLARE_UNCONFIRMED");
            }
            if (owned == null) {
                // A temporary degradation must not later replay stale requests.
                if (!eligible(settings, block, now) || settings.mode() != HoneypotSettings.Mode.ENFORCE) {
                    mark(block, "cancelled", "", now, null);
                } else {
                    repository.transition(block, "pending", "", block.attempts(), now + 15, now, null);
                }
                return;
            }
            mark(block, "active", owned.id(), now, notice(settings, block, "blocked"));
            return;
        }
        if (owned != null) {
            if (!"removing".equals(block.state())) {
                repository.transition(block, "removing", owned.id(), 0, 0, now, null);
            }
            client.delete(config, snapshot.id(), owned);
            if (find(block, client.inspect(config)) != null) throw new IOException("CLOUDFLARE_UNCONFIRMED");
        }
        mark(block, "removed", block.remoteId().isBlank() && owned != null ? owned.id() : block.remoteId(), now,
                owned != null || !block.remoteId().isBlank() ? notice(settings, block, "unblocked") : null);
    }

    private static boolean eligible(HoneypotSettings settings, Block block, long now) {
        var ip = IpNetwork.literal(block.ip());
        boolean enabled = !"automatic".equals(block.source())
                || settings.rules().contains(com.norule.musicbot.domain.honeypot.RequestDetection.Rule.byId(block.reason()));
        return block.created() >= now - 600 && (block.expires() == 0 || block.expires() > now)
                && enabled && IpNetwork.publicAddress(ip)
                && settings.whitelist().stream().noneMatch(network -> network.contains(ip))
                && block.expression().equals(HoneypotCloudflareClient.expression(block.ip(), settings.cloudflare().hosts()));
    }

    private static Rule find(Block block, Ruleset snapshot) throws OwnershipChanged {
        return find(block, snapshot, block.ruleset());
    }

    private static Rule find(Block block, Ruleset snapshot, String boundRuleset) throws OwnershipChanged {
        if (!boundRuleset.isEmpty() && !boundRuleset.equals(snapshot.id())) throw new OwnershipChanged();
        Rule match = null;
        for (Rule candidate : snapshot.rules()) {
            boolean sameRef = candidate.ref().equals("norule-honeypot-" + block.id());
            boolean sameId = candidate.id().equals(block.remoteId());
            if (sameRef || sameId) {
                if (match != null || !candidate.matches(block.id(), block.expression())
                        || (!block.remoteId().isBlank() && !sameId)) throw new OwnershipChanged();
                // A local zero-write reservation cannot own any remote object.
                if (boundRuleset.isEmpty()) throw new OwnershipChanged();
                match = candidate;
            }
        }
        return match;
    }

    private void mark(Block block, String state, String remoteId, long now, Notice notice) throws SQLException {
        repository.transition(block, state, remoteId, 0, 0, now, notice);
    }

    private static Notice notice(HoneypotSettings settings, Block block, String kind) {
        var notification = settings.notification();
        if (settings.mode() == HoneypotSettings.Mode.DISABLED || !notification.enabled()
                || notification.channel().isEmpty()
                || ("blocked".equals(kind) ? !notification.block() : !notification.unblock())) {
            return null;
        }
        var rule = "manual".equals(block.reason()) ? null
                : com.norule.musicbot.domain.honeypot.RequestDetection.Rule.byId(block.reason());
        // Use the hostname expression's stored scope for a prior configuration's rules.
        String scope = block.expression().substring("(http.host in {".length(), block.expression().indexOf('}'))
                .replace("\"", "").replace(" ", ", ");
        return new Notice(0, kind, block.ip(), block.reason(), rule == null ? "" : rule.safePath(),
                rule == null ? 0 : rule.score(), block.expires(), 0, scope);
    }

    private static final class OwnershipChanged extends Exception { }
}

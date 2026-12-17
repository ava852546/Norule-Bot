package com.norule.musicbot.web.ops;

import com.norule.musicbot.domain.honeypot.HoneypotSettings;
import com.norule.musicbot.domain.honeypot.HoneypotSettings.Mode;
import com.norule.musicbot.domain.honeypot.IpNetwork;
import com.norule.musicbot.domain.honeypot.RequestDetection.Rule;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository.Block;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository.Event;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository.Notice;
import com.norule.musicbot.web.adapter.HoneypotCloudflareClient;
import com.norule.musicbot.web.adapter.HoneypotCloudflareClient.Item;
import com.norule.musicbot.web.adapter.HoneypotCloudflareClient.Operation;
import net.dv8tion.jda.api.exceptions.ParsingException;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

final class HoneypotEnforcement {
    private final WebHoneypotRepository repository;
    private final HoneypotCloudflareClient client;
    private volatile String health = "CLOUDFLARE_UNCHECKED";
    private volatile String listHealth = "CLOUDFLARE_UNCHECKED";
    private long retryAt;
    private long nextSync;
    private String listId = "";

    HoneypotEnforcement(WebHoneypotRepository repository, HoneypotCloudflareClient client) {
        this.repository = repository;
        this.client = client;
    }

    String health() { return health; }
    String listHealth() { return listHealth; }

    void changed() {
        health = "CLOUDFLARE_UNCHECKED";
        listHealth = health;
        listId = "";
        nextSync = 0;
        // Keep provider-wide Retry-After across reloads.
    }

    boolean reserve(HoneypotSettings settings, Event event, String ip, String actor, int seconds, long now)
            throws SQLException {
        if (settings.mode() != HoneypotSettings.Mode.ENFORCE || !settings.cloudflare().configured()) return false;
        var address = IpNetwork.literal(ip);
        if (!IpNetwork.publicAddress(address) || settings.whitelist().stream().anyMatch(network -> network.contains(address))) {
            return false;
        }
        ip = address.getHostAddress();
        if (event != null && (!event.verified() || !ip.equals(event.ip()))) return false;
        var policy = settings.enforcement();
        if (event == null && seconds != 0 && (seconds < 60 || seconds > 2_592_000)) {
            throw new IllegalArgumentException("INVALID_DURATION");
        }
        long expires = event != null ? (policy.permanent() ? 0 : now + policy.durationSeconds())
                : (seconds == 0 ? 0 : now + seconds);
        if (expires == 0 && !policy.permanent()) throw new IllegalArgumentException("INVALID_DURATION");
        var config = settings.cloudflare();
        Block block = new Block(UUID.randomUUID().toString().replace("-", ""), ip, "", "",
                scope(settings), "", event == null ? actor : "automatic", event == null ? "manual" : event.rule(),
                event == null ? 0 : event.id(), now, expires, now, "pending", 0,
                config.accountId(), config.listName(), "", "", "", 0);
        return repository.reserve(block, policy.perMinute(), policy.maxActive(), now);
    }

    boolean requestRemoval(String id, long now) throws SQLException {
        for (Block block : repository.managed()) {
            if (!block.id().equals(id) || block.legacy()) continue;
            if (!block.canRequestRemoval()) return "removing".equals(block.state());
            if ("pending".equals(block.state())) {
                mark(block, "cancelled", "", now, null);
            } else {
                repository.transition(block, "removing", block.itemId(), 0, 0, now, null);
            }
            return true;
        }
        return false;
    }

    void probe(HoneypotSettings settings, long now) throws InterruptedException {
        if (now < retryAt) throw new IllegalStateException(health);
        try {
            inspect(settings, false);
        } catch (IOException | IllegalArgumentException | ParsingException failure) {
            recordFailure(failure, now, 1);
        }
        if (!"READY".equals(health)) throw new IllegalStateException(health);
    }

    private void inspect(HoneypotSettings settings, boolean allowListCreation) throws IOException, InterruptedException {
        var config = settings.cloudflare();
        String status = config.configurationStatus();
        if (!status.isEmpty()) {
            listHealth = status;
            health = status;
            listId = "";
            return;
        }
        listHealth = "CLOUDFLARE_UNCHECKED";
        listId = client.findList(config);
        if (listId.isEmpty() && allowListCreation && config.autoCreateList()) {
            try {
                client.createList(config);
            } catch (HoneypotCloudflareClient.Failure rejected) {
                if (rejected.status() != 400 && rejected.status() != 409 && rejected.status() != 422) throw rejected;
                listId = client.findList(config);
                if (listId.isEmpty()) {
                    listHealth = "LIST_CREATE_REJECTED";
                    health = listHealth;
                    return;
                }
            }
            if (listId.isEmpty()) listId = client.findList(config);
        }
        if (listId.isEmpty()) {
            listHealth = "LIST_NOT_FOUND";
            health = listHealth;
            return;
        }
        client.checkItems(config, listId);
        listHealth = "LIST_READY";
        health = client.wafStatus(config);
    }

    void tick(HoneypotSettings settings, boolean proxyAndStorageReady, long now, boolean force)
            throws SQLException, InterruptedException {
        if (now < retryAt) return;
        var config = settings.cloudflare();
        boolean allowWrites = proxyAndStorageReady && settings.mode() == Mode.ENFORCE;
        Block job = null;
        try {
            boolean sync = force || now >= nextSync;
            if (sync) {
                inspect(settings, allowWrites);
                nextSync = now + 60;
            }
            if (!"LIST_READY".equals(listHealth)) return;
            var jobs = repository.ready(now, settings.enforcement().autoUnban(), config.accountId(), config.listName());
            if (!jobs.isEmpty()) {
                job = jobs.getFirst();
                // Resolve the current name-to-ID binding again before touching an item.
                if (!sync) inspect(settings, false);
                if ("LIST_READY".equals(listHealth)) apply(settings, job, allowWrites && "READY".equals(health)
                        && job.attempts() <= config.maxRetries(), now);
            } else if (sync) {
                reconcileActive(settings, now);
            }
        } catch (OwnershipChanged mismatch) {
            mark(job, "ownership_lost", job.itemId(), now, null);
            health = "CLOUDFLARE_OWNERSHIP";
            nextSync = 0;
        } catch (IOException | IllegalArgumentException | ParsingException failure) {
            int attempts = job == null ? 1 : Math.min(100, job.attempts() + 1);
            int status = recordFailure(failure, now, attempts);
            nextSync = 0;
            if (job != null) {
                boolean retryable = status == 0 || status == 404 || status == 409 || status == 429 || status >= 500;
                String state = retryable ? ("active".equals(job.state()) ? "removing" : job.state()) : "review";
                repository.transition(job, state, job.itemId(), attempts, retryAt, now, null);
            }
        }
    }

    private int recordFailure(Exception failure, long now, int attempts) {
        int status = failure instanceof HoneypotCloudflareClient.Failure response ? response.status() : 0;
        long requested = failure instanceof HoneypotCloudflareClient.Failure response ? response.retryAfter() : 0;
        long delay = Math.max(requested, Math.min(300, 15L << Math.min(attempts - 1, 5)));
        retryAt = now + Math.min(delay, Long.MAX_VALUE - now);
        health = switch (status) {
            case 401, 403 -> "LIST_PERMISSION_DENIED";
            case 429 -> "CLOUDFLARE_RATE_LIMITED";
            default -> "CLOUDFLARE_UNAVAILABLE";
        };
        if (!"LIST_READY".equals(listHealth) || status == 401 || status == 403) listHealth = health;
        return status;
    }

    private void apply(HoneypotSettings settings, Block block, boolean canWrite, long now)
            throws IOException, SQLException, InterruptedException, OwnershipChanged {
        var config = settings.cloudflare();
        if (!block.listId().isEmpty() && !block.listId().equals(listId)) throw new OwnershipChanged();

        Operation operation = null;
        if (!block.operationId().isEmpty()) {
            try {
                operation = client.operation(config, block.operationId());
            } catch (HoneypotCloudflareClient.Failure failure) {
                if (failure.status() != 404) throw failure;
                // Cloudflare may no longer know the operation. Reconcile without resubmitting it.
                operation = Operation.COMPLETED;
            }
            if (operation == Operation.PENDING) {
                repository.operation(block, block.operationId(), now + 5);
                return;
            }
        }

        List<Item> items = client.items(config, listId);
        Item owned = ownedItem(block, items);
        var address = IpNetwork.literal(block.ip());
        boolean covered = items.stream().anyMatch(item -> item != owned && item.network().contains(address));
        if ("pending".equals(block.state())) {
            boolean eligible = eligible(settings, block, now);
            if (owned != null) {
                if ("READY".equals(health) && eligible) {
                    mark(block, "active", owned.id(), now, notice(settings, block, "blocked"));
                } else if (!eligible || settings.mode() != Mode.ENFORCE) {
                    mark(block, "removing", owned.id(), now, null);
                } else {
                    repository.operation(block, block.operationId(), now + 15);
                }
            } else if (covered) {
                mark(block, "external", "", now, null);
            } else if (operation == Operation.COMPLETED) {
                throw new IOException("CLOUDFLARE_UNCONFIRMED");
            } else if (operation == Operation.FAILED) {
                repository.operation(block, "", now);
                throw new IOException("CLOUDFLARE_OPERATION_FAILED");
            } else if (!eligible || settings.mode() != Mode.ENFORCE) {
                mark(block, block.listId().isEmpty() ? "cancelled" : "review", "", now, null);
            } else if (canWrite) {
                if (block.listId().isEmpty()) repository.bindList(block, listId, now);
                repository.operation(block, client.add(config, listId, block.id(), block.ip()), now + 2);
            } else {
                repository.operation(block, "", now + 15);
            }
            return;
        }

        if (owned == null) {
            Notice notice = covered || block.confirmed() == 0 ? null : notice(settings, block, "unblocked");
            mark(block, "removed", block.itemId(), now, notice);
        } else if (operation == Operation.COMPLETED) {
            throw new IOException("CLOUDFLARE_UNCONFIRMED");
        } else if (operation == Operation.FAILED) {
            repository.operation(block, "", now);
            throw new IOException("CLOUDFLARE_OPERATION_FAILED");
        } else if (canWrite) {
            if (!"removing".equals(block.state())) mark(block, "removing", owned.id(), now, null);
            // The SQLite partial unique index permits only one live reservation per canonical IP.
            repository.operation(block, client.delete(config, listId, owned.id()), now + 2);
        } else {
            repository.operation(block, "", now + 15);
        }
    }

    private void reconcileActive(HoneypotSettings settings, long now) throws SQLException, IOException, InterruptedException {
        var config = settings.cloudflare();
        var active = repository.active(config.accountId(), config.listName());
        if (active.isEmpty()) return;
        List<Item> items = client.items(config, listId);
        for (Block block : active) {
            try {
                if (!block.listId().equals(listId)) throw new OwnershipChanged();
                if (ownedItem(block, items) == null) {
                    var ip = IpNetwork.literal(block.ip());
                    boolean covered = items.stream().anyMatch(item -> item.network().contains(ip));
                    mark(block, "removed", block.itemId(), now, covered ? null : notice(settings, block, "unblocked"));
                }
            } catch (OwnershipChanged mismatch) {
                mark(block, "ownership_lost", block.itemId(), now, null);
            }
        }
    }

    private static boolean eligible(HoneypotSettings settings, Block block, long now) {
        var ip = IpNetwork.literal(block.ip());
        boolean enabled = !"automatic".equals(block.source()) || settings.rules().contains(Rule.byId(block.reason()));
        return block.created() >= now - 600 && (block.expires() == 0 || block.expires() > now)
                && enabled && IpNetwork.publicAddress(ip)
                && settings.whitelist().stream().noneMatch(network -> network.contains(ip))
                && block.expression().equals(scope(settings));
    }

    private static Item ownedItem(Block block, List<Item> items) throws OwnershipChanged {
        var canonical = IpNetwork.parse(block.ip()).canonical();
        String comment = HoneypotCloudflareClient.ownerComment(block.id());
        Item match = null;
        for (Item item : items) {
            boolean sameId = item.id().equals(block.itemId());
            boolean sameComment = item.comment().equals(comment);
            if (sameId || sameComment) {
                if (match != null || block.listId().isEmpty() || !sameComment
                        || !item.network().canonical().equals(canonical) || (!block.itemId().isEmpty() && !sameId)) {
                    throw new OwnershipChanged();
                }
                match = item;
            }
        }
        return match;
    }

    private static String scope(HoneypotSettings settings) {
        return String.join(", ", settings.cloudflare().hosts().stream().sorted().toList());
    }

    private void mark(Block block, String state, String itemId, long now, Notice notice) throws SQLException {
        repository.transition(block, state, itemId, 0, 0, now, notice);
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
        return new Notice(0, kind, block.ip(), block.reason(), rule == null ? "" : rule.safePath(),
                rule == null ? 0 : rule.score(), block.expires(), 0, block.expression());
    }

    private static final class OwnershipChanged extends Exception { }
}

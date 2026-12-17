package com.norule.musicbot.web.service;

import com.norule.musicbot.domain.honeypot.IpNetwork;
import com.norule.musicbot.domain.honeypot.RequestDetection.Rule;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository.Block;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository.Bucket;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository.Event;
import com.norule.musicbot.web.ops.WebHoneypotOps;
import net.dv8tion.jda.api.utils.data.DataObject;

import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

public final class WebHoneypotAdminService {
    private static final int EXPORT_LIMIT = 5000;
    private final WebHoneypotOps ops;

    public WebHoneypotAdminService(WebHoneypotOps ops) {
        this.ops = ops;
    }

    public DataObject summary(long now) throws SQLException {
        var health = ops.health();
        var state = DataObject.empty().put("configuredMode", health.configuredMode()).put("effectiveMode", health.effectiveMode())
                .put("reason", health.reason()).put("cloudflare", health.cloudflare()).put("cloudflareList", health.cloudflareList()).put("proxyVerified", health.proxyVerified())
                .put("discord", health.discord()).put("storage", health.storage()).put("dropped", health.dropped())
                .put("lastError", health.lastError());
        var result = DataObject.empty().put("health", state);
        var config = ops.settings();
        if (config != null) {
            var rules = DataObject.empty();
            Arrays.stream(Rule.values()).forEach(rule -> rules.put(rule.id(), config.rules().contains(rule)));
            result.put("settings", DataObject.empty().put("mode", health.configuredMode())
                    .put("threshold", config.scoring().threshold()).put("durationSeconds", config.enforcement().durationSeconds())
                    .put("channel", config.notification().channel()).put("rules", rules));
            result.put("whitelist", health.storage() ? ops.repository().whitelist()
                    : config.whitelist().stream().map(IpNetwork::canonical).distinct().toList());
        }
        if (!health.storage()) return result;

        var repository = ops.repository();
        long midnightUtc = now - now % 86_400;
        var today = repository.trend(midnightUtc, 86_400);
        return result.put("todayEvents", today.isEmpty() ? 0 : today.getFirst().count())
                .put("todayBlocks", repository.blockCount(midnightUtc)).put("activeBlocks", repository.activeCount())
                .put("trend24h", buckets(repository.trend(now - 86_400, 3600)))
                .put("trend7d", buckets(repository.trend(now - 7 * 86_400, 86_400)))
                .put("trend30d", buckets(repository.trend(now - 30 * 86_400, 86_400)))
                .put("rules", buckets(repository.top(now - 30 * 86_400, false)))
                .put("sources", buckets(repository.top(now - 30 * 86_400, true)));
    }

    private static List<java.util.Map<String, Object>> buckets(List<Bucket> buckets) {
        return buckets.stream().map(value -> DataObject.empty().put("label", value.label())
                .put("count", value.count()).toMap()).toList();
    }

    public static DataObject event(Event event) {
        return DataObject.empty().put("id", event.id()).put("occurred", event.occurred()).put("ip", event.ip())
                .put("verified", event.verified()).put("method", event.method()).put("path", event.path())
                .put("rule", event.rule()).put("score", event.score()).put("total", event.total()).put("action", event.action())
                .put("dropListed", event.dropListed());
    }

    public static DataObject block(Block block) {
        return DataObject.empty().put("id", block.id()).put("ip", block.ip()).put("source", block.source())
                .put("reason", block.reason()).put("eventId", block.eventId()).put("created", block.created())
                .put("expires", block.expires()).put("state", displayState(block)).put("remoteId", remoteId(block))
                .put("listId", block.listId()).put("canRemove", block.canRequestRemoval())
                .put("updated", block.changed());
    }

    public String eventCsv(long from, long to, String ip, String rule) throws SQLException {
        StringBuilder csv = new StringBuilder("time,ip,verified,method,path,rule,score,total,action,spamhaus_drop\r\n");
        for (Event event : ops.repository().events(from, to, ip, rule, EXPORT_LIMIT, 0)) {
            row(csv, Instant.ofEpochSecond(event.occurred()).toString(), event.ip(), event.verified(), event.method(),
                    event.path(), event.rule(), event.score(), event.total(), event.action(), event.dropListed());
        }
        return csv.toString();
    }

    public String blockCsv() throws SQLException {
        StringBuilder csv = new StringBuilder("id,ip,source,reason,event_id,created,expires,state,cloudflare_id,list_id,provider\r\n");
        for (Block block : ops.repository().history(EXPORT_LIMIT, 0)) {
            row(csv, block.id(), block.ip(), block.source(), block.reason(), block.eventId(),
                    Instant.ofEpochSecond(block.created()).toString(),
                    block.expires() == 0 ? "" : Instant.ofEpochSecond(block.expires()).toString(),
                    displayState(block), remoteId(block), block.listId(), block.legacy() ? "zone-waf" : "account-ip-list");
        }
        return csv.toString();
    }

    private static String displayState(Block block) {
        return block.legacy() && List.of("pending", "active", "removing", "review", "ownership_lost").contains(block.state())
                ? "legacy_review" : block.state();
    }

    private static String remoteId(Block block) {
        return block.legacy() ? block.remoteId() : block.itemId();
    }

    private static void row(StringBuilder output, Object... fields) {
        for (int i = 0; i < fields.length; i++) {
            if (i != 0) output.append(',');
            String value = String.valueOf(fields[i]);
            if (!value.isEmpty() && "=+-@\t\r\n".indexOf(value.charAt(0)) >= 0) value = "'" + value;
            output.append('"').append(value.replace("\"", "\"\"")).append('"');
        }
        output.append("\r\n");
    }
}

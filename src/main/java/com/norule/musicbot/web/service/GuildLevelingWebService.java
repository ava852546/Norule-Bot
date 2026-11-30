package com.norule.musicbot.web.service;

import com.norule.musicbot.discord.bot.ops.selfrole.SelfRolePermissionValidator;
import com.norule.musicbot.discord.bot.service.leveling.DiscordLevelNotification;
import com.norule.musicbot.domain.leveling.LevelFormula;
import com.norule.musicbot.domain.leveling.LevelOptions;
import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelRepository.ImportedProfile;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.service.leveling.LevelingService;
import com.norule.musicbot.shorturl.InMemoryRateLimitStore;
import com.norule.musicbot.web.infra.WebControlServer;
import com.sun.net.httpserver.HttpExchange;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.exceptions.ParsingException;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

final class GuildLevelingWebService {
    private static final Logger LOGGER = LoggerFactory.getLogger(GuildLevelingWebService.class);
    private static final long MAX_BODY = 32_768;
    private static final String CONFIRMATION_REQUIRED = "LEVELING_CONFIRMATION_REQUIRED";
    private final WebControlServer owner;
    private final InMemoryRateLimitStore limits = new InMemoryRateLimitStore();
    private final SelfRolePermissionValidator rolePermissions = new SelfRolePermissionValidator();
    private final Map<String, Confirmation> confirmations = new ConcurrentHashMap<>();

    GuildLevelingWebService(WebControlServer owner) {
        this.owner = owner;
    }

    void handle(HttpExchange exchange, Guild guild, Member actor, String[] segments) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        LevelingService service = owner.levelingService();
        if (service == null) {
            error(exchange, 503, "LEVELING_UNAVAILABLE");
            return;
        }
        String method = exchange.getRequestMethod();
        boolean noticePreview = "POST".equals(method) && segments.length == 4
                && "notifications".equals(segments[2]) && "preview".equals(segments[3]);
        boolean write = !"GET".equals(method) && !noticePreview;
        long now = System.currentTimeMillis();
        var rate = limits.tryConsume((write ? "write:" : "read:") + actor.getId(), write ? 30 : 90, 60_000, now);
        if (!rate.allowed()) {
            rateLimited(exchange, rate.retryAfterSeconds());
            return;
        }
        try (var lease = limits.tryAcquire(write ? "guild:" + guild.getId() : "user:" + actor.getId(), write ? 1 : 4, now)) {
            if (!lease.acquired()) {
                rateLimited(exchange, 1);
                return;
            }
            dispatch(exchange, guild, actor, segments, service, method);
        } catch (ConfirmationRequired missing) {
            error(exchange, 409, CONFIRMATION_REQUIRED);
        } catch (ConcurrentModificationException stale) {
            error(exchange, 409, "LEVELING_SETTINGS_CHANGED");
        } catch (ParsingException | IllegalArgumentException | DateTimeException invalid) {
            error(exchange, 400, "INVALID_LEVELING_INPUT");
        } catch (IllegalStateException unavailable) {
            LOGGER.warn("Leveling API unavailable for guild {}", guild.getId());
            error(exchange, 503, "LEVELING_UNAVAILABLE");
        }
    }

    private void dispatch(HttpExchange exchange, Guild guild, Member actor, String[] segments,
                          LevelingService service, String method) throws IOException {
        long guildId = guild.getIdLong();
        Map<String, String> query = owner.parseUrlEncoded(exchange.getRequestURI().getRawQuery());
        String section = segments.length < 3 ? "" : segments[2];
        String detail = segments.length == 4 ? segments[3] : "";
        if (segments.length > 4) {
            error(exchange, 404, "NOT_FOUND");
            return;
        }
        switch (section) {
            case "settings" -> {
                if ("GET".equals(method) && detail.isEmpty()) {
                    json(exchange, settingsJson(service.settings(guildId)));
                } else if ("POST".equals(method) && "preview".equals(detail)) {
                    previewFormula(exchange, guildId, actor.getIdLong(), service);
                } else if ("PATCH".equals(method) && detail.isEmpty()) {
                    saveSettings(exchange, guild, actor, service);
                } else {
                    methodNotAllowed(exchange, "GET, PATCH, POST");
                }
            }
            case "notifications" -> notifications(exchange, guild, actor, method, detail, service);
            case "leaderboard" -> {
                if (!"GET".equals(method) || !detail.isEmpty()) {
                    methodNotAllowed(exchange, "GET");
                    return;
                }
                var ranking = LevelRepository.Ranking.valueOf(query.getOrDefault("type", "TOTAL"));
                var period = LevelingService.Period.valueOf(query.getOrDefault("period", "ALL"));
                long target = Long.parseLong(query.getOrDefault("userId", "0"));
                if (target < 0) throw new IllegalArgumentException("Invalid member ID");
                var board = service.leaderboard(guildId, ranking, period, integer(query, "page", 1), integer(query, "size", 20), target);
                DataArray rows = DataArray.empty();
                board.members().forEach(row -> rows.add(DataObject.empty().put("userId", Long.toString(row.userId()))
                        .put("name", cachedName(guild, row.userId())).put("level", row.level()).put("xp", row.xp())));
                json(exchange, DataObject.empty().put("members", rows).put("total", board.total())
                        .put("page", board.page()).put("pageSize", board.pageSize()).put("targetRank", board.targetRank()));
            }
            case "stats" -> {
                if (!"GET".equals(method) || !detail.isEmpty()) {
                    methodNotAllowed(exchange, "GET");
                    return;
                }
                DataArray days = DataArray.empty();
                service.dailyStats(guildId, integer(query, "days", 7)).forEach(row -> days.add(DataObject.empty()
                        .put("day", row.day().toString()).put("textXp", row.textXp()).put("voiceXp", row.voiceXp()).put("levelUps", row.levelUps())));
                DataArray distribution = DataArray.empty();
                var counts = service.levelDistribution(guildId);
                counts.forEach(row -> distribution.add(DataObject.empty().put("level", row.level()).put("members", row.members())));
                json(exchange, DataObject.empty().put("days", days).put("distribution", distribution)
                        .put("members", counts.stream().mapToLong(LevelRepository.LevelCount::members).sum())
                        .put("today", service.today(guildId).toString()).put("rewards", service.rewards(guildId).size()));
            }
            case "members" -> {
                if (!"GET".equals(method)) {
                    methodNotAllowed(exchange, "GET");
                } else if (!detail.isEmpty()) {
                    Member member = requireMember(guild, Long.parseLong(detail));
                    json(exchange, memberJson(service.rank(guildId, member.getIdLong()), member));
                } else {
                    queryMembers(exchange, guild, query, service);
                }
            }
            case "xp" -> {
                if (!"POST".equals(method) || !"adjust".equals(detail)) {
                    methodNotAllowed(exchange, "POST");
                    return;
                }
                DataObject body = body(exchange, MAX_BODY);
                Member member = requireMember(guild, Long.parseLong(body.getString("userId")));
                service.adjust(guildId, actor.getIdLong(), member.getIdLong(),
                        LevelRepository.Adjustment.valueOf(body.getString("operation")), body.getLong("amount", 0), body.getString("requestId"));
                json(exchange, memberJson(service.rank(guildId, member.getIdLong()), member));
            }
            case "rewards" -> rewards(exchange, guild, actor, service, method, detail);
            case "audit-logs" -> {
                if (!"GET".equals(method) || !detail.isEmpty()) {
                    methodNotAllowed(exchange, "GET");
                    return;
                }
                long before = Long.parseLong(query.getOrDefault("before", Long.toString(Long.MAX_VALUE)));
                DataArray rows = DataArray.empty();
                service.audits(guildId, before, integer(query, "size", 30)).forEach(row -> rows.add(DataObject.empty()
                        .put("id", Long.toString(row.id())).put("actorId", Long.toString(row.actorId()))
                        .put("action", row.action()).put("at", row.at().toString()).put("detail", row.detail())));
                json(exchange, DataObject.empty().put("entries", rows));
            }
            case "export" -> {
                if (!"GET".equals(method) || !detail.isEmpty()) {
                    methodNotAllowed(exchange, "GET");
                } else {
                    export(exchange, guildId, service, query.getOrDefault("format", "csv"));
                }
            }
            case "import" -> {
                if (!"POST".equals(method) || (!detail.isEmpty() && !"preview".equals(detail))) {
                    methodNotAllowed(exchange, "POST");
                } else {
                    importData(exchange, guild, actor, service, "preview".equals(detail));
                }
            }
            default -> error(exchange, 404, "NOT_FOUND");
        }
    }

    private void notifications(HttpExchange exchange, Guild guild, Member actor, String method, String detail,
                               LevelingService service) throws IOException {
        long guildId = guild.getIdLong();
        if ("GET".equals(method) && detail.isEmpty()) {
            DataArray entries = DataArray.empty();
            service.recentNotices(guildId).forEach(result -> entries.add(DataObject.empty()
                    .put("eventId", result.eventId()).put("userId", Long.toString(result.userId()))
                    .put("channelId", Long.toString(result.channelId())).put("oldLevel", result.oldLevel())
                    .put("newLevel", result.newLevel()).put("at", result.at().toString()).put("status", result.status().name())
                    .put("reason", result.reason().name())));
            DataArray channels = DataArray.empty();
            Stream.concat(guild.getChannels().stream(), guild.getThreadChannels().stream())
                    .filter(channel -> channel instanceof GuildMessageChannel)
                    .filter(channel -> GuildActivityWebService.canView(actor, channel))
                    .forEach(channel -> channels.add(DataObject.empty().put("id", channel.getId())
                            .put("name", channel.getName())));
            json(exchange, DataObject.empty().put("entries", entries).put("channels", channels)
                    .put("defaults", notificationJson(LevelSettings.Notification.DEFAULT)));
            return;
        }
        if (!"POST".equals(method) || (!"preview".equals(detail) && !"test".equals(detail))) {
            methodNotAllowed(exchange, "GET, POST");
            return;
        }
        DataObject body = body(exchange, MAX_BODY);
        var current = service.settings(guildId).settings();
        boolean preview = "preview".equals(detail);
        // Allow a preview while the administrator is still choosing the destination.
        var notice = notice(body.getObject("notification"), current.notification(), preview);
        var formula = formula(object(body, "formula"), current.formula());
        var message = DiscordLevelNotification.sample(notice, actor, formula, owner.i18n(), owner.settingsService().getLanguage(guildId));
        if (preview) {
            json(exchange, message.toData());
            return;
        }
        long original = Long.parseLong(body.getString("originalChannelId", "0"));
        long channelId = switch (notice.destination()) {
            case CHANNEL -> notice.channelId();
            case ORIGINAL -> original;
            case DIRECT, OFF -> 0;
        };
        var rate = limits.tryConsume("test:" + guildId + ":" + actor.getId(), 3, 60_000, System.currentTimeMillis());
        if (!rate.allowed()) {
            rateLimited(exchange, rate.retryAfterSeconds());
            return;
        }
        String eventId = "test:" + UUID.randomUUID();
        try {
            if (notice.destination() == LevelSettings.Destination.OFF) {
                throw new DiscordLevelNotification.DeliveryFailure(LevelRepository.NoticeReason.DISABLED);
            }
            if (notice.destination() != LevelSettings.Destination.DIRECT
                    && !DiscordLevelNotification.guildChannel(guild, channelId).canTalk(actor)) {
                throw new DiscordLevelNotification.DeliveryFailure(LevelRepository.NoticeReason.DISCORD_PERMISSION);
            }
            var sent = DiscordLevelNotification.send(guild, actor, notice, channelId, message, eventId,
                            () -> owner.hasControlPermission(actor))
                    .get(12, TimeUnit.SECONDS);
            DiscordLevelNotification.deleteLater(sent, notice, eventId);
            LOGGER.info("LEVEL_NOTIFICATION_SENT guildId={} userId={} channelId={} eventId={} reason=TEST",
                    guildId, actor.getId(), sent.getChannel().getIdLong(), eventId);
            json(exchange, DataObject.empty().put("sent", true));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Leveling test interrupted", interrupted);
        } catch (RuntimeException | ExecutionException | TimeoutException failure) {
            var reason = DiscordLevelNotification.failureReason(failure);
            LOGGER.warn("LEVEL_NOTIFICATION_FAILED guildId={} userId={} channelId={} eventId={} reason={} test=true",
                    guildId, actor.getId(), channelId, eventId, reason);
            json(exchange, DataObject.empty().put("sent", false).put("reason", reason.name()));
        }
    }

    private void previewFormula(HttpExchange exchange, long guild, long actor, LevelingService service) throws IOException {
        DataObject body = body(exchange, MAX_BODY);
        var version = service.settings(guild);
        if (body.getLong("revision") != version.revision()) throw new ConcurrentModificationException();
        LevelFormula formula = formula(body.getObject("formula"), version.settings().formula());
        var impact = service.previewFormula(guild, formula);
        String token = prepareConfirmation(guild, actor, version.revision(), "formula", formula.toString());
        json(exchange, DataObject.empty().put("token", token).put("members", impact.members())
                .put("increases", impact.increases()).put("decreases", impact.decreases()));
    }

    private void saveSettings(HttpExchange exchange, Guild guild, Member actor, LevelingService service) throws IOException {
        DataObject body = body(exchange, MAX_BODY);
        long guildId = guild.getIdLong();
        long actorId = actor.getIdLong();
        var version = service.settings(guildId);
        long revision = body.getLong("revision");
        if (revision != version.revision()) throw new ConcurrentModificationException();
        LevelSettings current = version.settings();
        LevelFormula formula = formula(object(body, "formula"), current.formula());
        var text = current.text();
        DataObject tx = object(body, "text");
        var proposedText = new LevelSettings.Text(tx.getInt("minimumXp", text.minimumXp()), tx.getInt("maximumXp", text.maximumXp()),
                tx.getInt("cooldownSeconds", text.cooldownSeconds()), tx.getInt("minimumLength", text.minimumLength()),
                tx.getInt("dailyCap", text.dailyCap()), tx.getInt("duplicateSeconds", text.duplicateSeconds()),
                tx.getBoolean("allowNonAlphanumeric", text.allowNonAlphanumeric()));
        var voice = current.voice();
        DataObject v = object(body, "voice");
        var proposedVoice = new LevelSettings.Voice(v.getInt("xpPerMinute", voice.xpPerMinute()), v.getInt("minimumHumans", voice.minimumHumans()),
                v.getInt("dailyCap", voice.dailyCap()), v.getBoolean("allowSelfMute", voice.allowSelfMute()),
                v.getBoolean("allowSelfDeafen", voice.allowSelfDeafen()), v.getBoolean("allowServerDeafen", voice.allowServerDeafen()),
                v.getBoolean("allowStage", voice.allowStage()), v.getBoolean("allowPrivateRooms", voice.allowPrivateRooms()));
        LevelSettings.Notification notice = notice(object(body, "notification"), current.notification(), false);
        if (notice.destination() == LevelSettings.Destination.CHANNEL
                && (notice.destination() != current.notification().destination() || notice.channelId() != current.notification().channelId())) {
            try {
                DiscordLevelNotification.guildChannel(guild, notice.channelId());
            } catch (DiscordLevelNotification.DeliveryFailure invalid) {
                throw new IllegalArgumentException("Notification channel unavailable", invalid);
            }
        }
        var mode = LevelSettings.RewardMode.valueOf(body.getString("rewardMode", current.rewardMode().name()));
        if (mode != current.rewardMode() && !actor.hasPermission(Permission.MANAGE_ROLES)) {
            error(exchange, 403, "LEVELING_MANAGE_ROLES_REQUIRED");
            return;
        }
        var proposed = new LevelSettings(body.getBoolean("enabled", current.enabled()), ZoneId.of(body.getString("zone", current.zone().getId())),
                formula, proposedText, proposedVoice, ids(body, "excludedChannels", current.excludedChannels()),
                ids(body, "excludedRoles", current.excludedRoles()), mode, notice, options(object(body, "options"), current.options()));
        if (!formula.equals(current.formula())) {
            consumeConfirmation(body.getString("confirmation", ""), guildId, actorId, revision, "formula", formula.toString());
        }
        json(exchange, settingsJson(service.saveSettings(guildId, actorId, revision, proposed)));
    }

    private void rewards(HttpExchange exchange, Guild guild, Member actor, LevelingService service, String method, String detail) throws IOException {
        long guildId = guild.getIdLong();
        if ("GET".equals(method) && detail.isEmpty()) {
            DataArray values = DataArray.empty();
            for (var reward : service.rewards(guildId)) {
                var role = guild.getRoleById(reward.roleId());
                values.add(DataObject.empty().put("roleId", Long.toString(reward.roleId())).put("name", role == null ? "" : role.getName())
                        .put("level", reward.level()));
            }
            json(exchange, DataObject.empty().put("rewards", values));
            return;
        }
        if (!actor.hasPermission(Permission.MANAGE_ROLES)) {
            error(exchange, 403, "LEVELING_MANAGE_ROLES_REQUIRED");
        } else if ("POST".equals(method) && detail.isEmpty()) {
            DataObject data = body(exchange, MAX_BODY);
            long role = Long.parseLong(data.getString("roleId"));
            rolePermissions.target(guild, actor, Long.toString(role));
            service.updateReward(guildId, actor.getIdLong(), new LevelRepository.Reward(data.getInt("level"), role), true);
            json(exchange, DataObject.empty().put("ok", true));
        } else if ("DELETE".equals(method) && !detail.isEmpty()) {
            long role = Long.parseLong(detail);
            var found = guild.getRoleById(role);
            if (found != null && !actor.canInteract(found)) {
                error(exchange, 403, "LEVELING_MANAGE_ROLES_REQUIRED");
                return;
            }
            service.rewards(guildId).stream().filter(item -> item.roleId() == role).findFirst()
                    .ifPresent(item -> service.updateReward(guildId, actor.getIdLong(), item, false));
            json(exchange, DataObject.empty().put("ok", true));
        } else {
            methodNotAllowed(exchange, "GET, POST, DELETE");
        }
    }

    private void queryMembers(HttpExchange exchange, Guild guild, Map<String, String> query, LevelingService service) throws IOException {
        String search = query.getOrDefault("q", "").strip();
        if (search.codePointCount(0, search.length()) > 32) throw new IllegalArgumentException("Invalid member search");
        DataArray result = DataArray.empty();
        if (search.matches("[0-9]{17,19}")) {
            Member member = owner.resolveMember(guild, Long.parseLong(search));
            if (member != null && !member.getUser().isBot()) result.add(memberJson(service.rank(guild.getIdLong(), member.getIdLong()), member));
        } else if (!search.isEmpty()) {
            for (Member member : guild.retrieveMembersByPrefix(search, 20).setTimeout(5, TimeUnit.SECONDS).get()) {
                if (!member.getUser().isBot()) result.add(memberJson(service.rank(guild.getIdLong(), member.getIdLong()), member));
            }
        } else {
            throw new IllegalArgumentException("Enter a member ID or username");
        }
        json(exchange, DataObject.empty().put("members", result));
    }

    private void export(HttpExchange exchange, long guildId, LevelingService service, String format) throws IOException {
        if ("json".equals(format)) {
            DataArray members = DataArray.empty();
            long cursor = 0;
            List<LevelRepository.Profile> page;
            do {
                page = service.profiles(guildId, cursor, 1_000);
                page.forEach(profile -> members.add(profileJson(profile)));
                if (members.length() > 25_000) throw new IllegalArgumentException("JSON export is too large");
                if (!page.isEmpty()) cursor = page.getLast().userId();
            } while (page.size() == 1_000);
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=leveling-" + guildId + ".json");
            json(exchange, DataObject.empty().put("members", members));
        } else if ("csv".equals(format)) {
            byte[] content = service.exportCsv(guildId, 6_000_000).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=leveling-" + guildId + ".csv");
            exchange.getResponseHeaders().set("Content-Type", "text/csv; charset=utf-8");
            exchange.sendResponseHeaders(200, content.length);
            try (var response = exchange.getResponseBody()) {
                response.write(content);
            }
        } else {
            throw new IllegalArgumentException("Invalid export format");
        }
    }

    private void importData(HttpExchange exchange, Guild guild, Member actor, LevelingService service, boolean preview) throws IOException {
        DataObject body = body(exchange, 450_000);
        String format = body.getString("format");
        String content = body.getString("content");
        List<ImportedProfile> rows = importedProfiles(format, content);
        long guildId = guild.getIdLong();
        long actorId = actor.getIdLong();
        long revision = body.getLong("revision");
        if (revision == 0 || service.settings(guildId).revision() != revision) throw new ConcurrentModificationException();
        String fingerprint = digest(format + '\n' + content);
        if (preview) {
            String token = prepareConfirmation(guildId, actorId, revision, "import", fingerprint);
            json(exchange, DataObject.empty().put("token", token).put("members", rows.size()));
            return;
        }
        String confirmation = body.getString("confirmation", "");
        consumeConfirmation(confirmation, guildId, actorId, revision, "import", fingerprint);
        List<Long> ids = rows.stream().map(ImportedProfile::userId).toList();
        Set<Long> currentMembers = new HashSet<>();
        for (int first = 0; first < ids.size(); first += 100) {
            var members = guild.retrieveMembersByIds(ids.subList(first, Math.min(first + 100, ids.size()))).setTimeout(5, TimeUnit.SECONDS).get();
            members.stream().filter(member -> !member.getUser().isBot()).map(Member::getIdLong).forEach(currentMembers::add);
        }
        service.importProfiles(guildId, actorId, revision, confirmation, rows, currentMembers);
        json(exchange, DataObject.empty().put("members", rows.size()).put("ok", true));
    }

    private static List<ImportedProfile> importedProfiles(String format, String content) {
        if (content.startsWith("\ufeff")) content = content.substring(1);
        List<ImportedProfile> rows = new ArrayList<>();
        if ("json".equals(format)) {
            DataArray data = DataObject.fromJson(content).getArray("members");
            if (data.length() > 1_000) throw new IllegalArgumentException("Too many import rows");
            for (int i = 0; i < data.length(); i++) {
                DataObject row = data.getObject(i);
                rows.add(new ImportedProfile(Long.parseLong(row.getString("userId")), row.getLong("textXp"),
                        row.getLong("voiceXp"), row.getLong("manualXp")));
            }
        } else if ("csv".equals(format)) {
            List<String> lines = content.lines().toList();
            if (lines.size() > 1_001 || lines.isEmpty() || !lines.getFirst().equals("user_id,text_xp,voice_xp,manual_xp,total_xp,level,present")) {
                throw new IllegalArgumentException("Invalid import CSV");
            }
            for (String line : lines.subList(1, lines.size())) {
                String[] columns = line.split(",", -1);
                if (columns.length != 7) throw new IllegalArgumentException("Invalid import row");
                rows.add(new ImportedProfile(Long.parseLong(columns[0]), Long.parseLong(columns[1]),
                        Long.parseLong(columns[2]), Long.parseLong(columns[3])));
            }
        } else {
            throw new IllegalArgumentException("Invalid import format");
        }
        if (rows.isEmpty() || rows.stream().map(ImportedProfile::userId).distinct().count() != rows.size()) {
            throw new IllegalArgumentException("Import is empty or contains duplicate users");
        }
        return List.copyOf(rows);
    }

    private String prepareConfirmation(long guildId, long actorId, long revision, String kind, String fingerprint) {
        Instant now = Instant.now();
        synchronized (confirmations) {
            confirmations.values().removeIf(value -> !value.expires().isAfter(now));
            if (confirmations.size() >= 512) throw new IllegalStateException("Leveling confirmation capacity exhausted");
            String token = UUID.randomUUID().toString();
            confirmations.put(token, new Confirmation(guildId, actorId, revision, kind, fingerprint, now.plusSeconds(120)));
            return token;
        }
    }

    private void consumeConfirmation(String token, long guildId, long actorId, long revision, String kind, String fingerprint) {
        Confirmation value = confirmations.get(token);
        if (value == null || value.guildId() != guildId || value.actorId() != actorId || value.revision() != revision
                || !value.kind().equals(kind) || !value.fingerprint().equals(fingerprint) || !value.expires().isAfter(Instant.now())
                || !confirmations.remove(token, value)) {
            throw new ConfirmationRequired();
        }
    }

    private static DataObject settingsJson(LevelRepository.SettingsVersion version) {
        LevelSettings value = version.settings();
        var f = value.formula();
        var t = value.text();
        var v = value.voice();
        return DataObject.empty().put("enabled", value.enabled()).put("revision", version.revision()).put("zone", value.zone().getId())
                .put("formula", DataObject.empty().put("quadratic", f.quadratic()).put("linear", f.linear()).put("base", f.base()).put("maximumLevel", f.maximumLevel()))
                .put("text", DataObject.empty().put("minimumXp", t.minimumXp()).put("maximumXp", t.maximumXp())
                        .put("cooldownSeconds", t.cooldownSeconds()).put("minimumLength", t.minimumLength()).put("dailyCap", t.dailyCap())
                        .put("duplicateSeconds", t.duplicateSeconds()).put("allowNonAlphanumeric", t.allowNonAlphanumeric()))
                .put("voice", DataObject.empty().put("xpPerMinute", v.xpPerMinute()).put("minimumHumans", v.minimumHumans())
                        .put("dailyCap", v.dailyCap()).put("allowSelfMute", v.allowSelfMute()).put("allowSelfDeafen", v.allowSelfDeafen())
                        .put("allowServerDeafen", v.allowServerDeafen()).put("allowStage", v.allowStage()).put("allowPrivateRooms", v.allowPrivateRooms()))
                .put("excludedChannels", idList(value.excludedChannels())).put("excludedRoles", idList(value.excludedRoles()))
                .put("rewardMode", value.rewardMode().name()).put("options", optionsJson(value.options()))
                .put("notification", notificationJson(value.notification()));
    }

    private static DataObject notificationJson(LevelSettings.Notification n) {
        DataArray levels = DataArray.empty();
        n.specificLevels().stream().sorted().forEach(levels::add);
        return DataObject.empty().put("destination", n.destination().name()).put("channelId", Long.toString(n.channelId()))
                .put("embed", n.embed()).put("when", n.when().name()).put("milestone", n.milestone()).put("color", n.color())
                .put("image", n.image()).put("mention", n.mention()).put("template", n.template()).put("title", n.title())
                .put("showAvatar", n.showAvatar()).put("showXp", n.showXp()).put("showRank", n.showRank())
                .put("showProgress", n.showProgress()).put("showRewards", n.showRewards()).put("deleteAfterSeconds", n.deleteAfterSeconds())
                .put("specificLevels", levels);
    }

    private static LevelOptions options(DataObject data, LevelOptions current) {
        var style = current.rankStyle();
        DataObject rank = object(data, "rankStyle");
        var proposedStyle = new LevelOptions.RankStyle(rank.getInt("background", style.background()),
                rank.getInt("accent", style.accent()), rank.getString("image", style.image()));
        List<LevelOptions.Multiplier> multipliers = current.multipliers();
        if (data.hasKey("multipliers")) {
            DataArray rows = data.getArray("multipliers");
            if (rows.length() > 100) throw new IllegalArgumentException("Too many XP multipliers");
            multipliers = new ArrayList<>();
            for (int i = 0; i < rows.length(); i++) {
                DataObject row = rows.getObject(i);
                String start = row.getString("start", "");
                String end = row.getString("end", "");
                multipliers.add(new LevelOptions.Multiplier(LevelOptions.Scope.valueOf(row.getString("scope")),
                        Long.parseLong(row.getString("target", "0")), row.getDouble("factor"),
                        start.isEmpty() ? null : Instant.parse(start), end.isEmpty() ? null : Instant.parse(end)));
            }
        }
        return new LevelOptions(data.getInt("voiceSettlementSeconds", current.voiceSettlementSeconds()),
                ids(data, "leaderboardExcludedMembers", current.leaderboardExcludedMembers()),
                data.getDouble("multiplierCap", current.multiplierCap()), multipliers, proposedStyle);
    }

    private static DataObject optionsJson(LevelOptions options) {
        var style = options.rankStyle();
        var multipliers = DataArray.empty();
        for (var multiplier : options.multipliers()) {
            multipliers.add(DataObject.empty().put("scope", multiplier.scope().name()).put("target", Long.toString(multiplier.target()))
                    .put("factor", multiplier.factor()).put("start", multiplier.start() == null ? "" : multiplier.start().toString())
                    .put("end", multiplier.end() == null ? "" : multiplier.end().toString()));
        }
        return DataObject.empty().put("voiceSettlementSeconds", options.voiceSettlementSeconds())
                .put("leaderboardExcludedMembers", idList(options.leaderboardExcludedMembers()))
                .put("multiplierCap", options.multiplierCap()).put("multipliers", multipliers)
                .put("rankStyle", DataObject.empty().put("background", style.background()).put("accent", style.accent()).put("image", style.image()));
    }

    private static LevelFormula formula(DataObject data, LevelFormula current) {
        return new LevelFormula(data.getInt("quadratic", current.quadratic()), data.getInt("linear", current.linear()),
                data.getInt("base", current.base()), data.getInt("maximumLevel", current.maximumLevel()));
    }

    private static LevelSettings.Notification notice(DataObject data, LevelSettings.Notification current, boolean preview) {
        Set<Integer> levels = current.specificLevels();
        if (data.hasKey("specificLevels")) {
            DataArray list = data.getArray("specificLevels");
            if (list.length() > 1_000) throw new IllegalArgumentException("Too many notification levels");
            levels = new HashSet<>();
            for (int index = 0; index < list.length(); index++) levels.add(list.getInt(index));
        }
        var destination = LevelSettings.Destination.valueOf(data.getString("destination", current.destination().name()));
        var when = LevelSettings.NoticeWhen.valueOf(data.getString("when", current.when().name()));
        if (preview) {
            destination = LevelSettings.Destination.ORIGINAL;
            when = LevelSettings.NoticeWhen.EVERY_LEVEL;
        }
        return new LevelSettings.Notification(destination,
                Long.parseLong(data.getString("channelId", Long.toString(current.channelId()))), data.getBoolean("embed", current.embed()),
                when, data.getInt("milestone", current.milestone()),
                data.getInt("color", current.color()), data.getString("image", current.image()), data.getBoolean("mention", current.mention()),
                data.getString("template", current.template()), data.getString("title", current.title()),
                data.getBoolean("showAvatar", current.showAvatar()), data.getBoolean("showXp", current.showXp()),
                data.getBoolean("showRank", current.showRank()), data.getBoolean("showProgress", current.showProgress()),
                data.getBoolean("showRewards", current.showRewards()), data.getInt("deleteAfterSeconds", current.deleteAfterSeconds()), levels);
    }

    private Member requireMember(Guild guild, long id) {
        Member member = owner.resolveMember(guild, id);
        if (member == null || member.getUser().isBot()) throw new IllegalArgumentException("Invalid member");
        return member;
    }

    private static String cachedName(Guild guild, long id) {
        Member cached = guild.getMemberById(id);
        return cached == null ? Long.toString(id) : cached.getEffectiveName();
    }

    private static DataObject profileJson(LevelRepository.Profile profile) {
        return DataObject.empty().put("userId", Long.toString(profile.userId())).put("totalXp", profile.totalXp())
                .put("textXp", profile.textXp()).put("voiceXp", profile.voiceXp()).put("manualXp", profile.manualXp())
                .put("level", profile.level()).put("present", profile.present());
    }

    private static DataObject memberJson(LevelRepository.MemberRank data, Member member) {
        return profileJson(data.profile()).put("rank", data.rank()).put("name", member.getEffectiveName());
    }

    private static DataArray idList(Set<Long> ids) {
        DataArray result = DataArray.empty();
        ids.stream().sorted().forEach(id -> result.add(Long.toString(id)));
        return result;
    }

    private static Set<Long> ids(DataObject data, String name, Set<Long> current) {
        if (!data.hasKey(name)) return current;
        DataArray values = data.getArray(name);
        if (values.length() > 250) throw new IllegalArgumentException("Invalid exclusion size");
        Set<Long> result = new HashSet<>();
        for (int i = 0; i < values.length(); i++) result.add(Long.parseLong(values.getString(i)));
        return result;
    }

    private static int integer(Map<String, String> query, String key, int fallback) {
        return Integer.parseInt(query.getOrDefault(key, Integer.toString(fallback)));
    }

    private static DataObject object(DataObject parent, String key) {
        return parent.hasKey(key) ? parent.getObject(key) : DataObject.empty();
    }

    private DataObject body(HttpExchange exchange, long limit) throws IOException {
        return DataObject.fromJson(owner.readBody(exchange, limit));
    }

    private void json(HttpExchange exchange, DataObject data) throws IOException {
        owner.sendJson(exchange, 200, data);
    }

    private void methodNotAllowed(HttpExchange exchange, String methods) throws IOException {
        exchange.getResponseHeaders().set("Allow", methods);
        error(exchange, 405, "METHOD_NOT_ALLOWED");
    }

    private void rateLimited(HttpExchange exchange, long seconds) throws IOException {
        exchange.getResponseHeaders().set("Retry-After", Long.toString(seconds));
        error(exchange, 429, "RATE_LIMITED");
    }

    private void error(HttpExchange exchange, int status, String code) throws IOException {
        owner.sendJson(exchange, status, DataObject.empty().put("errorCode", code));
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private record Confirmation(long guildId, long actorId, long revision, String kind, String fingerprint, Instant expires) {}
    private static final class ConfirmationRequired extends RuntimeException {}
}

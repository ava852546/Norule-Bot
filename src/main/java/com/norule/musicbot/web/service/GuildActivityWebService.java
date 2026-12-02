package com.norule.musicbot.web.service;

import com.norule.musicbot.domain.stats.GuildActivityRepository.Activity;
import com.norule.musicbot.domain.stats.GuildActivityRepository.Channel;
import com.norule.musicbot.service.stats.GuildActivityService;
import com.norule.musicbot.service.stats.GuildActivityService.Report;
import com.norule.musicbot.web.infra.WebControlServer;
import com.sun.net.httpserver.HttpExchange;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class GuildActivityWebService {
    private static final Logger LOGGER = LoggerFactory.getLogger(GuildActivityWebService.class);
    private static final String TIMEZONE = "UTC";
    private final WebControlServer owner;

    GuildActivityWebService(WebControlServer owner) {
        this.owner = owner;
    }

    void handle(HttpExchange exchange, Guild guild, Member member) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET");
            sendError(exchange, 405, "METHOD_NOT_ALLOWED");
            return;
        }

        int days;
        String format;
        try {
            Map<String, String> query = owner.parseUrlEncoded(exchange.getRequestURI().getRawQuery());
            days = Integer.parseInt(query.getOrDefault("days", Integer.toString(GuildActivityService.MAX_DAYS)));
            format = query.getOrDefault("format", "json");
            if (days < 1 || days > GuildActivityService.MAX_DAYS || !List.of("json", "csv").contains(format)) {
                throw new IllegalArgumentException("Invalid report options");
            }
        } catch (IllegalArgumentException invalid) {
            sendError(exchange, 400, "INVALID_ANALYTICS_OPTIONS");
            return;
        }

        GuildActivityService analytics = owner.guildActivityService();
        if (analytics == null) {
            sendError(exchange, 503, "ANALYTICS_UNAVAILABLE");
            return;
        }

        Report report;
        try {
            Instant now = Instant.now();
            report = owner.dashboardReads().read(new DashboardReadCache.Key<Report>(guild.getIdLong(), "activity",
                    List.of(days, LocalDate.ofInstant(now, ZoneOffset.UTC))), 45,
                    () -> analytics.report(guild.getIdLong(), days, now));
        } catch (IllegalStateException unavailable) {
            LOGGER.warn("Could not load guild activity (guild {})", guild.getId());
            sendError(exchange, 503, "ANALYTICS_UNAVAILABLE");
            return;
        }
        List<VisibleChannel> channels = visibleChannels(report.channels(), guild, member);
        if ("csv".equals(format)) {
            downloadCsv(exchange, guild.getId(), report, channels);
        } else {
            owner.sendJson(exchange, 200, json(report, channels));
        }
    }

    private void sendError(HttpExchange exchange, int status, String code) throws IOException {
        owner.sendJson(exchange, status, DataObject.empty().put("errorCode", code));
    }

    private static List<VisibleChannel> visibleChannels(List<Channel> rows, Guild guild, Member member) {
        List<VisibleChannel> visible = new ArrayList<>();
        for (Channel row : rows) {
            GuildChannel channel = guild.getGuildChannelById(row.id());
            if (canView(member, channel)) {
                visible.add(new VisibleChannel(channel.getId(), channel.getName(), row.messages(), row.voiceMillis()));
            }
        }
        return visible;
    }

    static boolean canView(Member member, GuildChannel channel) {
        if (channel == null || !member.hasPermission(channel, Permission.VIEW_CHANNEL)) {
            return false;
        }
        return !(channel instanceof ThreadChannel thread) || thread.isPublic()
                || member.hasPermission(thread, Permission.MANAGE_THREADS)
                || thread.getThreadMemberById(member.getIdLong()) != null;
    }

    private static DataObject json(Report report, List<VisibleChannel> channels) {
        DataArray daily = DataArray.empty();
        for (var day : report.days()) {
            var membership = day.membership();
            daily.add(activity(day.activity()).put("date", day.date().toString())
                    .put("joined", membership.joined()).put("left", membership.left())
                    .put("eligible7", membership.eligible7()).put("retained7", membership.retained7())
                    .put("eligible30", membership.eligible30()).put("retained30", membership.retained30()));
        }
        DataArray hourly = DataArray.empty();
        for (Activity hour : report.hours()) {
            hourly.add(activity(hour).put("hour", hour.bucket()));
        }
        DataArray channelRows = DataArray.empty();
        for (VisibleChannel channel : channels) {
            channelRows.add(DataObject.empty().put("id", channel.id()).put("name", channel.name())
                    .put("messages", channel.messages()).put("voiceMillis", channel.voiceMillis()));
        }
        return DataObject.empty().put("timezone", TIMEZONE)
                .put("daily", daily).put("hourly", hourly).put("channels", channelRows);
    }

    private static DataObject activity(Activity row) {
        return DataObject.empty().put("activeMembers", row.activeMembers())
                .put("messages", row.messages()).put("voiceMillis", row.voiceMillis())
                .put("musicPlays", row.musicPlays());
    }

    private static void downloadCsv(HttpExchange exchange, String guildId, Report report, List<VisibleChannel> channels)
            throws IOException {
        byte[] bytes = csv(report, channels).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/csv; charset=UTF-8");
        exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"activity-" + guildId
                + "-" + report.days().getLast().date() + ".csv\"");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var response = exchange.getResponseBody()) {
            response.write(bytes);
        }
    }

    static String csv(Report report, List<VisibleChannel> channels) {
        var out = new StringBuilder("\uFEFF");
        csvRow(out, "type", "timezone", "date", "hour", "channel_id", "channel_name", "active_members",
                "messages", "voice_milliseconds", "music_plays", "joined", "left", "eligible_7d", "retained_7d",
                "eligible_30d", "retained_30d");
        for (var day : report.days()) {
            var a = day.activity();
            var m = day.membership();
            csvRow(out, "daily", TIMEZONE, day.date(), "", "", "", a.activeMembers(), a.messages(),
                    a.voiceMillis(), a.musicPlays(), m.joined(), m.left(), m.eligible7(), m.retained7(),
                    m.eligible30(), m.retained30());
        }
        for (Activity a : report.hours()) {
            csvRow(out, "hourly", TIMEZONE, "", a.bucket(), "", "", a.activeMembers(), a.messages(),
                    a.voiceMillis(), a.musicPlays(), "", "", "", "", "", "");
        }
        for (VisibleChannel channel : channels) {
            csvRow(out, "channel", TIMEZONE, "", "", channel.id(), safeChannelName(channel.name()), "",
                    channel.messages(), channel.voiceMillis(), "", "", "", "", "", "", "");
        }
        return out.toString();
    }

    private static String safeChannelName(String name) {
        String stripped = name.stripLeading();
        if ((!stripped.isEmpty() && "=+-@\uFF1D\uFF0B\uFF0D\uFF20".indexOf(stripped.charAt(0)) >= 0)
                || (!name.isEmpty() && "\t\r\n".indexOf(name.charAt(0)) >= 0)) {
            return "'" + name;
        }
        return name;
    }

    private static void csvRow(StringBuilder out, Object... columns) {
        for (int i = 0; i < columns.length; i++) {
            if (i > 0) {
                out.append(',');
            }
            String value = columns[i].toString();
            if (value.chars().anyMatch(c -> c == ',' || c == '"' || c == '\r' || c == '\n')) {
                out.append('"').append(value.replace("\"", "\"\"")).append('"');
            } else {
                out.append(value);
            }
        }
        out.append("\r\n");
    }

    record VisibleChannel(String id, String name, long messages, long voiceMillis) {}
}

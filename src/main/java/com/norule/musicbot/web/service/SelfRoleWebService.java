package com.norule.musicbot.web.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.norule.musicbot.discord.bot.ops.selfrole.SelfRoleOps;
import com.norule.musicbot.domain.selfrole.SelfRoleConfig;
import com.norule.musicbot.discord.bot.service.roles.DiscordRolePermissions;
import com.norule.musicbot.discord.bot.service.roles.RoleAssignmentFailure;
import com.norule.musicbot.domain.selfrole.SelfRoleConfig.Panel;
import com.norule.musicbot.domain.selfrole.SelfRoleConfig.Rejected;
import com.norule.musicbot.domain.selfrole.SelfRoleConfig.Settings;
import com.norule.musicbot.service.selfrole.SelfRoleRepository;
import com.norule.musicbot.service.selfrole.SelfRoleService.Snapshot;
import com.norule.musicbot.web.infra.WebControlServer;
import com.sun.net.httpserver.HttpExchange;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class SelfRoleWebService {
    private static final Logger LOGGER = LoggerFactory.getLogger(SelfRoleWebService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final WebControlServer owner;
    private final DiscordRolePermissions permissions = new DiscordRolePermissions();

    public SelfRoleWebService(WebControlServer owner) {
        this.owner = owner;
    }

    void handle(HttpExchange exchange, Guild guild, String userId, String action, DashboardRequestGuard.Kind kind)
            throws IOException {
        String lang = owner.normalizeLang(owner.parseUrlEncoded(exchange.getRequestURI().getRawQuery()).get("lang"));
        try {
            String method = exchange.getRequestMethod();
            Member actor = owner.dashboardMember(guild, Long.parseLong(userId), !"GET".equals(method));
            permissions.manager(actor);
            SelfRoleOps ops = owner.selfRoleOps();
            SelfRoleConfig.require(ops != null, "unavailable");
            owner.dashboardGuard().runGuild(exchange, guild.getIdLong(), kind, () -> {
                Object result;
                if ("GET".equals(method)) {
                    result = read(ops, exchange, guild, actor, action);
                } else if ("POST".equals(method)) {
                    result = write(ops, exchange, guild, actor, action);
                } else {
                    error(exchange, 405, lang, "invalid");
                    return;
                }
                int status = result instanceof DeleteResult deletion && !deletion.complete() ? 202 : 200;
                owner.sendJson(exchange, status, DataObject.fromJson(JSON.writeValueAsString(Map.of("data", result))));
            });
        } catch (RoleAssignmentFailure failure) {
            owner.sendJson(exchange, RoleAssignmentWebError.status(failure.reason()), RoleAssignmentWebError.body(failure)
                    .put("error", failure.text(owner.i18n(), lang, false)));
        } catch (Rejected failure) {
            int status = switch (failure.code()) {
                case "permission", "protected_role" -> 403;
                case "not_found" -> 404;
                case "stale", "exists", "deleting" -> 409;
                case "busy", "unavailable" -> 503;
                default -> 400;
            };
            error(exchange, status, lang, failure.code());
        } catch (net.dv8tion.jda.api.exceptions.ErrorResponseException failure) {
            if (failure.getErrorResponse() == net.dv8tion.jda.api.requests.ErrorResponse.UNKNOWN_MEMBER) {
                error(exchange, 403, lang, "permission");
            } else {
                error(exchange, 502, lang, "failed");
            }
        } catch (JsonProcessingException failure) {
            error(exchange, 400, lang, "invalid");
        } catch (RuntimeException failure) {
            LOGGER.warn("Dashboard self-role request failed guild={} reason={}", guild.getId(), failure.getClass().getSimpleName());
            error(exchange, 502, lang, "failed");
        }
    }

    private Object read(SelfRoleOps ops, HttpExchange exchange, Guild guild, Member actor, String action) {
        return switch (action) {
            case "" -> {
                var snapshot = ops.view(guild);
                var channels = guild.getChannels().stream()
                        .filter(channel -> channel.getType() == ChannelType.TEXT || channel.getType() == ChannelType.NEWS)
                        .filter(channel -> channel instanceof GuildMessageChannel messages && messages.canTalk(actor))
                        .map(channel -> Map.of("id", channel.getId(), "name", channel.getName())).toList();
                var roles = guild.getRoles().stream().filter(role -> !role.isPublicRole())
                        .map(role -> Map.of("id", role.getId(), "name", role.getName())).toList();
                var assignable = ops.assignable(actor).stream().map(role -> role.getId()).toList();
                int days = Math.min(30, snapshot.settings().retentionDays());
                var totals = owner.dashboardReads().read(new DashboardReadCache.Key<SelfRoleRepository.Totals>(
                        guild.getIdLong(), "self-role-totals", days), 30,
                        () -> ops.totals(actor, System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days)));
                yield Map.of("panels", snapshot.panels(), "settings", snapshot.settings(), "channels", channels,
                        "roles", roles, "assignable", assignable, "totals", totals, "days", days,
                        "panelStates", panelStates(snapshot));
            }
            case "panel-state" -> {
                var snapshot = ops.view(guild);
                yield Map.of("panels", snapshot.panels(), "panelStates", panelStates(snapshot));
            }
            case "logs" -> {
                var query = owner.parseUrlEncoded(exchange.getRequestURI().getRawQuery());
                String member = filter(query.getOrDefault("member", ""));
                String role = filter(query.getOrDefault("role", ""));
                long days = Math.clamp(owner.parseLong(query.get("days"), 90), 1, 365);
                long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days);
                yield ops.audit(actor, member, role, cutoff, 100);
            }
            default -> throw new Rejected("not_found");
        };
    }

    private static Map<String, PanelState> panelStates(Snapshot snapshot) {
        var states = new LinkedHashMap<String, PanelState>();
        for (Panel panel : snapshot.panels()) {
            var lifecycle = snapshot.lifecycle(panel.id());
            String reason = lifecycle.cleanup().stream().filter(job -> job.nextAttempt() == Long.MAX_VALUE)
                    .map(job -> job.reason()).findFirst().orElse("");
            states.put(panel.id(), new PanelState(snapshot.panelStatus(panel), reason,
                    lifecycle.nextAttempt() != Long.MAX_VALUE));
        }
        return states;
    }

    private Object write(SelfRoleOps ops, HttpExchange exchange, Guild guild, Member actor, String action) throws IOException {
        String json = owner.readBody(exchange);
        return switch (action) {
            case "create", "save" -> {
                Panel draft = JSON.readValue(json, Panel.class);
                SelfRoleConfig.require(draft != null, "invalid");
                yield "create".equals(action) ? ops.create(actor, draft)
                        : ops.edit(actor, draft.id(), draft.version(), old -> draft, key -> panelText(guild, key));
            }
            case "settings" -> {
                Settings settings = JSON.readValue(json, Settings.class);
                SelfRoleConfig.require(settings != null, "invalid");
                yield ops.configure(actor, old -> settings);
            }
            case "publish", "delete", "clone", "enable", "disable", "retry-cleanup" -> {
                var request = JSON.readValue(json, PanelAction.class);
                SelfRoleConfig.require(request != null, "invalid");
                String id = SelfRoleConfig.panelId(request.id());
                yield switch (action) {
                    case "publish" -> {
                        if (request.draft() == null) {
                            yield ops.publish(actor, id, request.channel() == null ? "" : request.channel(),
                                    key -> panelText(guild, key));
                        }
                        SelfRoleConfig.require(id.equals(request.draft().id()), "invalid");
                        yield ops.publish(actor, request.draft(), key -> panelText(guild, key));
                    }
                    case "clone" -> ops.clone(actor, id, request.newId(), request.name());
                    case "enable", "disable" -> ops.toggle(actor, id, "enable".equals(action), key -> panelText(guild, key));
                    case "retry-cleanup" -> {
                        ops.retryCleanup(actor, id);
                        yield true;
                    }
                    default -> new DeleteResult(ops.delete(actor, id, request.version()));
                };
            }
            default -> throw new Rejected("not_found");
        };
    }

    private String panelText(Guild guild, String key) {
        return owner.i18n().t(owner.settingsService().getLanguage(guild.getIdLong()), "self_role." + key);
    }

    private static String filter(String value) {
        return value.isBlank() ? "" : SelfRoleConfig.snowflake(value);
    }

    private void error(HttpExchange exchange, int status, String lang, String code) throws IOException {
        owner.sendJson(exchange, status, DataObject.empty().put("error", owner.i18n().t(lang, "self_role." + code))
                .put("errorCode", "SELF_ROLE_" + code.toUpperCase(java.util.Locale.ROOT)));
    }

    private record PanelAction(String id, String channel, String newId, String name, int version, Panel draft) {}
    private record PanelState(String status, String reason, boolean cleanupPending) {}
    private record DeleteResult(boolean complete) {}
}

package com.norule.musicbot.web.controller;

import com.norule.musicbot.web.infra.WebControlServer;
import com.norule.musicbot.web.adapter.DiscordOAuthClient.GuildList;
import com.norule.musicbot.web.service.DashboardReadCache;
import com.norule.musicbot.web.session.WebSessionManager;
import com.sun.net.httpserver.HttpExchange;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.SelfUser;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

public final class WebMetadataController {
    private final WebControlServer owner;

    public WebMetadataController(WebControlServer owner) {
        this.owner = owner;
    }

    public void handleApiBot(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            owner.sendJson(exchange, 405, DataObject.empty().put("error", "Method Not Allowed"));
            return;
        }

        owner.dashboardGuard().publicMetadata(exchange, () -> sendBot(exchange));
    }

    private void sendBot(HttpExchange exchange) throws IOException {
        String id = "";
        String username = "NoRule Bot";
        String avatarUrl = "";
        if (owner.jda() != null) {
            SelfUser bot = owner.jda().getSelfUser();
            id = bot.getId();
            username = bot.getName();
            avatarUrl = bot.getEffectiveAvatarUrl();
        }
        owner.sendJson(exchange, 200, DataObject.empty()
                .put("id", id)
                .put("username", username)
                .put("avatarUrl", avatarUrl));
    }

    public void handleApiWebI18n(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            owner.sendJson(exchange, 405, DataObject.empty().put("error", "Method Not Allowed"));
            return;
        }
        owner.dashboardGuard().publicMetadata(exchange, () -> owner.sendJson(exchange, 200,
                owner.dashboardReads().read(new DashboardReadCache.Key<>(0, "web-i18n", owner.languageDir()), 30,
                        this::buildWebI18n)));
    }

    private DataObject buildWebI18n() {
        Map<String, Map<String, String>> bundles = owner.webLanguageService().loadWebBundles();
        DataArray uiLanguages = DataArray.empty();
        for (Map.Entry<String, Map<String, String>> entry : bundles.entrySet()) {
            String code = entry.getKey();
            Map<String, String> bundle = entry.getValue();
            String label = bundle.getOrDefault("lang", bundle.getOrDefault("language.name", code));
            uiLanguages.add(DataObject.empty()
                    .put("code", code)
                    .put("label", label));
        }
        DataArray botLanguages = DataArray.empty();
        for (Map.Entry<String, String> entry : owner.i18n().getAvailableLanguages().entrySet()) {
            botLanguages.add(DataObject.empty()
                    .put("code", entry.getKey())
                    .put("label", entry.getValue()));
        }
        DataObject bundlesJson = DataObject.empty();
        for (Map.Entry<String, Map<String, String>> entry : bundles.entrySet()) {
            DataObject one = DataObject.empty();
            for (Map.Entry<String, String> kv : entry.getValue().entrySet()) {
                one.put(kv.getKey(), kv.getValue());
            }
            bundlesJson.put(entry.getKey(), one);
        }
        String defaultUiLang = bundles.containsKey("zh-TW")
                ? "zh-TW"
                : (bundles.isEmpty() ? "en" : bundles.keySet().iterator().next());
        return DataObject.empty()
                .put("defaultLanguage", defaultUiLang)
                .put("uiLanguages", uiLanguages)
                .put("botLanguages", botLanguages)
                .put("bundles", bundlesJson);
    }

    public void handleApiGuilds(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            owner.sendJson(exchange, 405, DataObject.empty().put("error", "Method Not Allowed"));
            return;
        }
        WebSessionManager.WebSession session = owner.sessionManager().requireSession(exchange);
        if (session == null || session.accessToken == null || session.accessToken.isBlank()) {
            owner.sendJson(exchange, 401, DataObject.empty().put("error", "Unauthorized"));
            return;
        }

        owner.dashboardGuard().guildList(exchange, session.userId, () -> sendGuildList(exchange, session));
    }

    private void sendGuildList(HttpExchange exchange, WebSessionManager.WebSession session) throws IOException {
        GuildList reply;
        try {
            reply = owner.dashboardReads().read(new DashboardReadCache.Key<GuildList>(0, "guild-list", session),
                    result -> result.status() == 429 ? result.retryAfterSeconds() : result.guilds() == null ? 0 : 10,
                    () -> fetchGuildList(session));
        } catch (RuntimeException failure) {
            owner.sendJson(exchange, 502, DataObject.empty().put("error", "Failed to load user guilds"));
            return;
        }
        if (reply.status() == 429) {
            owner.dashboardGuard().discordRateLimited(exchange, reply.retryAfterSeconds());
            return;
        }
        if (reply.guilds() == null) {
            owner.sendJson(exchange, reply.status() == 401 ? 401 : 502,
                    DataObject.empty().put("error", "Failed to load user guilds"));
            return;
        }
        DataArray userGuilds = reply.guilds();
        DataArray guilds = DataArray.empty();
        for (int i = 0; i < userGuilds.length(); i++) {
            DataObject rawGuild = userGuilds.getObject(i);
            String guildId = rawGuild.getString("id", "");
            if (guildId.isBlank()) {
                continue;
            }
            String permissions = rawGuild.getString("permissions_new", rawGuild.getString("permissions", "0"));
            if (!owner.hasManagePermissionInGuild(permissions)) {
                continue;
            }
            String guildName = rawGuild.getString("name", "Unknown Guild");
            String icon = rawGuild.getString("icon", "");
            Guild botGuild = owner.jda().getGuildById(guildId);
            boolean botInGuild = botGuild != null;
            boolean botCanManage = botInGuild && botGuild.getSelfMember().hasPermission(Permission.MANAGE_SERVER);

            guilds.add(DataObject.empty()
                    .put("id", guildId)
                    .put("name", guildName)
                    .put("iconUrl", owner.buildGuildIconUrl(guildId, icon))
                    .put("botInGuild", botInGuild)
                    .put("botCanManage", botCanManage)
                    .put("manageUrl", "/?guild=" + guildId)
                    .put("inviteUrl", owner.buildBotInviteUrl(guildId)));
        }
        owner.sendJson(exchange, 200, DataObject.empty().put("guilds", guilds));
    }

    private GuildList fetchGuildList(WebSessionManager.WebSession session) {
        try {
            return owner.discordOAuthClient().fetchUserGuilds(session.accessToken);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Guild list lookup interrupted", interrupted);
        }
    }
}




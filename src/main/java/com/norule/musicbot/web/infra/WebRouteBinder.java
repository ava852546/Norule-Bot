package com.norule.musicbot.web.infra;

import com.norule.musicbot.web.controller.GuildSettingsController;
import com.norule.musicbot.web.controller.MinecraftStatusController;
import com.norule.musicbot.web.controller.ShortUrlController;
import com.norule.musicbot.web.controller.WebAuthController;
import com.norule.musicbot.web.controller.WebMetadataController;
import com.norule.musicbot.web.controller.WebHoneypotController;
import com.norule.musicbot.web.controller.WebStaticAssetController;
import com.norule.musicbot.web.ops.WebHoneypotOps;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

final class WebRouteBinder {
    private final WebAuthController authController;
    private final WebMetadataController metadataController;
    private final GuildSettingsController guildSettingsController;
    private final ShortUrlController shortUrlController;
    private final MinecraftStatusController minecraftStatusController;
    private final WebStaticAssetController staticAssetController;

    WebRouteBinder(WebAuthController authController,
                   WebMetadataController metadataController,
                   GuildSettingsController guildSettingsController,
                   ShortUrlController shortUrlController,
                   MinecraftStatusController minecraftStatusController,
                   WebStaticAssetController staticAssetController) {
        this.authController = authController;
        this.metadataController = metadataController;
        this.guildSettingsController = guildSettingsController;
        this.shortUrlController = shortUrlController;
        this.minecraftStatusController = minecraftStatusController;
        this.staticAssetController = staticAssetController;
    }

    void bind(HttpServer server, WebControlServer web, WebHoneypotOps honeypot) {
        var filter = honeypot == null ? null : new WebHoneypotFilter(honeypot);
        bind(server, "/auth/login", authController::handleAuthLogin, filter);
        bind(server, "/auth/callback", authController::handleAuthCallback, filter);
        bind(server, "/auth/logout", authController::handleAuthLogout, filter);
        bind(server, "/api/bot", metadataController::handleApiBot, filter);
        bind(server, "/api/me", authController::handleApiMe, filter);
        bind(server, "/api/guilds", metadataController::handleApiGuilds, filter);
        bind(server, "/api/web/i18n", metadataController::handleApiWebI18n, filter);
        bind(server, "/api/short", shortUrlController::handleCreateShortUrl, filter);
        bind(server, "/api/minecraft/status", minecraftStatusController::handleApiMinecraftStatus, filter);
        bind(server, "/api/guild/", guildSettingsController::handleApiGuildRoute, filter);
        bind(server, "/web/", staticAssetController::handleWebAsset, filter);
        bind(server, "/", staticAssetController::handleRoot, filter);
        if (honeypot != null) {
            bind(server, WebHoneypotController.PATH, new WebHoneypotController(web, honeypot)::handle, filter);
        }
    }

    private static void bind(HttpServer server, String path, HttpHandler handler, WebHoneypotFilter filter) {
        var context = server.createContext(path, handler);
        if (filter != null) context.getFilters().add(filter);
    }
}

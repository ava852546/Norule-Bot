package com.norule.musicbot.web.adapter;

import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

public final class DiscordOAuthClient {
    private static final int DEFAULT_TIMEOUT_SECONDS = 15;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS))
            .build();

    public String exchangeToken(String clientId, String clientSecret, String redirectUri, String code)
            throws IOException, InterruptedException {
        String body = "client_id=" + encode(clientId)
                + "&client_secret=" + encode(clientSecret)
                + "&grant_type=authorization_code"
                + "&code=" + encode(code)
                + "&redirect_uri=" + encode(redirectUri);
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://discord.com/api/oauth2/token"))
                .timeout(Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("token exchange failed: HTTP " + response.statusCode());
        }
        DataObject json = DataObject.fromJson(response.body());
        String token = json.getString("access_token", "");
        if (token.isBlank()) {
            throw new IllegalStateException("access_token missing");
        }
        return token;
    }

    public DataObject fetchMe(String accessToken) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://discord.com/api/users/@me"))
                .timeout(Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS))
                .header("Authorization", "Bearer " + accessToken)
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("failed to load profile: HTTP " + response.statusCode());
        }
        return DataObject.fromJson(response.body());
    }

    public record GuildList(DataArray guilds, int status, Instant retryAt) {
        public int retryAfterSeconds() {
            if (retryAt == null) return 0;
            return (int) Math.clamp((Duration.between(Instant.now(), retryAt).toMillis() + 999) / 1000, 1, Integer.MAX_VALUE);
        }
    }

    public GuildList fetchUserGuilds(String accessToken) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://discord.com/api/users/@me/guilds"))
                .timeout(Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS))
                .header("Authorization", "Bearer " + accessToken)
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 429) {
            return new GuildList(null, 429, Instant.now().plusSeconds(retryAfter(response)));
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            return new GuildList(null, response.statusCode(), null);
        }
        return new GuildList(DataArray.fromJson(response.body()), response.statusCode(), null);
    }

    private static long retryAfter(HttpResponse<String> response) {
        double seconds = 1;
        try {
            seconds = Math.max(seconds, Double.parseDouble(response.headers().firstValue("Retry-After").orElse("1")));
        } catch (NumberFormatException ignored) {
            // Discord also includes a duration in its rate-limit response.
        }
        try {
            double bodySeconds = Double.parseDouble(String.valueOf(DataObject.fromJson(response.body()).get("retry_after")));
            if (Double.isFinite(bodySeconds)) seconds = Math.max(seconds, bodySeconds);
        } catch (IllegalArgumentException | net.dv8tion.jda.api.exceptions.ParsingException ignored) {
            // The header still applies when an upstream error has a different body format.
        }
        return Double.isFinite(seconds) ? Math.clamp((long) Math.ceil(seconds), 1, Integer.MAX_VALUE) : 1;
    }

    private String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }
}

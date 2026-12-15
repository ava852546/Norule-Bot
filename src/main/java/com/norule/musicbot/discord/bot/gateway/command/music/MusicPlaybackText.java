package com.norule.musicbot.discord.bot.gateway.command.music;

import com.norule.musicbot.domain.music.YoutubePlaybackErrorMapper;
import com.norule.musicbot.i18n.I18nService;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;

import java.util.Objects;
import java.util.function.Supplier;

public final class MusicPlaybackText {
    private static final String SPOTIFY_GENERATED_PLAYLIST_UNAVAILABLE_KEY =
            "music.spotify_generated_playlist_unavailable";
    private final Supplier<I18nService> i18nSupplier;

    public MusicPlaybackText(Supplier<I18nService> i18nSupplier) {
        this.i18nSupplier = Objects.requireNonNull(i18nSupplier, "i18nSupplier");
    }

    public String detectSource(AudioTrack track) {
        if (track == null || track.getSourceManager() == null) {
            return "unknown";
        }
        String sourceName = track.getSourceManager().getSourceName();
        return sourceName == null || sourceName.isBlank()
                ? "unknown"
                : sourceName.trim().toLowerCase(java.util.Locale.ROOT);
    }

    public String mapRepeatLabel(String lang, String mode) {
        String normalized = mode == null ? "OFF" : mode.toUpperCase();
        return switch (normalized) {
            case "SINGLE" -> i18n().t(lang, "music.repeat_single");
            case "ALL" -> i18n().t(lang, "music.repeat_all");
            default -> i18n().t(lang, "music.repeat_off");
        };
    }

    public String mapMusicLoadError(String lang, String rawError) {
        if ("music.youtube_login_required".equals(YoutubePlaybackErrorMapper.toMessageKey(rawError))) {
            return youtubeLoginRequired(lang);
        }
        String specific = switch (rawError == null ? "" : rawError.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "YOUTUBE_SOURCE_COOLDOWN" -> "youtube_source_cooldown";
            case "YOUTUBE_HTTP_RATE_LIMITED" -> "audio_source_rate_limited";
            case "YOUTUBE_ADMISSION_BUSY" -> "playlist_load_full";
            case "YOUTUBE_COMPANION_UNAVAILABLE" -> "youtube_companion_unavailable";
            case "YOUTUBE_COMPANION_TIMEOUT" -> "youtube_companion_timeout";
            case "YOUTUBE_COMPANION_STREAM_UNAVAILABLE" -> "youtube_companion_stream_unavailable";
            case "YOUTUBE_CIPHER_PLAYER_SCRIPT_FAILED", "YOUTUBE_CIPHER_SCRIPT_PARSE_FAILED",
                    "YOUTUBE_CIPHER_INVALID_RESPONSE", "YOUTUBE_CIPHER_TIMEOUT", "YOUTUBE_CIPHER_UNAVAILABLE" ->
                    "youtube_source_temporary_failure";
            case "SPOTIFY_PLAYLIST_PRIVATE" -> "spotify_playlist_private";
            case "SPOTIFY_PLAYLIST_UNAVAILABLE" -> "spotify_playlist_unavailable";
            default -> null;
        };
        if (specific != null) {
            String key = "music." + specific;
            String translated = i18n().t(lang, key);
            return key.equals(translated) ? playbackAdminRequired(lang) : translated;
        }
        if (isInternalPlaybackFailure(rawError)) {
            return playbackAdminRequired(lang);
        }
        if ("SPOTIFY_GENERATED_PLAYLIST_UNAVAILABLE".equalsIgnoreCase(rawError)
                || "AUDIO_SPOTIFY_GENERATED_PLAYLIST_UNAVAILABLE".equalsIgnoreCase(rawError)) {
            return spotifyGeneratedPlaylistUnavailable(lang);
        }
        if ("SPOTIFY_RATE_LIMITED".equalsIgnoreCase(rawError)
                || "SPOTIFY_PLAYLIST_COOLDOWN".equalsIgnoreCase(rawError)) {
            return i18n().t(lang, "music.spotify_playlist_rate_limited");
        }
        if ("SPOTIFY_RESTRICTED_OR_PERSONALIZED".equalsIgnoreCase(rawError)
                || "SPOTIFY_PERSONAL_PLAYLIST_UNSUPPORTED".equalsIgnoreCase(rawError)) {
            return i18n().t(lang, "music.spotify_playlist_restricted");
        }
        if ("SPOTIFY_PLAYLIST_EMPTY".equalsIgnoreCase(rawError)) {
            return i18n().t(lang, "music.spotify_playlist_empty");
        }
        if ("SPOTIFY_AUTH_FAILED".equalsIgnoreCase(rawError)) {
            return i18n().t(lang, "music.spotify_playlist_auth_failed");
        }
        if ("SPOTIFY_JAM_UNSUPPORTED".equalsIgnoreCase(rawError)) {
            return i18n().t(lang, "music.spotify_jam_unsupported");
        }
        if ("SPOTIFY_UNSUPPORTED_LINK".equalsIgnoreCase(rawError)) {
            return i18n().t(lang, "music.spotify_unsupported_link");
        }
        if ("SPOTIFY_SHOW_UNSUPPORTED".equalsIgnoreCase(rawError)) {
            return i18n().t(lang, "music.spotify_show_unsupported");
        }
        if ("SPOTIFY_EPISODE_UNSUPPORTED".equalsIgnoreCase(rawError)) {
            return i18n().t(lang, "music.spotify_episode_unsupported");
        }
        if ("YOUTUBE_PRECHECK_BLOCKED".equalsIgnoreCase(rawError)) {
            return i18n().t(lang, "music.youtube_precheck_blocked");
        }
        if ("YOUTUBE_PRECHECK_TIMEOUT".equalsIgnoreCase(rawError)) {
            return i18n().t(lang, "music.youtube_precheck_timeout");
        }
        if ("YOUTUBE_PRECHECK_UNAVAILABLE".equalsIgnoreCase(rawError)) {
            return i18n().t(lang, "music.youtube_precheck_unavailable");
        }
        if ("YOUTUBE_PRECHECK_INVALID".equalsIgnoreCase(rawError)) {
            return i18n().t(lang, "music.youtube_precheck_invalid");
        }
        if ("YOUTUBE_PRECHECK_UNKNOWN".equalsIgnoreCase(rawError)) {
            return i18n().t(lang, "music.youtube_precheck_unknown");
        }
        if (rawError != null && rawError.regionMatches(true, 0, "BILIBILI_", 0, "BILIBILI_".length())) {
            return bilibiliFailureText(lang, rawError);
        }
        if (rawError != null && rawError.regionMatches(true, 0, "YOUTUBE_", 0, "YOUTUBE_".length())) {
            return i18n().t(lang, switch (rawError.toUpperCase()) {
                case "YOUTUBE_BOT_DETECTED" -> "music.youtube_bot_detected";
                case "YOUTUBE_NO_SUPPORTED_AUDIO_STREAM" -> "music.youtube_no_supported_audio_stream";
                case "YOUTUBE_PLAYER_CONFIGURATION_ERROR" -> "music.youtube_player_configuration_error";
                case "YOUTUBE_VIDEO_UNAVAILABLE" -> "music.youtube_unavailable";
                case "YOUTUBE_VIDEO_PRIVATE" -> "music.youtube_private_video";
                case "YOUTUBE_VIDEO_AGE_RESTRICTED" -> "music.youtube_age_restricted";
                case "YOUTUBE_REGION_RESTRICTED" -> "music.youtube_region_restricted";
                case "YOUTUBE_DECODER_FAILURE" -> "music.youtube_decoder_failure";
                case "YOUTUBE_HTTP_FORBIDDEN" -> "music.youtube_http_forbidden";
                case "YOUTUBE_HTTP_BAD_REQUEST", "YOUTUBE_SIGNATURE_FAILURE", "YOUTUBE_CIPHER_FAILURE",
                        "YOUTUBE_NETWORK_TIMEOUT", "YOUTUBE_NETWORK_IO", "YOUTUBE_ALL_CLIENTS_FAILED",
                        "YOUTUBE_UNKNOWN" -> "music.youtube_source_temporary_failure";
                default -> "music.load_failed_generic";
            });
        }
        if (rawError != null && rawError.regionMatches(true, 0, "AUDIO_", 0, "AUDIO_".length())) {
            return i18n().t(lang, switch (rawError.toUpperCase()) {
                case "AUDIO_INVALID_INPUT" -> "music.audio_invalid_input";
                case "AUDIO_UNSUPPORTED_SOURCE" -> "music.audio_unsupported_source";
                case "AUDIO_DIRECT_HTTP_DISABLED" -> "music.audio_direct_http_disabled";
                case "AUDIO_DNS_FAILURE" -> "music.audio_dns_failure";
                case "AUDIO_CONNECT_TIMEOUT" -> "music.audio_connect_timeout";
                case "AUDIO_READ_TIMEOUT" -> "music.audio_read_timeout";
                case "AUDIO_HTTP_FORBIDDEN" -> "music.audio_http_forbidden";
                case "AUDIO_HTTP_NOT_FOUND" -> "music.audio_http_not_found";
                case "AUDIO_HTTP_SERVER_ERROR" -> "music.audio_http_server_error";
                case "AUDIO_UNSUPPORTED_FORMAT" -> "music.audio_unsupported_format";
                case "AUDIO_SOURCE_RATE_LIMITED" -> "music.audio_source_rate_limited";
                case "AUDIO_TRACK_STUCK" -> "music.audio_track_stuck";
                case "AUDIO_TRACK_RECOVERING" -> "music.audio_track_recovering";
                case "AUDIO_TRACK_RECOVERY_EXHAUSTED" -> "music.audio_track_recovery_exhausted";
                case "AUDIO_TRACK_RECOVERY_FAILED" -> "music.audio_track_recovery_failed";
                default -> "music.load_failed_generic";
            });
        }
        return i18n().t(lang, YoutubePlaybackErrorMapper.toMessageKey(rawError));
    }

    public boolean isCompanionFailure(String rawError) {
        if (rawError == null) {
            return false;
        }
        return switch (rawError.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "YOUTUBE_COMPANION_UNAVAILABLE", "YOUTUBE_COMPANION_TIMEOUT",
                    "YOUTUBE_COMPANION_AUTH_FAILED", "YOUTUBE_COMPANION_BAD_REQUEST",
                    "YOUTUBE_COMPANION_STREAM_UNAVAILABLE" -> true;
            default -> false;
        };
    }

    public boolean isInternalPlaybackFailure(String rawError) {
        if (rawError == null) return false;
        String error = rawError.toUpperCase(java.util.Locale.ROOT);
        return error.contains("CIPHER_REQUIRED_BUT_DISABLED") || error.contains("COMPANION_")
                || error.contains("BACKEND=COMPANION") || error.contains("MUSIC.CIPHER.")
                || error.equals("YOUTUBE_PLAYER_CONFIGURATION_ERROR")
                || error.equals("YOUTUBE_SIGNATURE_FAILURE") || error.equals("YOUTUBE_CIPHER_FAILURE");
    }

    public String companionPlaybackSkipped(String lang) {
        return playbackAdminRequired(lang);
    }

    private String playbackAdminRequired(String lang) {
        return translatedOrFallback(lang, "music.youtube_playback_admin_required",
                "This video cannot be played right now. Please contact an administrator.",
                "\u76ee\u524d\u7121\u6cd5\u64ad\u653e\u6b64\u5f71\u7247\uff0c\u8acb\u806f\u7d61\u7ba1\u7406\u54e1\u3002",
                "\u76ee\u524d\u65e0\u6cd5\u64ad\u653e\u6b64\u89c6\u9891\uff0c\u8bf7\u8054\u7cfb\u7ba1\u7406\u5458\u3002");
    }

    private String youtubeLoginRequired(String lang) {
        return translatedOrFallback(lang, "music.youtube_login_required",
                "This link requires login to play. The bot only supports videos that do not require login.",
                "\u6b64\u9023\u7d50\u9700\u8981\u767b\u5165\u624d\u80fd\u64ad\u653e\uff0c\u6a5f\u5668\u4eba\u53ea\u652f\u63f4\u7121\u9808\u767b\u5165\u7684\u5f71\u7247\u3002",
                "\u6b64\u94fe\u63a5\u9700\u8981\u767b\u5f55\u624d\u80fd\u64ad\u653e\uff0c\u673a\u5668\u4eba\u53ea\u652f\u6301\u65e0\u987b\u767b\u5f55\u7684\u89c6\u9891\u3002");
    }

    private String spotifyGeneratedPlaylistUnavailable(String lang) {
        return translatedOrFallback(
                lang,
                SPOTIFY_GENERATED_PLAYLIST_UNAVAILABLE_KEY,
                "This is a Spotify-generated or personalized playlist, and its tracks cannot currently be "
                        + "accessed. Please copy the tracks to a public playlist you created and try again.",
                "\u9019\u662f Spotify \u52d5\u614b\u7522\u751f\u6216\u500b\u4eba\u5316\u7684\u64ad\u653e\u6e05\u55ae\uff0c"
                        + "\u76ee\u524d\u7121\u6cd5\u53d6\u5f97\u5176\u4e2d\u7684\u6b4c\u66f2\u3002"
                        + "\u8acb\u5c07\u6b4c\u66f2\u8907\u88fd\u5230\u4f60\u81ea\u5df1\u5efa\u7acb\u7684\u516c\u958b\u64ad\u653e\u6e05\u55ae\u5f8c\u518d\u8a66\u3002",
                "\u8fd9\u662f Spotify \u52a8\u6001\u751f\u6210\u6216\u4e2a\u6027\u5316\u7684\u64ad\u653e\u5217\u8868\uff0c"
                        + "\u76ee\u524d\u65e0\u6cd5\u83b7\u53d6\u5176\u4e2d\u7684\u6b4c\u66f2\u3002"
                        + "\u8bf7\u5c06\u6b4c\u66f2\u590d\u5236\u5230\u4f60\u81ea\u5df1\u521b\u5efa\u7684\u516c\u5f00\u64ad\u653e\u5217\u8868\u540e\u91cd\u8bd5\u3002"
        );
    }

    private String bilibiliFailureText(String lang, String rawError) {
        String normalized = rawError.toUpperCase(java.util.Locale.ROOT);
        switch (normalized) {
            case "BILIBILI_DASH_AUDIO_EMPTY":
                return translatedOrFallback(lang, "music.bilibili_dash_audio_empty",
                        "Bilibili did not provide an audio track for this video.",
                        "Bilibili \u672a\u63d0\u4f9b\u9019\u90e8\u5f71\u7247\u7684\u97f3\u8a0a\u3002",
                        "Bilibili \u672a\u63d0\u4f9b\u8fd9\u90e8\u89c6\u9891\u7684\u97f3\u9891\u3002");
            case "BILIBILI_AUDIO_FORMAT_UNSUPPORTED":
                return translatedOrFallback(lang, "music.bilibili_audio_format_unsupported",
                        "This Bilibili video's audio format is not supported.",
                        "\u9019\u90e8 Bilibili \u5f71\u7247\u7684\u97f3\u8a0a\u683c\u5f0f\u5c1a\u4e0d\u652f\u63f4\u3002",
                        "\u8fd9\u90e8 Bilibili \u89c6\u9891\u7684\u97f3\u9891\u683c\u5f0f\u5c1a\u4e0d\u652f\u6301\u3002");
            case "BILIBILI_AUDIO_URL_MISSING":
                return translatedOrFallback(lang, "music.bilibili_audio_url_missing",
                        "Bilibili did not provide a usable audio URL for this video.",
                        "Bilibili \u672a\u63d0\u4f9b\u9019\u90e8\u5f71\u7247\u53ef\u7528\u7684\u97f3\u8a0a\u7db2\u5740\u3002",
                        "Bilibili \u672a\u63d0\u4f9b\u8fd9\u90e8\u89c6\u9891\u53ef\u7528\u7684\u97f3\u9891\u7f51\u5740\u3002");
            case "BILIBILI_AUDIO_RESPONSE_INVALID":
                return translatedOrFallback(lang, "music.bilibili_audio_response_invalid",
                        "Bilibili returned invalid audio information for this video.",
                        "Bilibili \u56de\u50b3\u7684\u5f71\u7247\u97f3\u8a0a\u8cc7\u6599\u4e0d\u5b8c\u6574\u6216\u683c\u5f0f\u7570\u5e38\u3002",
                        "Bilibili \u8fd4\u56de\u7684\u89c6\u9891\u97f3\u9891\u4fe1\u606f\u4e0d\u5b8c\u6574\u6216\u683c\u5f0f\u5f02\u5e38\u3002");
            default:
                break;
        }
        String key = switch (normalized) {
            case "BILIBILI_RISK_CONTROL" -> "music.bilibili_risk_control";
            case "BILIBILI_ACCESS_DENIED" -> "music.bilibili_access_denied";
            case "BILIBILI_RATE_LIMITED" -> "music.bilibili_rate_limited";
            case "BILIBILI_METADATA_FAILED" -> "music.bilibili_metadata_failed";
            case "BILIBILI_PLAYBACK_FAILED" -> "music.bilibili_playback_failed";
            case "BILIBILI_CDN_UNAVAILABLE" -> "music.bilibili_cdn_unavailable";
            default -> "music.load_failed_generic";
        };
        return translatedOrFallback(
                lang,
                key,
                "Bilibili temporarily rejected the playback request. Please try again later.",
                "Bilibili \u66ab\u6642\u62d2\u7d55\u64ad\u653e\u8acb\u6c42\uff0c\u8acb\u7a0d\u5f8c\u518d\u8a66\u3002",
                "Bilibili \u6682\u65f6\u62d2\u7edd\u64ad\u653e\u8bf7\u6c42\uff0c\u8bf7\u7a0d\u540e\u518d\u8bd5\u3002"
        );
    }

    private String translatedOrFallback(String lang,
                                        String key,
                                        String english,
                                        String traditionalChinese,
                                        String simplifiedChinese) {
        I18nService i18n = i18n();
        String translated = i18n.t(lang, key);
        if (!key.equals(translated)) {
            return translated;
        }
        return switch (i18n.normalizeLanguage(lang)) {
            case "zh-TW" -> traditionalChinese;
            case "zh-CN" -> simplifiedChinese;
            default -> english;
        };
    }

    private I18nService i18n() {
        return i18nSupplier.get();
    }
}

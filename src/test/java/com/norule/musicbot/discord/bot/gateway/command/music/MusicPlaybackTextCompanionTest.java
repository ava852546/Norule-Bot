package com.norule.musicbot.discord.bot.gateway.command.music;

import com.norule.musicbot.i18n.I18nService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MusicPlaybackTextCompanionTest {
    @TempDir
    Path languageDir;

    @Test
    void cipherPolicyFailureHasLocalizedTextRatherThanRawKey() {
        I18nService i18n = I18nService.load(languageDir, "en");
        MusicPlaybackText text = new MusicPlaybackText(() -> i18n);
        for (String lang : new String[]{"en", "zh-TW", "zh-CN"}) {
            String message = text.mapMusicLoadError(lang, "CIPHER_REQUIRED_BUT_DISABLED");
            org.junit.jupiter.api.Assertions.assertFalse(message.contains("music.cipher_required_but_disabled"));
            org.junit.jupiter.api.Assertions.assertFalse(message.contains("CIPHER_REQUIRED_BUT_DISABLED"));
            org.junit.jupiter.api.Assertions.assertFalse(message.contains("Cipher"));
        }
    }

    @Test
    void mapsCompanionFailuresToLocalizedMessages() {
        I18nService i18n = I18nService.load(languageDir, "en");
        MusicPlaybackText text = new MusicPlaybackText(() -> i18n);
        String expected = "This video cannot be played right now. Please contact an administrator.";

        for (String error : new String[] {
                "YOUTUBE_COMPANION_AUTH_FAILED",
                "YOUTUBE_COMPANION_BAD_REQUEST"
        }) {
            assertEquals(expected, text.mapMusicLoadError("en", error));
        }
        assertEquals(
                "This video cannot be played right now. Please contact an administrator.",
                text.companionPlaybackSkipped("en")
        );
    }

    @Test
    void oldLanguageFilesUseCurrentPlaybackGuidanceWithoutReplacingCustomText() throws IOException {
        for (String lang : new String[]{"zh-TW", "zh-CN", "en"}) {
            Files.writeString(languageDir.resolve(lang + ".yml"), """
                    music:
                      youtube_companion_unavailable: Invidious Companion is currently unavailable.
                      youtube_companion_timeout: Invidious Companion timed out while preparing this track.
                      youtube_companion_stream_unavailable: Invidious Companion could not provide a playable audio stream for this track.
                    """);
        }
        var i18n = I18nService.load(languageDir, "en");
        var text = new MusicPlaybackText(() -> i18n);
        for (String lang : new String[]{"zh-TW", "zh-CN", "en"}) {
            for (String error : new String[]{"YOUTUBE_COMPANION_UNAVAILABLE", "YOUTUBE_COMPANION_TIMEOUT",
                    "YOUTUBE_COMPANION_STREAM_UNAVAILABLE"}) {
                String message = text.mapMusicLoadError(lang, error);
                assertFalse(message.contains("Companion"));
                assertTrue(message.contains("/report"));
            }
        }

        Files.writeString(languageDir.resolve("en.yml"), "music:\n  youtube_companion_stream_unavailable: Try again soon.\n");
        var reloaded = I18nService.load(languageDir, "en");
        assertEquals("Try again soon.", reloaded.t("en", "music.youtube_companion_stream_unavailable"));
    }

    @Test
    void localizedFailuresAndDuplicateProgressKeepTheirMeaning() {
        var i18n = I18nService.load(languageDir, "en");
        var text = new MusicPlaybackText(() -> i18n);
        var resolver = new MusicTextResolver(() -> i18n);
        for (String lang : new String[]{"zh-TW", "zh-CN", "en"}) {
            var messages = new java.util.HashSet<String>();
            for (String category : new String[]{"YOUTUBE_COMPANION_TIMEOUT", "YOUTUBE_COMPANION_UNAVAILABLE",
                    "YOUTUBE_COMPANION_STREAM_UNAVAILABLE", "YOUTUBE_SOURCE_COOLDOWN", "YOUTUBE_HTTP_RATE_LIMITED",
                    "SPOTIFY_PLAYLIST_PRIVATE", "SPOTIFY_PLAYLIST_UNAVAILABLE"}) {
                String message = text.mapMusicLoadError(lang, category);
                org.junit.jupiter.api.Assertions.assertTrue(messages.add(message));
                org.junit.jupiter.api.Assertions.assertFalse(message.contains("music.") || message.contains("COMPANION"));
            }
            String duplicate = resolver.musicText(lang, "playlist_load_duplicate",
                    java.util.Map.of("name", "Test", "count", "100", "done", "13", "queued", "11"));
            org.junit.jupiter.api.Assertions.assertTrue(duplicate.contains("13") && duplicate.contains("100")
                    && duplicate.contains("11") && !duplicate.contains("{"));
        }
    }

    @Test
    void traditionalChineseMessagesDoNotExposeBackendDetails() {
        I18nService i18n = I18nService.load(languageDir, "zh-TW");
        MusicPlaybackText text = new MusicPlaybackText(() -> i18n);

        String expected = "\u76ee\u524d\u7121\u6cd5\u64ad\u653e\u6b64\u5f71\u7247\uff0c\u8acb\u806f\u7d61\u7ba1\u7406\u54e1\u3002";
        assertEquals(expected, text.mapMusicLoadError("zh-TW", "YOUTUBE_COMPANION_AUTH_FAILED"));
        assertEquals(expected, text.companionPlaybackSkipped("zh-TW"));
        assertEquals(expected, text.mapMusicLoadError("zh-TW", "CIPHER_REQUIRED_BUT_DISABLED: music.cipher.enabled=false"));
        assertEquals(expected, text.mapMusicLoadError("zh-TW", "YouTube playback failed: backend=COMPANION category=COMPANION_BAD_REQUEST"));
        org.junit.jupiter.api.Assertions.assertNotEquals(expected, text.mapMusicLoadError("zh-TW", "AUDIO_INVALID_INPUT"));
        org.junit.jupiter.api.Assertions.assertNotEquals(expected, text.mapMusicLoadError("zh-TW", "YOUTUBE_VIDEO_PRIVATE"));
    }
}

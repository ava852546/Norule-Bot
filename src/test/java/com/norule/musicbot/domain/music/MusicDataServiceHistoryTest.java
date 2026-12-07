package com.norule.musicbot.domain.music;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MusicDataServiceHistoryTest {
    @TempDir
    Path tempDir;

    @Test
    void emptyHistoryDoesNotBreakRecommendationFilteringOrHistoryDisplay() {
        MusicDataService service = new MusicDataService(tempDir, null, null, null);
        for (int limit : new int[] {-1, 0, 1, 10}) {
            assertTrue(service.getRecentHistory(1L, limit).isEmpty());
            assertFalse(service.wasRecentlyPlayed(1L, entry("New song"), limit));
        }
    }

    @Test
    void recentHistoryStillHonorsLimitAndDetectsPlayedTracks() {
        MusicDataService service = new MusicDataService(tempDir, null, null, null);
        var older = entry("Older song");
        var newest = entry("Newest song");
        service.recordTrackStarted(1L, older);
        service.recordTrackStarted(1L, newest);

        assertEquals(List.of(newest), service.getRecentHistory(1L, 1));
        assertEquals(List.of(newest, older), service.getRecentHistory(1L, 10));
        assertFalse(service.wasRecentlyPlayed(1L, older, 1));
        assertTrue(service.wasRecentlyPlayed(1L, older, 10));
        assertTrue(service.wasRecentlyPlayed(1L, newest, 0));
        assertFalse(service.wasRecentlyPlayed(1L, entry("Unplayed song"), 10));
    }

    @Test
    void playlistLookupCacheReflectsSqliteMutationsAndGuildRelease() {
        var service = new MusicDataService(tempDir, null, null, null, tempDir.resolve("cache-test.db"));
        try {
            assertEquals(null, service.cachedPlaylists(1));
            service.savePlaylist(1, "One", List.of(entry("A"), entry("B")), 5L, "owner");
            assertEquals(2, service.cachedPlaylists(1).getFirst().trackCount());
            assertEquals(null, service.cachedPlaylists(2));
            service.removePlaylistTrack(1, "One", 1, 5L);
            assertEquals(1, service.cachedPlaylists(1).getFirst().trackCount());
            service.deletePlaylist(1, "One", 5L);
            assertTrue(service.cachedPlaylists(1).isEmpty());
            service.release(1);
            assertEquals(null, service.cachedPlaylists(1));
            assertTrue(service.listPlaylists(1).isEmpty());
        } finally {
            assertTrue(service.stopPersistence(java.time.Duration.ofSeconds(5)));
        }
    }

    private MusicDataService.PlaybackEntry entry(String title) {
        return new MusicDataService.PlaybackEntry(System.currentTimeMillis(), title, "Fixture Artist",
                "youtube", "", "", 180_000L, null, "");
    }
}

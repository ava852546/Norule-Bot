package com.norule.musicbot.bootstrap;

import com.norule.musicbot.domain.music.MusicPlaybackMetrics;
import com.norule.musicbot.domain.music.MusicPlaybackMetrics.Hour;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;

/** One replaceable, bounded hourly roll-up for the existing local monitoring data directory. */
final class MusicMetricsHistoryStore {
    private static final Logger LOG = LoggerFactory.getLogger(MusicMetricsHistoryStore.class);
    private static final int VERSION = 0x4e4d0001;
    private static final int MAX_ROWS = 720 * (MusicPlaybackMetrics.Source.values().length + MusicPlaybackMetrics.Backend.values().length);
    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private final Path file;

    MusicMetricsHistoryStore(Path file) { this.file = file; }

    void restore(MusicPlaybackMetrics metrics) {
        if (!Files.isRegularFile(file)) return;
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (Files.size(file) > MAX_BYTES || in.readInt() != VERSION) throw new IOException("Invalid music metrics file");
            int size = readSize(in, MAX_ROWS);
            var rows = new ArrayList<Hour>(size);
            for (int i = 0; i < size; i++) {
                String dimension = readKey(in);
                long tick = in.readLong();
                long[] counts = readArray(in, MusicPlaybackMetrics.Counter.values().length, false);
                long[] histogram = readArray(in, 32, false);
                long[] guilds = readArray(in, 4, true);
                int errorCount = readSize(in, 97);
                var errors = new HashMap<String, Long>();
                for (int j = 0; j < errorCount; j++) errors.put(readKey(in), nonnegative(in.readLong()));
                rows.add(new Hour(dimension, tick, counts, histogram, errors, guilds,
                        nonnegative(in.readLong()), nonnegative(in.readLong())));
            }
            if (in.read() != -1) throw new IOException("Trailing music metrics data");
            metrics.restoreHours(rows);
        } catch (IOException failure) {
            LOG.warn("event=MUSIC_METRICS_HISTORY_UNAVAILABLE phase=READ cause={}", failure.getClass().getSimpleName());
        }
    }

    synchronized void save(MusicPlaybackMetrics metrics) {
        Path temporary = null;
        try {
            var rows = metrics.exportHours();
            if (rows.isEmpty()) return;
            Files.createDirectories(file.getParent());
            temporary = Files.createTempFile(file.getParent(), "music-metrics-", ".tmp");
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temporary)))) {
                out.writeInt(VERSION);
                out.writeInt(rows.size());
                for (Hour row : rows) {
                    out.writeUTF(row.dimension());
                    out.writeLong(row.tick());
                    writeArray(out, row.counters());
                    writeArray(out, row.histogram());
                    writeArray(out, row.guildSketch());
                    out.writeInt(row.errors().size());
                    for (var entry : row.errors().entrySet()) {
                        out.writeUTF(entry.getKey());
                        out.writeLong(entry.getValue());
                    }
                    out.writeLong(row.latencyMillis());
                    out.writeLong(row.latencySamples());
                }
            }
            if (Files.size(temporary) > MAX_BYTES) throw new IOException("Music metrics file size limit exceeded");
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException failure) {
            LOG.warn("event=MUSIC_METRICS_HISTORY_UNAVAILABLE phase=WRITE cause={}", failure.getClass().getSimpleName());
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); }
                catch (IOException failure) { LOG.debug("event=MUSIC_METRICS_TEMP_CLEANUP_FAILED"); }
            }
        }
    }

    private static int readSize(DataInputStream in, int maximum) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > maximum) throw new IOException("Invalid music metrics count");
        return size;
    }

    private static String readKey(DataInputStream in) throws IOException {
        String key = in.readUTF();
        if (!key.matches("[A-Z0-9_:]{1,96}")) throw new IOException("Invalid music metric key");
        return key;
    }

    private static long[] readArray(DataInputStream in, int limit, boolean signed) throws IOException {
        long[] array = new long[readSize(in, limit)];
        for (int i = 0; i < array.length; i++) array[i] = signed ? in.readLong() : nonnegative(in.readLong());
        return array;
    }

    private static void writeArray(DataOutputStream out, long[] values) throws IOException {
        out.writeInt(values.length);
        for (long value : values) out.writeLong(value);
    }

    private static long nonnegative(long value) throws IOException {
        if (value < 0) throw new IOException("Negative music metric");
        return value;
    }
}

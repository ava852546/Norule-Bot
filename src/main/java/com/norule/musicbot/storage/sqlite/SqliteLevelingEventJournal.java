package com.norule.musicbot.storage.sqlite;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.std.FromStringDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.norule.musicbot.domain.leveling.LevelRepository;
import com.norule.musicbot.domain.leveling.LevelRepository.Award;
import com.norule.musicbot.domain.leveling.LevelRepository.VoiceCheckpoint;
import com.norule.musicbot.service.leveling.LevelingService.EventJournal;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

public final class SqliteLevelingEventJournal implements EventJournal {
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new SimpleModule()
            .addSerializer(Instant.class, ToStringSerializer.instance)
            .addSerializer(LocalDate.class, ToStringSerializer.instance)
            .addDeserializer(Instant.class, new TimeReader<>(Instant.class, Instant::parse))
            .addDeserializer(LocalDate.class, new TimeReader<>(LocalDate.class, LocalDate::parse)));
    private final SqliteWriteJournal journal;

    public SqliteLevelingEventJournal(SqliteDatabase database) {
        this.journal = new SqliteWriteJournal(database.path(), "leveling");
    }

    @Override
    public void append(List<Award> awards, List<VoiceCheckpoint> checkpoints) throws IOException {
        journal.append(JSON.writeValueAsBytes(new Batch(awards, checkpoints)));
    }

    @Override
    public int replay(LevelRepository repository, Consumer<List<Award>> committed, Instant expireBefore, int limit) {
        return journal.replay(limit, payload -> {
            Batch batch;
            try {
                batch = JSON.readValue(payload, Batch.class);
            } catch (IOException invalid) {
                throw new SqliteWriteJournal.InvalidBatch();
            }
            if (batch == null || batch.awards() == null || batch.checkpoints() == null
                    || batch.awards().isEmpty() == batch.checkpoints().isEmpty()) {
                throw new SqliteWriteJournal.InvalidBatch();
            }
            if (batch.awards().isEmpty()) {
                repository.checkpointVoice(batch.checkpoints(), expireBefore);
            } else {
                committed.accept(repository.award(batch.awards()));
            }
        });
    }

    @Override
    public int pending() {
        return journal.pending();
    }

    @Override
    public void report(String event) {
        journal.report(event);
    }

    private record Batch(List<Award> awards, List<VoiceCheckpoint> checkpoints) {}

    private static final class TimeReader<T> extends FromStringDeserializer<T> {
        private final Function<String, T> parse;

        private TimeReader(Class<T> type, Function<String, T> parse) {
            super(type);
            this.parse = parse;
        }

        @Override
        protected T _deserialize(String value, com.fasterxml.jackson.databind.DeserializationContext context) {
            return parse.apply(value);
        }
    }
}

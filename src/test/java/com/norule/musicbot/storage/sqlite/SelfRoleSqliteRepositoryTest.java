package com.norule.musicbot.storage.sqlite;

import com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;
import com.norule.musicbot.domain.selfrole.SelfRoleRuleEngine.Change;
import com.norule.musicbot.service.selfrole.SelfRoleRepository.Operation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SelfRoleSqliteRepositoryTest {
    @TempDir Path directory;

    private SelfRoleSqliteRepository open() {
        return new SelfRoleSqliteRepository(new SqliteDatabase(directory.resolve("guild.db")));
    }

    @Test
    void migrationPersistsGuildIsolatedPanelBindingAndRules() {
        var repository = open();
        String snowflake = "9999999999999999999";
        var panel = Panel.draft("regions", "Regions", Layout.SELECT, Mode.SINGLE)
                .configured("regions", "Regions", true, List.of(new Item(snowflake, "", Style.SECONDARY, "", true, 5)))
                .binding(2, "20", "21");
        var settings = new Settings(1, 3, 45, true, List.of(new Group("region", 1, Conflict.REPLACE, Set.of(snowflake, "101"))),
                List.of(new Rule(snowflake, Condition.ALL, Set.of("102"))), 2);
        repository.savePanel("1", panel);
        repository.saveSettings("1", settings);
        repository = open();
        assertEquals(List.of(panel), repository.panels("1"));
        assertEquals(settings, repository.settings("1"));
        assertEquals(List.of(), repository.panels("2"));
        assertEquals(Settings.defaults(), repository.settings("2"));
        repository.deletePanel("2", "regions");
        assertEquals(List.of(panel), repository.panels("1"));
        repository.deletePanel("1", "regions");
        assertEquals(List.of(), repository.panels("1"));
    }

    @Test
    void journalsOnceAndRecordsObservedPartialOutcomeAfterRestart() {
        var repository = open();
        var operation = new Operation("50", "1", "2", "regions", new Change(Set.of("11"), Set.of("10")), 100);
        assertTrue(repository.begin(operation));
        assertFalse(repository.begin(operation));
        assertTrue(repository.hasPending("1", "2"));
        assertFalse(repository.hasPending("3", "2"));
        repository = open();
        assertEquals(List.of(), repository.due(60_099, 10));
        assertEquals(List.of(operation), repository.due(60_100, 10));
        repository.defer(operation, 61_000);
        assertEquals(List.of(), repository.due(60_999, 10));
        repository.finish(operation, Set.of("99"));
        repository.finish(operation, Set.of("11", "99"));
        assertFalse(repository.hasPending("1", "2"));
        var log = repository.audit("1", "2", "10", 0, 10);
        assertEquals(1, log.size());
        assertFalse(log.getFirst().added());
        assertEquals(List.of(), repository.audit("1", "", "11", 0, 10));
        assertEquals(List.of(), repository.audit("3", "", "", 0, 10));
    }

    @Test
    void appliesGuildAuditRetentionAndKeepsRecoverableOperations() {
        var repository = open();
        long now = System.currentTimeMillis();
        long then = now - TimeUnit.DAYS.toMillis(30);
        repository.saveSettings("1", new Settings(1, 0, 14, false, List.of(), List.of(), 2));
        for (String guild : List.of("1", "2")) {
            var operation = new Operation("10", guild, "20", "regions", new Change(Set.of("30"), Set.of()), then);
            repository.begin(operation);
            repository.finish(operation, Set.of("30"));
        }
        var pending = new Operation("11", "2", "20", "regions", new Change(Set.of("31"), Set.of()), now - 1000);
        repository.begin(pending);
        repository.prune(now);
        assertTrue(repository.audit("1", "", "", 0, 10).isEmpty());
        assertEquals(1, repository.audit("2", "", "", 0, 10).size());
        assertEquals(List.of(pending), repository.pending("2", 10));
    }
}

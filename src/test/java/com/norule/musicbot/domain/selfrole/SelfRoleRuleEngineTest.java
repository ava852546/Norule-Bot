package com.norule.musicbot.domain.selfrole;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;
import static org.junit.jupiter.api.Assertions.*;

class SelfRoleRuleEngineTest {
    private final SelfRoleRuleEngine engine = new SelfRoleRuleEngine();

    @Test
    void singleButtonsReplaceAndCanRemove() {
        Panel panel = panel("region", Mode.SINGLE, 0, 1, "10", "11");
        var result = engine.choose(panel, List.of(panel), Settings.defaults(), Set.of("10", "99"), Set.of("11"), true);
        assertEquals(Set.of("11"), result.add());
        assertEquals(Set.of("10"), result.remove());
        assertEquals(Set.of("10"), engine.choose(panel, List.of(panel), Settings.defaults(),
                Set.of("10"), Set.of("10"), true).remove());
    }

    @Test
    void multipleDropdownReplacesOnlyPanelRolesAndEnforcesMinimum() {
        Panel panel = panel("games", Mode.MULTIPLE, 1, 2, "10", "11", "12");
        var result = engine.choose(panel, List.of(panel), Settings.defaults(), Set.of("10", "99"), Set.of("11", "12"), false);
        assertEquals(Set.of("11", "12"), result.add());
        assertEquals(Set.of("10"), result.remove());
        assertEquals("panel_limit", assertThrows(Rejected.class, () -> engine.choose(panel,
                List.of(panel), Settings.defaults(), Set.of("10"), Set.of(), false)).code());
    }

    @Test
    void toggleAddOnlyAndRemoveOnlyBehaveIndependently() {
        Panel toggle = panel("toggle", Mode.TOGGLE, 0, 3, "10", "11");
        var result = engine.choose(toggle, List.of(toggle), Settings.defaults(), Set.of("10"), Set.of("10", "11"), false);
        assertEquals(Set.of("11"), result.add());
        assertEquals(Set.of("10"), result.remove());
        Panel add = panel("add", Mode.ADD_ONLY, 0, 1, "10");
        Panel remove = panel("remove", Mode.REMOVE_ONLY, 0, 1, "10");
        assertTrue(engine.choose(add, List.of(add), Settings.defaults(), Set.of("10"), Set.of("10"), true).empty());
        assertTrue(engine.choose(remove, List.of(remove), Settings.defaults(), Set.of(), Set.of("10"), true).empty());
        assertEquals(Set.of("10"), engine.choose(remove, List.of(remove), Settings.defaults(),
                Set.of("10"), Set.of("10"), true).remove());
    }

    @Test
    void crossPanelGroupSupportsReplacementAndRejection() {
        Panel first = panel("first", Mode.TOGGLE, 0, 2, "10", "11");
        Panel second = panel("second", Mode.TOGGLE, 0, 1, "12");
        List<Panel> panels = List.of(first, second);
        var replace = new Settings(0, 0, 90, false,
                List.of(new Group("region", 2, Conflict.REPLACE, Set.of("10", "11", "12"))), List.of(), 0);
        var reject = new Settings(0, 0, 90, false,
                List.of(new Group("region", 2, Conflict.REJECT, Set.of("10", "11", "12"))), List.of(), 0);
        var result = engine.choose(second, panels, replace, Set.of("10", "11"), Set.of("12"), true);
        assertEquals(Set.of("10"), result.remove());
        assertEquals(Set.of("12"), result.add());
        assertEquals("conflict", assertThrows(Rejected.class, () ->
                engine.choose(second, panels, reject, Set.of("10", "11"), Set.of("12"), true)).code());
    }

    @Test
    void allAnyAndNoneUseActualPreviouslyHeldRoles() {
        Panel panel = panel("roles", Mode.MULTIPLE, 0, 4, "10", "11", "12", "13");
        Settings settings = new Settings(0, 0, 90, false, List.of(), List.of(
                new Rule("10", Condition.ALL, Set.of("20", "21")),
                new Rule("11", Condition.ANY, Set.of("20", "21")),
                new Rule("12", Condition.NONE, Set.of("20")),
                new Rule("13", Condition.ALL, Set.of("11"))), 0);
        assertEquals(Set.of("11"), engine.choose(panel, List.of(panel), settings, Set.of("20"), Set.of("11"), true).add());
        assertEquals(Set.of("10", "11"), engine.choose(panel, List.of(panel), settings,
                Set.of("20", "21"), Set.of("10", "11"), false).add());
        assertEquals(Set.of("12"), engine.choose(panel, List.of(panel), settings, Set.of(), Set.of("12"), true).add());
        for (Set<String> denied : List.of(Set.of("10"), Set.of("12"), Set.of("11", "13"))) {
            assertEquals("prerequisite", assertThrows(Rejected.class, () ->
                    engine.choose(panel, List.of(panel), settings, Set.of("20"), denied, false)).code());
        }
    }

    @Test
    void automaticRemovalRejectsCyclesAndCascadesOnlyWhenEnabled() {
        Panel panel = panel("rules", Mode.TOGGLE, 0, 3, "10", "11", "12");
        var chain = List.of(new Rule("10", Condition.ALL, Set.of("20")), new Rule("11", Condition.ALL, Set.of("10")));
        assertEquals(Set.of("10", "11"), engine.reconcile(List.of(panel), new Settings(0, 0, 90, true, List.of(), chain, 0),
                Set.of("10", "11", "12")).remove());
        assertTrue(engine.reconcile(List.of(panel), new Settings(0, 0, 90, false, List.of(), chain, 0),
                Set.of("10", "11", "12")).empty());
        assertEquals("cycle", assertThrows(Rejected.class, () -> new Settings(0, 0, 90, true, List.of(),
                List.of(new Rule("10", Condition.ALL, Set.of("11")), new Rule("11", Condition.ALL, Set.of("10"))), 0)).code());
    }

    @Test
    void globalLimitUsesUniqueConfiguredRolesAndStillAllowsRemoval() {
        Panel a = panel("a", Mode.TOGGLE, 0, 3, "10", "11");
        Panel b = panel("b", Mode.TOGGLE, 0, 3, "10", "12");
        Settings cap = new Settings(0, 1, 90, false, List.of(), List.of(), 0);
        assertEquals("global_limit", assertThrows(Rejected.class, () ->
                engine.choose(b, List.of(a, b), cap, Set.of("10", "99"), Set.of("12"), true)).code());
        assertEquals(Set.of("10"), engine.choose(a, List.of(a, b), cap, Set.of("10", "11"), Set.of("10"), true).remove());
    }

    static Panel panel(String id, Mode mode, int min, int max, String... roles) {
        return new Panel(id, 1, id, "", "", "#5865f2", "", "", "", "", Layout.BUTTONS, mode,
                true, min, max, "", "", java.util.Arrays.stream(roles)
                .map(role -> new Item(role, "", Style.PRIMARY, "", true, 0)).toList());
    }
}

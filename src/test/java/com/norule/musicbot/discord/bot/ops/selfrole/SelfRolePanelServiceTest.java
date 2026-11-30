package com.norule.musicbot.discord.bot.ops.selfrole;

import com.norule.musicbot.discord.bot.gateway.component.ComponentIds;
import com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class SelfRolePanelServiceTest {
    private final SelfRolePanelService renderer = new SelfRolePanelService();
    private final List<Item> items = IntStream.rangeClosed(1, 25)
            .mapToObj(i -> new Item(Integer.toString(i), "Role " + i, Style.PRIMARY, "", true, 0))
            .toList();

    @Test
    void legacyMessageFitsTwentyFiveButtonsInFiveRows() {
        Panel panel = panel(Layout.BUTTONS, Mode.TOGGLE, 0, 25);
        try (var data = renderer.render(null, panel, Function.identity())) {
            assertEquals(5, data.getComponents().size());
            assertTrue(data.getComponents().stream().map(ActionRow.class::cast)
                    .allMatch(row -> row.getComponents().size() == 5));
        }
    }

    @Test
    void multipleSelectAllowsClearingAndBindsAllComponentsToTheRevision() {
        Panel panel = panel(Layout.SELECT, Mode.MULTIPLE, 0, 3);
        try (var data = renderer.render(null, panel, Function.identity())) {
            ActionRow first = (ActionRow) data.getComponents().get(0);
            var menu = (StringSelectMenu) first.getComponents().getFirst();
            assertEquals(ComponentIds.SELF_ROLE_SELECT_PREFIX + "games:2", menu.getCustomId());
            assertEquals(0, menu.getMinValues());
            assertEquals(3, menu.getMaxValues());
            assertEquals(25, menu.getOptions().size());
            ActionRow next = (ActionRow) data.getComponents().get(1);
            var clear = (Button) next.getComponents().getFirst();
            assertEquals(ComponentIds.SELF_ROLE_CLEAR_PREFIX + "games:2", clear.getCustomId());
        }
    }

    @Test
    void minimumSelectionKeepsClearActionOutAndDisabledPanelHasNoControls() {
        Panel panel = panel(Layout.SELECT, Mode.SINGLE, 1, 1);
        try (var data = renderer.render(null, panel, Function.identity())) {
            assertEquals(1, data.getComponents().size());
        }
        try (var data = renderer.render(null, panel.configured(panel.id(), panel.name(), false, items), Function.identity())) {
            assertTrue(data.getComponents().isEmpty());
        }
    }

    private Panel panel(Layout layout, Mode mode, int min, int max) {
        return new Panel("games", 2, "Games", "", "", "#5865f2", "", "", "", "", layout,
                mode, true, min, max, "26", "27", items);
    }
}

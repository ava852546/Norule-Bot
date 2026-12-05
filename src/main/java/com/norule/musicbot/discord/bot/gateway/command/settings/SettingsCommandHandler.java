package com.norule.musicbot.discord.bot.gateway.command.settings;

import com.norule.musicbot.discord.bot.app.MusicCommandService;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.EntitySelectInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;

import java.time.Instant;
import java.util.function.Supplier;

public final class SettingsCommandHandler {
    private final SettingsPanel panel;

    public SettingsCommandHandler(MusicCommandService owner) {
        this.panel = new SettingsPanel(owner);
    }

    public void cleanupExpiredRequests(Instant now) {
        panel.cleanupExpiredRequests(now);
    }

    public void initializeDashboard(Supplier<String> dashboardBase) {
        panel.initializeDashboard(dashboardBase);
    }

    public void handleSettings(SlashCommandInteractionEvent event, String lang) {
        panel.open(event, lang);
    }

    public boolean handleStringSelectInteraction(StringSelectInteractionEvent event, String lang) {
        return panel.component(event, lang);
    }

    public boolean handleModalInteraction(ModalInteractionEvent event, String lang) {
        return panel.modal(event, lang);
    }

    public boolean handleButtonInteraction(ButtonInteractionEvent event, String lang) {
        return panel.component(event, lang);
    }

    public boolean handleEntitySelectInteraction(EntitySelectInteractionEvent event, String lang) {
        return panel.component(event, lang);
    }
}

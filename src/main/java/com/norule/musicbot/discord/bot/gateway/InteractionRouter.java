package com.norule.musicbot.discord.bot.gateway;

import com.norule.musicbot.discord.bot.app.MusicCommandService;
import com.norule.musicbot.discord.bot.flow.SlashPolicyGate;
import com.norule.musicbot.discord.bot.ops.AutoCompleteOps;
import com.norule.musicbot.discord.bot.ops.ButtonOps;
import com.norule.musicbot.discord.bot.ops.ModalOps;
import com.norule.musicbot.discord.bot.ops.SelectOps;
import com.norule.musicbot.discord.bot.ops.SlashOps;
import com.norule.musicbot.discord.bot.ops.wordchain.WordChainOps;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.EntitySelectInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;

public final class InteractionRouter {
    private final SlashOps slashOps;
    private final AutoCompleteOps autoCompleteOps;
    private final ButtonOps buttonOps;
    private final ModalOps modalOps;
    private final SelectOps selectOps;

    public InteractionRouter(MusicCommandService owner, WordChainOps wordChainOps) {
        this.slashOps = new SlashOps(owner, wordChainOps, new SlashPolicyGate(owner)::rejection);
        this.autoCompleteOps = new AutoCompleteOps(owner);
        this.buttonOps = new ButtonOps(owner, wordChainOps);
        this.modalOps = new ModalOps(owner);
        this.selectOps = new SelectOps(owner);
    }

    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        InteractionTiming.routed();
        slashOps.handle(event);
    }

    public void onCommandAutoCompleteInteraction(CommandAutoCompleteInteractionEvent event) {
        InteractionTiming.routed();
        autoCompleteOps.handle(event);
    }

    public void onStringSelectInteraction(StringSelectInteractionEvent event) {
        InteractionTiming.routed();
        selectOps.handleString(event);
    }

    public void onModalInteraction(ModalInteractionEvent event) {
        InteractionTiming.routed();
        modalOps.handle(event);
    }

    public void onButtonInteraction(ButtonInteractionEvent event) {
        InteractionTiming.routed();
        buttonOps.handle(event);
    }

    public void onEntitySelectInteraction(EntitySelectInteractionEvent event) {
        InteractionTiming.routed();
        selectOps.handleEntity(event);
    }
}


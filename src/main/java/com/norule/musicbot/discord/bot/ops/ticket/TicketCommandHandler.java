package com.norule.musicbot.discord.bot.ops.ticket;

import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;

public final class TicketCommandHandler {
    private final TicketService ticketService;

    public TicketCommandHandler(TicketService ticketService) {
        this.ticketService = ticketService;
    }

    public void handle(SlashCommandInteractionEvent event, String commandName, String lang) {
        ticketService.onSlashCommandInteraction(event, commandName, lang);
    }
}

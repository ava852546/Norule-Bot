package com.norule.musicbot.discord.bot.flow;

import com.norule.musicbot.discord.bot.app.MusicCommandService;
import com.norule.musicbot.discord.bot.gateway.command.routing.DiscordCommandRouteMapper;
import com.norule.musicbot.discord.gateway.FlowContext;
import com.norule.musicbot.discord.gateway.FlowStep;
import com.norule.musicbot.discord.gateway.Intent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;

import java.util.Map;

public final class SlashPolicyGate implements FlowStep<SlashCommandInteractionEvent> {
    private final MusicCommandService owner;
    private final DiscordCommandRouteMapper routeMapper = new DiscordCommandRouteMapper();

    public SlashPolicyGate(MusicCommandService owner) {
        this.owner = owner;
    }

    @Override
    public boolean apply(SlashCommandInteractionEvent event, FlowContext context) {
        String lang = context.get("lang", String.class);
        Intent intent = context.get("intent", Intent.class);
        String commandName = intent == null ? event.getName() : intent.key();

        String rejection = rejection(event, lang, commandName);
        if (rejection == null) return true;
        event.reply(rejection).setEphemeral(true).queue();
        return false;
    }

    public String rejection(SlashCommandInteractionEvent event, String lang) {
        return rejection(event, lang, event.getName());
    }

    private String rejection(SlashCommandInteractionEvent event, String lang, String commandName) {
        if (!owner.isBotReadyForSlashCommands()) {
            return owner.i18nService().t(lang, "general.bot_starting_up");
        }

        long remaining = owner.acquireCooldown(event.getUser().getIdLong());
        if (remaining > 0) {
            return owner.i18nService().t(lang, "general.command_cooldown",
                    Map.of("seconds", String.valueOf(owner.toCooldownSeconds(remaining))));
        }

        if (routeMapper.isSlashMusicCommand(commandName)
                && !owner.isMusicCommandChannelAllowed(event.getGuild(), event.getChannel().getIdLong())) {
            return owner.i18nService().t(lang, "music.command_channel_restricted");
        }
        return null;
    }
}


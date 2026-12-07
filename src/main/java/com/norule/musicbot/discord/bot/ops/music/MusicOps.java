package com.norule.musicbot.discord.bot.ops.music;

import com.norule.musicbot.discord.bot.app.MusicCommandService;
import com.norule.musicbot.discord.bot.gateway.DeferredInteractionResponse;
import com.norule.musicbot.discord.bot.gateway.command.CommandNames;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;

public final class MusicOps {
    private final MusicCommandService owner;

    public MusicOps(MusicCommandService owner) {
        this.owner = owner;
    }

    public boolean handleSlash(String commandName, SlashCommandInteractionEvent event, String lang) {
        return switch (commandName) {
            case "volume" -> {
                owner.playbackCommandHandler().handleVolumeSlash(event, lang);
                yield true;
            }
            case "speed" -> {
                owner.playbackCommandHandler().handleSpeedSlash(event, lang);
                yield true;
            }
            case "join" -> {
                owner.playbackCommandHandler().handleJoinSlash(event);
                yield true;
            }
            case "skip" -> {
                owner.playbackCommandHandler().handleSkipSlash(event);
                yield true;
            }
            case "stop" -> {
                owner.playbackCommandHandler().handleStopSlash(event);
                yield true;
            }
            case "leave" -> {
                owner.playbackCommandHandler().handleLeaveSlash(event);
                yield true;
            }
            case "repeat" -> {
                owner.playbackCommandHandler().handleRepeatSlash(event, lang);
                yield true;
            }
            case "music" -> {
                owner.musicStatsCommandHandler().handleMusicSlash(event, lang);
                yield true;
            }
            case "history" -> {
                owner.historyCommandHandler().handleHistorySlash(event, lang);
                yield true;
            }
            case "playlist" -> {
                owner.playlistCommandHandler().handlePlaylistSlash(event, lang);
                yield true;
            }
            default -> false;
        };
    }

    public void handleDeferredSlash(String name, SlashCommandInteractionEvent event, String lang,
                                    DeferredInteractionResponse response) {
        switch (name) {
            case CommandNames.CMD_PLAY -> owner.playbackCommandHandler().handlePlaySlash(event, lang, response);
            case CommandNames.CMD_MUSIC_PANEL -> owner.musicPanelController().handlePanelSlashCommand(event, lang, response);
            default -> throw new IllegalArgumentException("Unexpected deferred music command");
        }
    }
}


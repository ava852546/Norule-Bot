package com.norule.musicbot.discord.bot.gateway.command.leveling;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.utils.FileUpload;
import net.dv8tion.jda.api.utils.messages.MessageEditBuilder;
import net.dv8tion.jda.api.utils.messages.MessageEditData;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

record RankCardView(RankCardRenderer.Card card, String avatarUrl, String guildName) {
    private static final String IMAGE_NAME = "rank.png";

    MessageEditData imageReply(byte[] png) {
        String alt = card.displayName() + " (" + card.username() + ")\n"
                + Stream.concat(card.stats().stream(), card.sources().stream())
                        .map(metric -> metric.label() + " · " + metric.value())
                        .collect(Collectors.joining("\n"))
                + "\n" + progressText();
        var embed = summary().setImage("attachment://" + IMAGE_NAME).build();
        return reply().setEmbeds(embed).setAttachments(FileUpload.fromData(png, IMAGE_NAME).setDescription(alt)).build();
    }

    MessageEditData fallbackReply() {
        var embed = summary();
        if (!avatarUrl.isBlank()) embed.setThumbnail(avatarUrl);
        return reply().setEmbeds(embed.build()).setAttachments(List.of()).build();
    }

    private EmbedBuilder summary() {
        String sources = card.sources().stream()
                .map(metric -> "**" + metric.label() + "** " + metric.value())
                .collect(Collectors.joining("  ·  "));
        var embed = new EmbedBuilder().setColor(0x2B9D8F).setTitle(card.displayName())
                .setDescription(card.username() + "\n" + progressText() + "\n" + sources)
                .setFooter(guildName);
        card.stats().forEach(metric -> embed.addField(metric.label(), metric.value(), true));
        return embed;
    }

    private String progressText() {
        var progress = card.progress();
        String line = progress.label() + " · " + progress.percentText();
        return progress.remaining().isEmpty() ? line : line + "\n" + progress.remaining();
    }

    private static MessageEditBuilder reply() {
        return new MessageEditBuilder().setContent("").setAllowedMentions(List.of());
    }
}

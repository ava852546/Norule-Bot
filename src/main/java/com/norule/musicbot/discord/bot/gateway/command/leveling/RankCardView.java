package com.norule.musicbot.discord.bot.gateway.command.leveling;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.utils.FileUpload;
import net.dv8tion.jda.api.utils.messages.MessageEditBuilder;
import net.dv8tion.jda.api.utils.messages.MessageEditData;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

record RankCardView(RankCardRenderer.Card card, String avatarUrl) {
    MessageEditData imageReply(byte[] png) {
        String summary = card.displayName() + " (" + card.username() + ")\n"
                + Stream.concat(card.stats().stream(), card.sources().stream())
                        .map(metric -> metric.label() + " · " + metric.value())
                        .collect(Collectors.joining("\n"))
                + "\n" + progressText() + "\n" + RankCardRenderer.BRAND;
        return reply().setEmbeds(List.of()).setAttachments(FileUpload.fromData(png, "rank.png").setDescription(summary)).build();
    }

    MessageEditData fallbackReply() {
        var embed = new EmbedBuilder().setColor(0x2B9D8F).setTitle(card.displayName())
                .setDescription(card.username() + "\n" + progressText()).setFooter(RankCardRenderer.BRAND);
        if (!avatarUrl.isBlank()) embed.setThumbnail(avatarUrl);
        Stream.concat(card.stats().stream(), card.sources().stream())
                .forEach(metric -> embed.addField(metric.label(), metric.value(), true));
        return reply().setEmbeds(embed.build()).setAttachments(List.of()).build();
    }

    private String progressText() {
        var progress = card.progress();
        String line = progress.label() + " · " + progress.percent();
        return progress.remaining().isEmpty() ? line : line + "\n" + progress.remaining();
    }

    private static MessageEditBuilder reply() {
        return new MessageEditBuilder().setContent("").setAllowedMentions(List.of());
    }
}

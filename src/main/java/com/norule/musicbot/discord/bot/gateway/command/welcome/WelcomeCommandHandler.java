package com.norule.musicbot.discord.bot.gateway.command.welcome;


import com.norule.musicbot.config.GuildSettingsService;
import com.norule.musicbot.discord.bot.gateway.DeferredInteractionResponse;
import com.norule.musicbot.discord.bot.gateway.command.settings.view.BoolTextHelper;
import com.norule.musicbot.domain.discord.DiscordEmbedSanitizer;
import com.norule.musicbot.i18n.I18nService;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.modals.Modal;

import java.awt.Color;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class WelcomeCommandHandler {
    private static final String WELCOME_MODAL_ID = "welcome-modal";

    private final GuildSettingsService settingsService;
    private final Supplier<I18nService> i18n;
    private final BoolTextHelper boolTextHelper;
    private final WelcomeTextPreviewer textPreviewer;
    private final ScheduledExecutorService scheduler;
    private final Executor worker;

    public WelcomeCommandHandler(GuildSettingsService settingsService, Supplier<I18nService> i18n,
                                 BoolTextHelper boolTextHelper, WelcomeTextPreviewer textPreviewer,
                                 ScheduledExecutorService scheduler, Executor worker) {
        this.settingsService = settingsService;
        this.i18n = i18n;
        this.boolTextHelper = boolTextHelper;
        this.textPreviewer = textPreviewer;
        this.scheduler = scheduler;
        this.worker = worker;
    }
    public void handleWelcomeSlash(SlashCommandInteractionEvent event, String lang) {
        if (event.getMember() == null || !event.getMember().hasPermission(Permission.MANAGE_SERVER)) {
            event.reply(i18n.get().t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())))
                    .setEphemeral(true)
                    .queue();
            return;
        }
        String action = event.getOption("action") == null ? null : event.getOption("action").getAsString();
        if (action != null && !action.isBlank()) {
            switch (action) {
                case "enable" -> defer(event, "welcome.enable", lang, response -> {
                    var updated = settingsService.updateSettings(event.getGuild().getIdLong(), s -> s.withWelcome(
                            s.getWelcome().withEnabled(!s.getWelcome().isEnabled())));
                    response.text(i18n.get().t(lang, "welcome.result_set_enabled",
                            Map.of("status", boolTextHelper.boolText(lang, updated.getWelcome().isEnabled()))));
                });
                case "status" -> defer(event, "welcome.status", lang, response -> {
                    var current = settingsService.getWelcome(event.getGuild().getIdLong());
                    String channelText = current.getChannelId() == null
                            ? i18n.get().t(lang, "settings.info_channels_none")
                            : "<#" + current.getChannelId() + ">";
                    String titleText = (current.getTitle() == null || current.getTitle().isBlank())
                            ? i18n.get().t(lang, "welcome.default_title")
                            : safe(current.getTitle(), 80);
                    response.text(i18n.get().t(lang, "welcome.result_status", Map.of(
                                    "status", boolTextHelper.boolText(lang, current.isEnabled()),
                                    "channel", channelText,
                                    "title", titleText
                            )));
                });
                default -> event.reply(i18n.get().t(lang, "general.unknown_command")).setEphemeral(true).queue();
            }
            return;
        }
        var channelOption = event.getOption("channel");
        if (channelOption != null) {
            if (channelOption.getAsChannel().getType() != ChannelType.TEXT) {
                event.reply(i18n.get().t(lang, "settings.validation_expected_text_channel")).setEphemeral(true).queue();
                return;
            }
            TextChannel textChannel = channelOption.getAsChannel().asTextChannel();
            String missing = formatMissingPermissions(event.getGuild().getSelfMember(), textChannel,
                    Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS);
            if (!"-".equals(missing)) {
                event.reply(i18n.get().t(lang, "general.missing_permissions", Map.of("permissions", missing)))
                        .setEphemeral(true)
                        .queue();
                return;
            }
            defer(event, "welcome.channel", lang, response -> {
                settingsService.updateSettings(event.getGuild().getIdLong(), s -> s.withWelcome(
                        s.getWelcome().withChannelId(textChannel.getIdLong()).withEnabled(true)));
                response.text(i18n.get().t(lang, "welcome.channel_saved", Map.of("channel", textChannel.getAsMention())));
            });
            return;
        }
        var welcome = settingsService.getWelcome(event.getGuild().getIdLong());
        event.replyModal(buildWelcomeModal(welcome.getTitle(), welcome.getMessage(), lang)).queue();
    }
    public void handleWelcomeModal(ModalInteractionEvent event, String lang) {
        if (event.getMember() == null || !event.getMember().hasPermission(Permission.MANAGE_SERVER)) {
            event.reply(i18n.get().t(lang, "general.missing_permissions", Map.of("permissions", Permission.MANAGE_SERVER.getName())))
                    .setEphemeral(true)
                    .queue();
            return;
        }
        String title = event.getValue("title") == null ? "" : event.getValue("title").getAsString().trim();
        String message = event.getValue("message") == null ? "" : event.getValue("message").getAsString().trim();
        if (message.isBlank()) {
            event.reply(i18n.get().t(lang, "welcome.modal_message_required")).setEphemeral(true).queue();
            return;
        }
        defer(event, "welcome.submit", lang, response -> saveWelcome(event, lang, title, message, response));
    }

    private void defer(net.dv8tion.jda.api.interactions.callbacks.IReplyCallback event, String command, String lang,
                       Consumer<DeferredInteractionResponse> work) {
        DeferredInteractionResponse.reply(event, true, command, scheduler, i18n.get().t(lang, "general.interaction_failed"),
                response -> response.dispatch(worker, () -> work.accept(response)));
    }

    private void saveWelcome(ModalInteractionEvent event, String lang, String title, String message,
                             DeferredInteractionResponse response) {
        settingsService.updateSettings(event.getGuild().getIdLong(), s -> s.withWelcome(
                s.getWelcome()
                        .withEnabled(true)
                        .withTitle(title)
                        .withMessage(message)
        ));

        String previewTitle = title.isBlank()
                ? i18n.get().t(lang, "welcome.default_title")
                : textPreviewer.previewText(title, event.getGuild(), event.getUser());
        String previewBody = textPreviewer.previewText(message, event.getGuild(), event.getUser());
        EmbedBuilder preview = new EmbedBuilder()
                .setColor(new Color(0x2ECC71))
                .setTitle(DiscordEmbedSanitizer.sanitizeTitle(previewTitle))
                .setDescription(DiscordEmbedSanitizer.sanitizeDescription(previewBody))
                .addField(
                        DiscordEmbedSanitizer.sanitizeFieldName(i18n.get().t(lang, "welcome.saved_title")),
                        DiscordEmbedSanitizer.sanitizeFieldValue(i18n.get().t(lang, "welcome.saved_desc")),
                        false
                )
                .setThumbnail(event.getUser().getEffectiveAvatarUrl());
        response.complete(hook -> hook.editOriginalEmbeds(preview.build()));
    }

    private Modal buildWelcomeModal(String currentTitle, String currentMessage, String lang) {
        String defaultTitle = currentTitle;
        if (defaultTitle == null || defaultTitle.isBlank()) {
            defaultTitle = i18n.get().t(lang, "welcome.default_title");
        }
        TextInput.Builder titleInput = TextInput.create("title", TextInputStyle.SHORT)
                .setPlaceholder(i18n.get().t(lang, "welcome.modal_title_placeholder"))
                .setRequired(false)
                .setMaxLength(100);
        if (!defaultTitle.isBlank()) {
            titleInput.setValue(defaultTitle.length() > 100 ? defaultTitle.substring(0, 100) : defaultTitle);
        }

        String defaultBody = currentMessage;
        TextInput.Builder bodyInput = TextInput.create("message", TextInputStyle.PARAGRAPH)
                .setPlaceholder(i18n.get().t(lang, "welcome.modal_message_placeholder"))
                .setRequired(true)
                .setMaxLength(1000);
        if (defaultBody != null && !defaultBody.isBlank()) {
            bodyInput.setValue(defaultBody.length() > 1000 ? defaultBody.substring(0, 1000) : defaultBody);
        }

        return Modal.create(WELCOME_MODAL_ID, i18n.get().t(lang, "welcome.modal_form_title"))
                .addComponents(
                        Label.of(i18n.get().t(lang, "welcome.modal_title_label"), titleInput.build()),
                        Label.of(i18n.get().t(lang, "welcome.modal_message_label"), bodyInput.build())
                )
                .build();
    }

    private String formatMissingPermissions(Member member, GuildChannel channel, Permission... permissions) {
        EnumSet<Permission> missing = EnumSet.noneOf(Permission.class);
        for (Permission permission : permissions) {
            if (!member.hasPermission(channel, permission)) {
                missing.add(permission);
            }
        }
        if (missing.isEmpty()) {
            return "-";
        }
        List<String> names = new ArrayList<>();
        for (Permission permission : missing) {
            names.add(permission.getName());
        }
        return String.join(", ", names);
    }

    private String safe(String s, int max) {
        if (s == null || s.isBlank()) {
            return "-";
        }
        return DiscordEmbedSanitizer.truncate(s, max);
    }
}





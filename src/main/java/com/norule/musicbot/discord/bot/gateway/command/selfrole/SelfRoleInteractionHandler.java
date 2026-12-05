package com.norule.musicbot.discord.bot.gateway.command.selfrole;

import com.norule.musicbot.discord.bot.service.roles.RoleAssignmentFailure;

import com.norule.musicbot.discord.bot.gateway.DeferredInteractionResponse;
import com.norule.musicbot.discord.bot.gateway.component.ComponentIds;
import com.norule.musicbot.discord.bot.ops.selfrole.SelfRoleOps;
import com.norule.musicbot.domain.selfrole.SelfRoleConfig.Rejected;
import net.dv8tion.jda.api.events.interaction.component.GenericComponentInteractionCreateEvent;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static com.norule.musicbot.domain.selfrole.SelfRoleConfig.*;

final class SelfRoleInteractionHandler {
    private final Supplier<SelfRoleOps> ops;
    private final BiFunction<String, String, String> text;
    private final BiFunction<String, RoleAssignmentFailure, String> roleError;
    private final ScheduledExecutorService scheduler;

    SelfRoleInteractionHandler(Supplier<SelfRoleOps> ops, BiFunction<String, String, String> text,
                               BiFunction<String, RoleAssignmentFailure, String> roleError, ScheduledExecutorService scheduler) {
        this.ops = ops;
        this.text = text;
        this.roleError = roleError;
        this.scheduler = scheduler;
    }

    void answer(IReplyCallback event, String lang, Supplier<String> task) {
        DeferredInteractionResponse.reply(event, true, "role", scheduler, text.apply(lang, "failed"), response -> {
            try {
                operations().submit(() -> response.run(() -> {
                    try {
                        response.text(task.get());
                    } catch (RoleAssignmentFailure failure) {
                        response.text(roleError.apply(lang, failure));
                    } catch (Rejected failure) {
                        response.text(text.apply(lang, failure.code()));
                    }
                }));
            } catch (Rejected failure) {
                response.text(text.apply(lang, failure.code()));
            }
        });
    }

    void apply(GenericComponentInteractionCreateEvent event, List<String> values, String prefix, String lang) {
        boolean button = ComponentIds.SELF_ROLE_BUTTON_PREFIX.equals(prefix);
        answer(event, lang, () -> {
            String[] binding = event.getComponentId().substring(prefix.length()).split(":", -1);
            var message = event.getMessage();
            require(binding.length == (button ? 3 : 2) && binding[1].matches("[1-9][0-9]{0,9}")
                    && message != null && message.getAuthor().getIdLong() == event.getJDA().getSelfUser().getIdLong()
                    && message.getComponentTree().find(net.dv8tion.jda.api.components.ActionComponent.class,
                            component -> event.getComponentId().equals(component.getCustomId())).isPresent(), "stale");
            Set<String> selected = button ? Set.of(binding[2]) : new HashSet<>(values);
            require(selected.size() <= MAX_ITEMS && (button || selected.size() == values.size()), "stale");
            selected.forEach(value -> snowflake(value));
            int version;
            try {
                version = Integer.parseInt(binding[1]);
            } catch (NumberFormatException failure) {
                throw new Rejected("stale");
            }
            String id = panelId(binding[0]);
            var current = operations();
            try {
                return text.apply(lang, current.apply(event.getGuild(), event.getUser().getId(),
                        event.getId(), event.getChannelId(), event.getMessageId(), id, version, button, selected));
            } catch (Rejected failure) {
                if ("panel_expired".equals(failure.code())) {
                    current.cleanupExpiredMessage(event.getGuild(), message, id, event.getUser().getId());
                }
                throw failure;
            }
        });
    }

    SelfRoleOps operations() {
        SelfRoleOps current = ops.get();
        require(current != null, "unavailable");
        return current;
    }
}

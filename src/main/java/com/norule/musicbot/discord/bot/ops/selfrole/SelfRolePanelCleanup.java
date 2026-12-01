package com.norule.musicbot.discord.bot.ops.selfrole;

import com.norule.musicbot.domain.selfrole.SelfRoleConfig.Panel;
import com.norule.musicbot.domain.selfrole.SelfRoleConfig.Rejected;
import com.norule.musicbot.service.selfrole.SelfRoleRepository.PanelLifecycle;
import com.norule.musicbot.service.selfrole.SelfRoleRepository.PanelMessage;
import com.norule.musicbot.service.selfrole.SelfRoleService;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.PermissionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

final class SelfRolePanelCleanup {
    private static final Logger LOGGER = LoggerFactory.getLogger(SelfRolePanelCleanup.class);
    private static final int MAX_ATTEMPTS = 3;
    private final SelfRoleService service;
    private final SelfRolePanelService messages;

    SelfRolePanelCleanup(SelfRoleService service, SelfRolePanelService messages) {
        this.service = service;
        this.messages = messages;
    }

    static PanelMessage binding(Panel panel, String actor) {
        return new PanelMessage(panel.channelId(), panel.messageId(), actor, 0, 0, "");
    }

    boolean request(String guild, Panel panel, PanelLifecycle state, String actor) {
        List<PanelMessage> jobs = state.cleanup();
        if (!state.deleting()) {
            var primary = binding(panel, actor);
            log("DELETE_REQUESTED", guild, panel.id(), primary, "requested");
            if (!panel.messageId().isEmpty()) jobs = Stream.concat(jobs.stream(), Stream.of(primary)).toList();
            if (jobs.isEmpty()) {
                finish(guild, panel.id(), primary);
                return true;
            }
            service.saveLifecycle(guild, panel.id(), new PanelLifecycle(state.messageLost(), actor,
                    jobs.stream().map(job -> job.retryNow(actor)).toList()));
        } else {
            retry(guild, panel.id(), state, actor);
        }
        return false;
    }

    void retry(String guild, String id, PanelLifecycle state, String actor) {
        var jobs = state.cleanup().stream().map(job -> {
            if (job.nextAttempt() != Long.MAX_VALUE) return job;
            log("DELETE_RETRY", guild, id, job.retryNow(actor), "requested");
            return job.retryNow(actor);
        }).toList();
        if (!jobs.equals(state.cleanup())) {
            service.saveLifecycle(guild, id, new PanelLifecycle(state.messageLost(),
                    state.deleting() ? actor : "", jobs));
        }
    }

    record Result(String reason, boolean success, boolean retryable) {}

    Result remove(Guild guild, PanelMessage job) {
        try {
            return new Result(messages.delete(guild, job.channelId(), job.messageId()), true, false);
        } catch (RuntimeException failure) {
            return classify(failure);
        }
    }

    static Result classify(RuntimeException failure) {
        if (failure instanceof ErrorResponseException discord) {
            return switch (discord.getErrorResponse()) {
                case MISSING_ACCESS -> new Result("delete_missing_access", false, false);
                case MISSING_PERMISSIONS -> new Result("delete_missing_permissions", false, false);
                default -> {
                    var response = discord.getResponse();
                    if (response != null && response.isRateLimit()) yield new Result("delete_rate_limited", false, true);
                    yield new Result("delete_unavailable", false, response == null || response.code < 0
                            || response.code >= 500 || response.code == 408);
                }
            };
        }
        if (failure instanceof PermissionException) return new Result("delete_missing_permissions", false, false);
        if (failure instanceof Rejected rejected) return new Result(rejected.code(), false, false);
        return new Result("delete_unavailable", false, true);
    }

    void record(String guild, String id, PanelLifecycle state, PanelMessage job, Result result) {
        if (!state.cleanup().contains(job)) return;
        if (result.success()) {
            log("MESSAGE_DELETED", guild, id, job, result.reason());
            log("BINDING_INVALIDATED", guild, id, job, result.reason());
            var remaining = state.cleanup().stream().filter(item -> !item.equals(job)).toList();
            if (state.deleting() && remaining.isEmpty()) {
                finish(guild, id, job);
            } else {
                service.saveLifecycle(guild, id, new PanelLifecycle(state.messageLost(), state.deleteActor(), remaining));
            }
            return;
        }
        int attempts = job.attempts() + 1;
        boolean retry = result.retryable() && attempts < MAX_ATTEMPTS;
        long next = retry ? System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(15L * attempts) : Long.MAX_VALUE;
        var update = new PanelMessage(job.channelId(), job.messageId(), job.actorId(), attempts, next, result.reason());
        var jobs = state.cleanup().stream().map(item -> item.equals(job) ? update : item).toList();
        service.saveLifecycle(guild, id, new PanelLifecycle(state.messageLost(), state.deleteActor(), jobs));
        log(retry ? "DELETE_RETRY" : "DELETE_FAILED", guild, id, job, result.reason());
    }

    private void finish(String guild, String id, PanelMessage job) {
        service.delete(guild, id);
        log("DELETE_COMPLETED", guild, id, job, "confirmed");
    }

    static void log(String event, String guild, String id, PanelMessage job, String reason) {
        LOGGER.info("SELF_ROLE_PANEL_{} guildId={} panelId={} channelId={} messageId={} actorId={} reason={}",
                event, guild, id, job.channelId(), job.messageId(), job.actorId(), reason);
    }
}

package com.norule.musicbot.discord.bot.gateway;

import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.interactions.Interaction;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.InteractionType;
import net.dv8tion.jda.api.interactions.commands.CommandInteraction;
import net.dv8tion.jda.api.interactions.components.ComponentInteraction;
import net.dv8tion.jda.api.interactions.modals.ModalInteraction;
import net.dv8tion.jda.api.interactions.callbacks.IMessageEditCallback;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;
import net.dv8tion.jda.api.requests.RestAction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Gateway response lifecycle: one ACK, one terminal response, no application REST retries. */
public final class DeferredInteractionResponse {
    private static final Logger LOGGER = LoggerFactory.getLogger(DeferredInteractionResponse.class);
    private static final long ACK_WINDOW_MS = 3_000;
    private static final com.norule.musicbot.domain.monitoring.LatencyHistogram ACK_LATENCY = new com.norule.musicbot.domain.monitoring.LatencyHistogram();

    public static com.norule.musicbot.domain.monitoring.LatencyHistogram.Sample ackLatency() { return ACK_LATENCY.sample(); }
    private static final Map<Long, Long> CLAIMED = new HashMap<>();
    private final InteractionHook hook;
    private final String command;
    private final String guildId;
    private final long correlationId;
    private final InteractionType interactionType;
    private final Clock clock;
    private final long startedAt;
    private volatile Function<InteractionHook, RestAction<Message>> failureReply;
    private final AtomicBoolean finished = new AtomicBoolean();
    private final AtomicBoolean tokenInvalidated = new AtomicBoolean();
    private volatile ScheduledFuture<?> timeout;

    private DeferredInteractionResponse(InteractionHook hook, String command, Interaction event, Clock clock,
                                        Function<InteractionHook, RestAction<Message>> failureReply) {
        this.hook = hook;
        this.command = command;
        this.guildId = guildId(event);
        this.correlationId = event.getIdLong();
        this.interactionType = interactionType(event);
        this.clock = clock;
        this.startedAt = clock.millis();
        this.failureReply = failureReply;
    }

    public static void reply(IReplyCallback event, boolean ephemeral, String command,
                             ScheduledExecutorService scheduler, String failureText,
                             Consumer<DeferredInteractionResponse> work) {
        acknowledge(event, () -> event.deferReply(ephemeral), ephemeral ? "EPHEMERAL" : "PUBLIC",
                command, scheduler, Duration.ofSeconds(60),
                hook -> hook.editOriginal(failureText).setEmbeds(java.util.List.of()).setComponents(java.util.List.of()), work);
    }

    public static void edit(IMessageEditCallback event, String command, ScheduledExecutorService scheduler,
                            String failureText, Consumer<DeferredInteractionResponse> work) {
        acknowledge(event, event::deferEdit, "EDIT_ORIGINAL", command, scheduler, Duration.ofSeconds(60),
                hook -> hook.editOriginal(failureText).setEmbeds(java.util.List.of()).setComponents(java.util.List.of()), work);
    }

    public static void acknowledge(Interaction event, Supplier<? extends RestAction<InteractionHook>> ack,
                                    String mode, String command, ScheduledExecutorService scheduler, Duration budget,
                                    Function<InteractionHook, RestAction<Message>> failureReply,
                                    Consumer<DeferredInteractionResponse> work) {
        acknowledge(event, ack, mode, command, scheduler, budget, failureReply, work, Clock.systemUTC());
    }

    static void acknowledge(Interaction event, Supplier<? extends RestAction<InteractionHook>> ack,
                            String mode, String command, ScheduledExecutorService scheduler, Duration budget,
                            Function<InteractionHook, RestAction<Message>> failureReply,
                            Consumer<DeferredInteractionResponse> work, Clock clock) {
        acknowledgeOnly(event, ack, mode, command, hook -> {
            var response = new DeferredInteractionResponse(hook, command, event, clock, failureReply);
            response.run(() -> {
                response.timeout = scheduler.schedule(() -> response.fail(new TimeoutException()),
                        budget.toMillis(), TimeUnit.MILLISECONDS);
                work.accept(response);
            });
        }, clock);
    }

    /** Panel operations refresh through the panel coordinator, never through the interaction hook. */
    public static void acknowledgeEdit(IMessageEditCallback event, String command, Executor executor, String failureText,
                                        Consumer<InteractionHook> work) {
        acknowledgeOnly(event, event::deferEdit, "EDIT_ORIGINAL", command, hook -> {
            var response = new DeferredInteractionResponse(hook, command, event, Clock.systemUTC(),
                    feedback -> feedback.sendMessage(failureText).setEphemeral(true));
            response.dispatch(executor, () -> work.accept(hook));
        }, Clock.systemUTC());
    }

    private static void acknowledgeOnly(Interaction event, Supplier<? extends RestAction<InteractionHook>> ack,
                                         String mode, String command, Consumer<InteractionHook> work, Clock clock) {
        long createdAt = event.getTimeCreated().toInstant().toEpochMilli();
        long receivedAt = clock.millis();
        long deadline = createdAt + ACK_WINDOW_MS;
        var timing = InteractionTiming.current(event, receivedAt);
        timing.started();
        String guildId = guildId(event);
        String rejection = null;
        synchronized (CLAIMED) {
            long now = clock.millis();
            CLAIMED.values().removeIf(expiry -> expiry <= now);
            if (event.isAcknowledged() || CLAIMED.containsKey(event.getIdLong())) {
                rejection = "ACK_DUPLICATE";
            } else if (now >= deadline) {
                rejection = "ACK_TIMEOUT";
            } else if (CLAIMED.size() >= 4096) {
                rejection = "ACK_CAPACITY";
            } else {
                CLAIMED.put(event.getIdLong(), deadline);
            }
        }
        if (rejection != null) {
            timing.completed();
            String stage = switch (rejection) {
                case "ACK_TIMEOUT" -> timing.localDeadlineStage();
                case "ACK_DUPLICATE" -> "ALREADY_ACKNOWLEDGED";
                default -> "DISPATCH_CAPACITY";
            };
            logAck(event, command, guildId, mode, receivedAt, timing, rejection, stage, 0);
            return;
        }
        try {
            var action = ack.get().deadline(deadline);
            timing.completed();
            timing.submitted();
            action.queue(hook -> {
                timing.ackCompleted();
                logAck(event, command, guildId, mode, receivedAt, timing, "NONE", "NONE", 0);
                try {
                    work.accept(hook);
                } catch (RuntimeException failure) {
                    logFailure("BACKEND_FAILED", command, guildId, "PROCESSING_FAILED");
                }
            }, failure -> {
                timing.ackCompleted();
                logAck(event, command, guildId, mode, receivedAt, timing,
                        failureReason(failure, true), ackFailureStage(failure, timing), discordErrorCode(failure));
            });
        } catch (RuntimeException failure) {
            timing.release();
            logAck(event, command, guildId, mode, receivedAt, timing, failureReason(failure, true),
                    "ACK_SUBMISSION_FAILED", discordErrorCode(failure));
        }
    }

    private static void logAck(Interaction event, String command, String guildId, String mode,
                               long receivedAt, InteractionTiming timing, String reason, String stage, int code) {
        boolean success = "NONE".equals(reason);
        if (success) ACK_LATENCY.record(timing.eventAgeNowMs());
        LOGGER.atLevel(success ? org.slf4j.event.Level.DEBUG : org.slf4j.event.Level.WARN)
                .addArgument(success ? "ACK_COMPLETED" : "ACK_FAILED").addArgument(command).addArgument(command)
                .addArgument(guildId).addArgument(interactionType(event)).addArgument(receivedAt)
                .addArgument(success ? "SUCCESS" : "FAILED").addArgument(reason).addArgument(reason)
                .addArgument(mode).addArgument(event.getIdLong()).addArgument(code).addArgument(stage).addArgument(timing::fields)
                .log("[Interaction] event={} command={} commandName={} guildId={} interactionType={} interactionReceivedAt={} "
                        + "ackResult={} reason={} failureReason={} responseMode={} correlationId={} errorCode={} failureStage={}{}");
    }

    private static String guildId(Interaction event) {
        var guild = event.getGuild();
        return guild == null ? "DM" : Long.toString(guild.getIdLong());
    }

    private static InteractionType interactionType(Interaction event) {
        return switch (event) {
            case ModalInteraction ignored -> InteractionType.MODAL_SUBMIT;
            case ComponentInteraction ignored -> InteractionType.COMPONENT;
            case CommandInteraction ignored -> InteractionType.COMMAND;
            default -> InteractionType.UNKNOWN;
        };
    }

    public void dispatch(Executor executor, Runnable work) {
        run(() -> executor.execute(() -> run(work)));
    }

    /** For callbacks dispatched to a worker, where exceptions cannot reach the ACK callback. */
    public void run(Runnable work) {
        if (finished.get()) return;
        try {
            work.run();
        } catch (RuntimeException failure) {
            fail(failure);
        }
    }

    public void text(String text) {
        complete(hook -> hook.editOriginal(text).setEmbeds(java.util.List.of()).setComponents(java.util.List.of()));
    }

    public void complete(Function<InteractionHook, ? extends RestAction<Message>> edit) {
        complete(edit, ignored -> {});
    }

    public void complete(Function<InteractionHook, ? extends RestAction<Message>> edit, Consumer<Message> success) {
        finish(edit, success, "SUCCESS");
    }

    public void fail(Throwable failure) {
        if (finished.get()) return;
        logFailure("BACKEND_FAILED", command, guildId,
                failure instanceof TimeoutException ? "PROCESSING_TIMEOUT" : "PROCESSING_FAILED");
        finish(failureReply, ignored -> {}, "FAILURE");
    }

    private void finish(Function<InteractionHook, ? extends RestAction<Message>> edit,
                        Consumer<Message> success, String result) {
        if (!finished.compareAndSet(false, true)) return;
        if (timeout != null) timeout.cancel(false);
        submit(edit, success, result);
    }

    /** Existing independent panel feedback and search-menu expiry use the same token guard. */
    public void auxiliary(Function<InteractionHook, ? extends RestAction<Message>> edit) {
        submit(edit, ignored -> {}, "AUXILIARY");
    }

    /** Preserve a notice in the original response before continuing with private follow-ups. */
    public void textBeforeFollowups(String text, String failureText, Runnable continuation) {
        if (finished.get()) return;
        failureReply = hook -> hook.sendMessage(failureText).setEphemeral(true);
        submit(hook -> hook.editOriginal(text), ignored -> run(continuation), "NOTICE", failure -> {
            editFailed(failure);
            if (!tokenInvalidated.get()) run(continuation);
        });
    }

    private void submit(Function<InteractionHook, ? extends RestAction<Message>> edit,
                        Consumer<Message> success, String result) {
        submit(edit, success, result, this::editFailed);
    }

    private void submit(Function<InteractionHook, ? extends RestAction<Message>> edit,
                        Consumer<Message> success, String result, Consumer<Throwable> failure) {
        if (tokenInvalidated.get() || hook.isExpired() || clock.millis() >= hook.getExpirationTimestamp()) {
            logFailure("RESPONSE_EDIT_FAILED", command, guildId, "TOKEN_EXPIRED");
            return;
        }
        try {
            edit.apply(hook).deadline(Math.min(hook.getExpirationTimestamp(), clock.millis() + 15_000))
                    .queue(message -> {
                        LOGGER.debug("[Interaction] event=RESPONSE_EDIT_COMPLETED command={} guildId={} interactionType={} executionLatencyMs={} result={} correlationId={}",
                                command, guildId, interactionType, clock.millis() - startedAt, result, correlationId);
                        runSuccess(success, message);
                    }, failure);
        } catch (RuntimeException problem) {
            failure.accept(problem);
        }
    }

    private void editFailed(Throwable failure) {
        String reason = failureReason(failure, false);
        if ("TOKEN_EXPIRED".equals(reason)) tokenInvalidated.set(true);
        logFailure("RESPONSE_EDIT_FAILED", command, guildId, reason);
    }

    private void runSuccess(Consumer<Message> success, Message message) {
        try {
            success.accept(message);
        } catch (RuntimeException failure) {
            logFailure("RESPONSE_CALLBACK_FAILED", command, guildId, "PROCESSING_FAILED");
        }
    }

    public static String failureReason(Throwable failure, boolean ack) {
        failure = unwrap(failure);
        int code = discordErrorCode(failure);
        if (code != 0) {
            return switch (code) {
                case 10062 -> ack ? "ACK_TIMEOUT" : "TOKEN_EXPIRED";
                case 40060 -> "ACK_DUPLICATE";
                case 10015, 50027 -> "TOKEN_EXPIRED";
                default -> "DISCORD_" + code;
            };
        }
        return failure instanceof TimeoutException ? (ack ? "ACK_TIMEOUT" : "EDIT_TIMEOUT")
                : failure.getClass().getSimpleName();
    }

    public static int discordErrorCode(Throwable failure) {
        if (unwrap(failure) instanceof ErrorResponseException discord) {
            int code = discord.getErrorCode();
            return code < 0 ? discord.getErrorResponse().getCode() : code;
        }
        return 0;
    }

    public static String ackFailureStage(Throwable failure, InteractionTiming timing) {
        return switch (discordErrorCode(failure)) {
            case 10062 -> "UNKNOWN_INTERACTION";
            case 40060 -> "ALREADY_ACKNOWLEDGED";
            default -> unwrap(failure) instanceof TimeoutException
                    ? (timing.requestSent() ? "REST_TIMEOUT" : "REST_QUEUE_DELAY") : "UNKNOWN";
        };
    }

    private static Throwable unwrap(Throwable failure) {
        while ((failure instanceof java.util.concurrent.CompletionException
                || failure instanceof java.util.concurrent.ExecutionException) && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }

    private static void logFailure(String event, String command, String guildId, String reason) {
        LOGGER.warn("[Interaction] event={} command={} guildId={} reason={}", event, command, guildId, reason);
    }
}

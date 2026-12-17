package com.norule.musicbot.web.ops;

import com.norule.musicbot.config.HoneypotConfigFile;
import com.norule.musicbot.discord.bot.service.honeypot.WebHoneypotDiscord;
import com.norule.musicbot.domain.honeypot.HoneypotSettings;
import com.norule.musicbot.domain.honeypot.HoneypotSettings.Mode;
import com.norule.musicbot.domain.honeypot.IpNetwork;
import com.norule.musicbot.domain.honeypot.RequestDetection;
import com.norule.musicbot.domain.honeypot.RequestDetection.Result;
import com.norule.musicbot.domain.honeypot.RequestDetection.Rule;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository.Event;
import com.norule.musicbot.storage.sqlite.WebHoneypotRepository.Notice;
import com.norule.musicbot.web.adapter.HoneypotCloudflareClient;
import com.norule.musicbot.web.adapter.HoneypotDropFeed;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

public final class WebHoneypotOps implements AutoCloseable {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(WebHoneypotOps.class);
    private static final int MAX_SOURCE_WINDOWS = 2048;
    private static final int MAX_EVENTS_PER_MINUTE = 180;
    private final HoneypotConfigFile file;
    private final WebHoneypotRepository repository;
    private final HoneypotEnforcement enforcement;
    private final WebHoneypotDiscord discord;
    private final Supplier<String> baseUrl;
    private final ScheduledExecutorService worker;
    private final RequestDetection detection = new RequestDetection();
    private final ArrayBlockingQueue<Observation> observations = new ArrayBlockingQueue<>(256);
    private final ArrayBlockingQueue<Command> commands = new ArrayBlockingQueue<>(24);
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final LinkedHashMap<String, SourceWindow> sources = new LinkedHashMap<>(64, .75f, true);
    private volatile VerifiedProxy lastVerified;
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong detectionErrorAt = new AtomicLong();

    private volatile HoneypotSettings settings;
    private volatile String configurationError = "";
    private volatile String configuredMode = "monitor";
    private volatile boolean storageReady;
    private volatile boolean storageHealthy;
    private HoneypotSettings persistedWhitelist;
    private volatile boolean closed;
    private volatile String lastError = "";
    private volatile String discordHealth = "UNCHECKED";
    private long nextPrune;
    private long nextOwnerCheck;
    private long nextStorageCheck;
    private long nextConfigCheck;
    private String revision = "";
    private long nextEnforcement;
    private long nextNoticeAt;
    private long nextDetectionNotice;
    private long nextErrorNotice;
    private long nextIntelCheck;
    private HoneypotDropFeed drop = HoneypotDropFeed.EMPTY;
    private String lastDegradation = "";
    private long currentMinute = -1;
    private int recordedThisMinute;
    private CompletableFuture<?> inFlightNotice;
    private Notice sending;

    public record Observation(HoneypotSettings settings, InetAddress ip, boolean verified, Result result, int status,
                              long occurred, String host) { }
    public record Health(String configuredMode, String effectiveMode, String reason, String cloudflare, String cloudflareList,
                         boolean proxyVerified, String discord, boolean storage, long dropped, String lastError) { }
    public record Job(String status, String code) { }

    private record Command(String id, String actor, String operation, Map<String, Object> data) { }
    private record VerifiedProxy(String host, HoneypotSettings.Proxy proxy, long until) { }

    private static final class SourceWindow {
        final long minute;
        final Set<String> apiPaths = new HashSet<>();
        int oauthRequests;
        int samples;
        SourceWindow(long minute) { this.minute = minute; }
    }

    public WebHoneypotOps(HoneypotConfigFile file, WebHoneypotRepository repository, WebHoneypotDiscord discord,
                          Supplier<String> baseUrl) {
        this.file = file;
        this.repository = repository;
        this.enforcement = new HoneypotEnforcement(repository, new HoneypotCloudflareClient());
        this.discord = discord;
        this.baseUrl = baseUrl;
        this.worker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "NoRule-Web-Honeypot");
            thread.setDaemon(true);
            return thread;
        });
        worker.scheduleWithFixedDelay(this::tick, 0, 250, TimeUnit.MILLISECONDS);
    }

    public HoneypotSettings settings() { return settings; }
    public WebHoneypotRepository repository() { return repository; }
    public boolean owner(String user) { return discord.isOwner(user); }

    public boolean dashboardEnabled() {
        return settings == null || !configurationError.isEmpty() || settings.dashboard();
    }

    public String dashboardHost() {
        try {
            String host = URI.create(baseUrl.get()).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }

    public Result inspect(String method, String path, String query, HoneypotSettings current) {
        return detection.inspect(method, path, query, current.rules());
    }

    public void verified(HoneypotSettings observedSettings, String host) {
        if (observedSettings == settings) lastVerified = new VerifiedProxy(host, observedSettings.proxy(), now() + 900);
    }

    public void offer(Observation observation) {
        if (!closed && !observations.offer(observation)) dropped.incrementAndGet();
    }

    public void detectionFailed() {
        detectionErrorAt.set(now());
    }

    public Health health() {
        HoneypotSettings current = settings;
        long now = now();
        VerifiedProxy proxy = lastVerified;
        boolean verified = current != null && proxy != null && proxy.until() > now
                && proxy.proxy().equals(current.proxy()) && proxy.host().equals(dashboardHost());
        String discordState = current == null || !current.notification().enabled()
                || current.notification().channel().isEmpty() ? "DISABLED"
                : discord.ready(current.notification().channel()) ? discordHealth : "CHANNEL_UNAVAILABLE";
        String reason = current == null ? "STARTING" : configurationError;
        if (current != null && current.mode() == Mode.ENFORCE && reason.isEmpty()) {
            if (!storageHealthy) reason = "STORAGE_UNAVAILABLE";
            else if (detectionErrorAt.get() > now - 60) reason = "DETECTION_ERROR";
            else if (current.proxy().trusted().isEmpty() || current.proxy().edgeProof().isEmpty()
                    || !verified) reason = "PROXY_UNVERIFIED";
            else if (!cloudflareConfig(current).isEmpty()) reason = cloudflareConfig(current);
            else if (!"READY".equals(enforcement.health())) reason = enforcement.health();
        }
        if (reason.isEmpty() && current != null && current.mode() != Mode.DISABLED && !storageHealthy) {
            reason = "STORAGE_UNAVAILABLE";
        }
        Mode effective = current == null ? Mode.MONITOR : current.mode();
        if (effective == Mode.ENFORCE && !reason.isEmpty()) effective = Mode.MONITOR;
        String cloudflare = current == null ? "CLOUDFLARE_UNCHECKED" : cloudflareConfig(current);
        if ("CONFIG_INVALID".equals(configurationError)) cloudflare = "CONFIG_INVALID";
        return new Health(configuredMode, effective.name().toLowerCase(Locale.ROOT), reason,
                cloudflare.isEmpty() ? enforcement.health() : cloudflare,
                cloudflare.isEmpty() ? enforcement.listHealth() : cloudflare, verified, discordState, storageHealthy, dropped.get(), lastError);
    }

    private String cloudflareConfig(HoneypotSettings current) {
        String status = current.cloudflare().configurationStatus();
        if (!status.isEmpty()) return status;
        return current.cloudflare().hosts().contains(dashboardHost()) ? "" : "CONFIG_INVALID";
    }

    private boolean proxyReadyForWrites(HoneypotSettings current, long now) {
        return configurationError.isEmpty() && storageHealthy && detectionErrorAt.get() <= now - 60
                && !current.proxy().trusted().isEmpty() && !current.proxy().edgeProof().isEmpty() && health().proxyVerified();
    }

    public String submit(String actor, String operation, Map<String, Object> data) {
        synchronized (jobs) {
            if (closed || commands.remainingCapacity() == 0) return "";
            while (jobs.size() >= 128) {
                Iterator<Map.Entry<String, Job>> entries = jobs.entrySet().iterator();
                if (!entries.hasNext()) return "";
                if ("queued".equals(entries.next().getValue().status())) return "";
                entries.remove();
            }
            String id = UUID.randomUUID().toString();
            jobs.put(id, new Job("queued", ""));
            commands.add(new Command(id, actor, operation, data));
            return id;
        }
    }

    public Job job(String id) {
        synchronized (jobs) {
            return jobs.get(id);
        }
    }

    private void tick() {
        if (closed) return;
        long now = now();
        try {
            if (settings == null || now >= nextConfigCheck) checkConfig(now);
            if (now >= nextOwnerCheck) {
                nextOwnerCheck = now + 300;
                if (dashboardEnabled()) discord.refreshOwner();
            }
            checkStorage(now);
            Command command = commands.poll();
            if (command != null) run(command, now);
            HoneypotSettings current = settings;
            if (current == null || !storageHealthy) return;
            if (current.mode() != Mode.DISABLED || !configurationError.isEmpty()) {
                checkIntel(current, now);
                if (current.mode() == Mode.ENFORCE) {
                    String reason = health().reason();
                    if (!reason.isEmpty() && !reason.equals(lastDegradation)) report(reason, now);
                    lastDegradation = reason;
                } else if (!configurationError.isEmpty()) {
                    report(configurationError, now);
                } else if (detectionErrorAt.get() > now - 60) {
                    report("DETECTION_ERROR", now);
                }
                drain(current, now);
                notifications(current, now);
            }
            if (now >= nextEnforcement && configurationError.isEmpty() && cloudflareConfig(current).isEmpty()
                    && current.mode() != Mode.DISABLED) {
                nextEnforcement = now + 2;
                enforcement.tick(current, proxyReadyForWrites(current, now), now, false);
            }
        } catch (SQLException unavailable) {
            storageHealthy = false;
            nextStorageCheck = now + 10;
            report("STORAGE_UNAVAILABLE", now);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            detectionFailed();
            report("MODULE_ERROR", now);
        }
    }

    private void checkStorage(long now) throws IOException, SQLException {
        if (now < nextStorageCheck) return;
        nextStorageCheck = now + 10;
        if (!storageReady) {
            repository.initialize();
            storageReady = true;
        }
        if (settings != null && (now >= nextPrune || !storageHealthy)) {
            repository.prune(now, settings.eventDays(), settings.blockDays(), settings.scoring().resetSeconds());
            nextPrune = now + 120;
        }
        syncWhitelist();
        storageHealthy = true;
    }

    private void syncWhitelist() throws SQLException {
        HoneypotSettings current = settings;
        if (current != null && current != persistedWhitelist) {
            repository.syncWhitelist(current.whitelist().stream().map(IpNetwork::canonical).distinct().sorted().toList());
            persistedWhitelist = current;
        }
    }

    private void checkIntel(HoneypotSettings current, long now) {
        if (!current.spamhausDrop() || now < nextIntelCheck) return;
        nextIntelCheck = now + 300;
        try {
            drop = HoneypotDropFeed.load(file.directory(), now);
        } catch (IOException | RuntimeException invalid) {
            drop = HoneypotDropFeed.EMPTY;
            if (current.logErrors()) LOG.warn("event=WEB_HONEYPOT_INTELLIGENCE_UNAVAILABLE");
        }
    }

    private void checkConfig(long now) throws IOException, SQLException {
        nextConfigCheck = now + 5;
        try {
            if (settings != null && revision.equals(file.revision())) return;
        } catch (IOException unreadable) {
            // Reload applies the same safe downgrade as a manual reload.
        }
        Mode previous = settings == null ? null : settings.mode();
        reload();
        if (storageHealthy) syncWhitelist();
        if (previous != null && storageHealthy && configurationError.isEmpty()) modeNotice(previous, now);
    }

    private void drain(HoneypotSettings current, long now) throws SQLException {
        long minute = now / 60;
        if (currentMinute != minute) {
            currentMinute = minute;
            recordedThisMinute = 0;
        }
        for (int index = 0; index < 24; index++) {
            Observation observation = observations.poll();
            if (observation == null) return;
            if (observation.settings() != current || excluded(current, observation.ip())) continue;
            if (observation.verified() && !observation.host().equals(dashboardHost())) continue;
            if (observation.occurred() < now - 30) {
                dropped.incrementAndGet();
                continue;
            }
            Rule rule = observation.result().rule();
            String ip = observation.ip().getHostAddress();
            boolean verified = observation.verified();
            SourceWindow window = window(ip, verified, minute);
            if (rule == null) rule = frequencyRule(observation, window);
            if (rule == null) continue;
            if (recordedThisMinute >= MAX_EVENTS_PER_MINUTE || window.samples >= 16) {
                dropped.incrementAndGet();
                continue;
            }
            recordedThisMinute++;
            window.samples++;
            boolean enforce = verified && "enforce".equals(health().effectiveMode());
            boolean eligible = IpNetwork.publicAddress(observation.ip()) && (verified || current.mode() == Mode.MONITOR);
            String fingerprint = fingerprint(rule, observation.result().pathKey());
            Event event = repository.record(observation.occurred(), ip, verified, observation.result().method(), rule,
                    observation.result().sanitizedPath(rule), fingerprint,
                    current.scoring(), enforce, eligible,
                    current.spamhausDrop() && verified && drop.matches(observation.ip(), now));
            if ("candidate".equals(event.action())) enforcement.reserve(current, event, ip, "", 0, now);
            if (current.notification().enabled() && current.notification().detection() && now >= nextDetectionNotice
                    && !current.notification().channel().isEmpty()) {
                nextDetectionNotice = now + current.notification().cooldownSeconds();
                repository.notify(new Notice(0, "detected", ip, rule.id(), event.path(), event.total(), 0, 0,
                        dashboardHost()), now);
            }
        }
    }

    private SourceWindow window(String ip, boolean verified, long minute) {
        String key = ip + (verified ? "/verified" : "/direct");
        SourceWindow window = sources.get(key);
        if (window != null && window.minute == minute) return window;
        if (sources.size() >= MAX_SOURCE_WINDOWS) sources.pollFirstEntry();
        SourceWindow next = new SourceWindow(minute);
        sources.put(key, next);
        return next;
    }

    private static Rule frequencyRule(Observation observation, SourceWindow window) {
        Result result = observation.result();
        Set<Rule> enabled = observation.settings().rules();
        if (enabled.contains(Rule.API) && result.apiCandidate() && observation.status() == 404
                && window.apiPaths.size() < 80 && window.apiPaths.add(fingerprint(Rule.API, result.pathKey()))
                && window.apiPaths.size() % 12 == 0) return Rule.API;
        if (enabled.contains(Rule.OAUTH) && result.oauth() && ++window.oauthRequests <= 400
                && window.oauthRequests % 40 == 0) return Rule.OAUTH;
        return null;
    }

    private static String fingerprint(Rule rule, String path) {
        // Use one credit per low-confidence frequency rule in the scoring window.
        if (rule == Rule.OAUTH || rule == Rule.API || rule == Rule.MALFORMED) return rule.id();
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(path.getBytes(StandardCharsets.UTF_8));
            return rule.id() + "/" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    private boolean excluded(HoneypotSettings current, InetAddress ip) {
        return current.whitelist().stream().anyMatch(network -> network.contains(ip));
    }

    private void reload() throws IOException {
        try {
            String before = file.revision();
            setSettings(file.load());
            revision = "missing".equals(before) ? file.revision() : before;
        } catch (IOException | RuntimeException invalid) {
            configurationError = "CONFIG_INVALID";
            lastVerified = null;
            if (settings == null) settings = file.defaults();
            report("CONFIG_INVALID", now());
        }
    }

    private void setSettings(HoneypotSettings next) {
        HoneypotSettings previous = settings;
        settings = next;
        configuredMode = next.mode().name().toLowerCase(Locale.ROOT);
        configurationError = next.proxy().invalidEdgeProof() ? "EDGE_PROOF_INVALID" : "";
        if (previous == null || !previous.proxy().equals(next.proxy())
                || !previous.cloudflare().hosts().equals(next.cloudflare().hosts())) {
            lastVerified = null;
        }
        sources.clear();
        nextIntelCheck = 0;
        lastDegradation = "";
        enforcement.changed();
    }

    private void run(Command command, long now) throws InterruptedException {
        Job result;
        try {
            if (!owner(command.actor()) || !dashboardEnabled()) {
                result = new Job("failed", "FORBIDDEN");
            } else if (!storageHealthy) {
                result = new Job("failed", "STORAGE_UNAVAILABLE");
            } else {
                execute(command, now);
                result = new Job("done", "");
            }
        } catch (SQLException failure) {
            storageHealthy = false;
            result = new Job("failed", "STORAGE_UNAVAILABLE");
            report("STORAGE_UNAVAILABLE", now);
        } catch (IOException | IllegalArgumentException invalid) {
            result = new Job("failed", "INVALID_SETTINGS");
        } catch (IllegalStateException unavailable) {
            String code = unavailable.getMessage();
            if (code == null || !code.matches("[A-Z][A-Z0-9_]{1,48}")) code = "MODULE_ERROR";
            if (code.startsWith("CLOUDFLARE_")) report(code, now);
            result = new Job("failed", code);
        } catch (RuntimeException failure) {
            report("MODULE_ERROR", now);
            result = new Job("failed", "MODULE_ERROR");
        }
        synchronized (jobs) {
            jobs.put(command.id(), result);
        }
    }

    private void execute(Command command, long now) throws SQLException, IOException, InterruptedException {
        Map<String, Object> data = command.data();
        HoneypotSettings current = settings;
        switch (command.operation()) {
            case "reload" -> {
                repository.audit(now, command.actor(), "reload", "");
                Mode before = current.mode();
                reload();
                if (!configurationError.isEmpty()) throw new IllegalStateException(configurationError);
                syncWhitelist();
                modeNotice(before, now);
            }
            case "settings" -> {
                repository.audit(now, command.actor(), "settings", "");
                setSettings(file.update(data));
                revision = file.revision();
                syncWhitelist();
                modeNotice(current.mode(), now);
            }
            case "whitelist-add", "whitelist-remove" -> {
                String network = IpNetwork.parse(requiredText(data, "network")).canonical();
                boolean add = "whitelist-add".equals(command.operation());
                repository.audit(now, command.actor(), command.operation(), network);
                setSettings(file.whitelist(network, add));
                revision = file.revision();
                syncWhitelist();
                if (add && Boolean.TRUE.equals(data.get("removeManaged"))) {
                    IpNetwork range = IpNetwork.parse(network);
                    for (var block : repository.managed()) {
                        if (range.contains(IpNetwork.literal(block.ip()))) enforcement.requestRemoval(block.id(), now);
                    }
                }
            }
            case "block" -> {
                if (!"enforce".equals(health().effectiveMode())) throw new IllegalStateException("ENFORCE_REQUIRED");
                InetAddress ip = IpNetwork.literal(requiredText(data, "ip"));
                if (!IpNetwork.publicAddress(ip) || excluded(current, ip)) throw new IllegalArgumentException("INVALID_IP");
                if (!(data.get("durationSeconds") instanceof Integer seconds)) throw new IllegalArgumentException("INVALID_DURATION");
                repository.audit(now, command.actor(), "block", ip.getHostAddress());
                if (!enforcement.reserve(current, null, ip.getHostAddress(), command.actor(), seconds, now)) {
                    throw new IllegalStateException("BLOCK_CAPACITY_OR_DUPLICATE");
                }
            }
            case "unblock" -> {
                String id = requiredText(data, "id");
                if (!id.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("INVALID_BLOCK");
                repository.audit(now, command.actor(), "unblock", id);
                if (!enforcement.requestRemoval(id, now)) throw new IllegalStateException("BLOCK_NOT_FOUND");
            }
            case "sync" -> {
                String status = cloudflareConfig(current);
                if (!configurationError.isEmpty()) throw new IllegalStateException(configurationError);
                if (!status.isEmpty()) throw new IllegalStateException(status);
                repository.audit(now, command.actor(), "sync", "");
                enforcement.tick(current, false, now, true);
                if (!"READY".equals(enforcement.health())) throw new IllegalStateException(enforcement.health());
            }
            case "test-notification" -> {
                if (current.mode() == Mode.DISABLED || !current.notification().enabled()
                        || !discord.ready(current.notification().channel())) throw new IllegalStateException("CHANNEL_UNAVAILABLE");
                repository.audit(now, command.actor(), "test-notification", "");
                repository.notify(new Notice(0, "test", "", "", "", 0, 0, 0, dashboardHost()), now);
            }
            case "test-cloudflare" -> {
                String status = cloudflareConfig(current);
                if (!configurationError.isEmpty()) throw new IllegalStateException(configurationError);
                if (!status.isEmpty()) throw new IllegalStateException(status);
                repository.audit(now, command.actor(), "test-cloudflare", "");
                enforcement.probe(current, now);
            }
            default -> throw new IllegalArgumentException("INVALID_OPERATION");
        }
    }

    private static String requiredText(Map<String, Object> data, String key) {
        if (!(data.get(key) instanceof String text) || text.isBlank() || text.length() > 128) {
            throw new IllegalArgumentException("INVALID_VALUE");
        }
        return text.trim();
    }

    private void modeNotice(Mode previous, long now) throws SQLException {
        if (previous != settings.mode() && settings.mode() != Mode.DISABLED) {
            enqueueStatus("mode-changed", settings.mode().name().toLowerCase(Locale.ROOT), now);
        }
    }

    private void report(String code, long now) {
        lastError = code;
        if (settings == null || now < nextErrorNotice || (settings.mode() == Mode.DISABLED && configurationError.isEmpty())) return;
        nextErrorNotice = now + settings.notification().cooldownSeconds();
        if (settings.logErrors()) LOG.warn("event=WEB_HONEYPOT_HEALTH code={}", code);
        if (storageHealthy) {
            try {
                enqueueStatus("error", code, now);
            } catch (SQLException failure) {
                if (settings.logErrors()) LOG.warn("event=WEB_HONEYPOT_OUTBOX_UNAVAILABLE");
            }
        }
    }

    private void enqueueStatus(String kind, String detail, long now) throws SQLException {
        if (settings.notification().enabled() && settings.notification().error() && !settings.notification().channel().isEmpty()) {
            repository.notify(new Notice(0, kind, "", "", "", 0, 0, 0, detail), now);
        }
    }

    private void notifications(HoneypotSettings current, long now) throws SQLException {
        if (inFlightNotice != null) {
            if (!inFlightNotice.isDone()) return;
            boolean failed = inFlightNotice.isCompletedExceptionally() || inFlightNotice.isCancelled();
            repository.finishNotice(sending, !failed || sending.attempts() >= 2,
                    now + Math.max(current.notification().cooldownSeconds(), 15L << sending.attempts()));
            discordHealth = failed ? "ERROR" : "OK";
            if (failed && current.logErrors()) LOG.warn("event=WEB_HONEYPOT_DISCORD_SEND_FAILED");
            inFlightNotice = null;
            sending = null;
            nextNoticeAt = now + current.notification().cooldownSeconds();
        }
        if (now < nextNoticeAt || !current.notification().enabled() || current.notification().channel().isEmpty()) return;
        sending = repository.nextNotice(now);
        if (sending != null) inFlightNotice = discord.send(current.notification().channel(), sending, health().effectiveMode());
    }

    private static long now() { return Instant.now().getEpochSecond(); }

    @Override
    public void close() {
        closed = true;
        worker.shutdownNow();
        try {
            worker.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
        CompletableFuture<?> notification = inFlightNotice;
        if (notification != null) notification.cancel(false);
        observations.clear();
        commands.clear();
    }
}

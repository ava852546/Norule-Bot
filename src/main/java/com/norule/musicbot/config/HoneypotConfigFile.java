package com.norule.musicbot.config;

import com.norule.musicbot.domain.honeypot.HoneypotSettings;
import com.norule.musicbot.domain.honeypot.HoneypotSettings.*;
import com.norule.musicbot.domain.honeypot.IpNetwork;
import com.norule.musicbot.domain.honeypot.RequestDetection.Rule;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

public final class HoneypotConfigFile {
    private static final String DEFAULTS = "/defaults/honeypot.yml";
    private static final Set<String> TRUSTED_CLIENT_IP_HEADERS = Set.of("X-Forwarded-For", "X-Real-IP");
    private static final int MAX_BYTES = 65_536;
    private static final Pattern ENV = Pattern.compile("\\$\\{([A-Z_][A-Z0-9_]{0,63})}");
    private static final Pattern HOST = Pattern.compile(
            "(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private final Path file;
    private final Function<String, String> environment;

    public HoneypotConfigFile(Path file) {
        this(file, System::getenv);
    }

    public HoneypotConfigFile(Path file, Function<String, String> environment) {
        this.file = file;
        this.environment = environment;
    }

    public HoneypotSettings load() throws IOException {
        return settings(readOrInitialize());
    }

    public HoneypotSettings defaults() throws IOException {
        return new HoneypotConfigFile(file, name -> null).settings(defaultMap());
    }

    public Path directory() {
        return file.toAbsolutePath().getParent();
    }

    public String revision() throws IOException {
        if (Files.notExists(file)) return "missing";
        byte[] bytes = readFile();
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    public HoneypotSettings update(Map<String, Object> editable) throws IOException {
        return modify(config -> {
            if (editable.containsKey("mode")) {
                config.put("mode", editable.get("mode"));
                config.put("enabled", !"disabled".equals(editable.get("mode")));
            }
            putIfPresent(config, "scoring", "threshold", editable, "threshold");
            putIfPresent(config, "enforcement", "ban-duration-seconds", editable, "durationSeconds");
            putIfPresent(config, "notification", "channel-id", editable, "channel");
            if (editable.containsKey("rules")) {
                Map<String, Object> rules = mapping(editable.get("rules"));
                rules.keySet().forEach(Rule::byId);
                section(config, "detection").putAll(rules);
            }
        });
    }

    public HoneypotSettings whitelist(String network, boolean add) throws IOException {
        String canonical = IpNetwork.parse(network).canonical();
        return modify(config -> {
            var whitelist = section(config, "whitelist");
            var values = new ArrayList<String>();
            values.addAll(strings(whitelist, "ips", 1024));
            values.addAll(strings(whitelist, "cidrs", 1024));
            values.replaceAll(value -> IpNetwork.parse(value).canonical());
            values.removeIf(canonical::equals);
            if (add) values.add(canonical);
            whitelist.put("ips", List.of());
            whitelist.put("cidrs", values.stream().distinct().toList());
        });
    }

    private HoneypotSettings modify(java.util.function.Consumer<Map<String, Object>> edit) throws IOException {
        // Use the current file so changes made outside the dashboard are included.
        byte[] original = readFile();
        Map<String, Object> tree = merge(defaultMap(), parse(original));
        edit.accept(section(tree, "honeypot"));
        HoneypotSettings validated = settings(tree);
        var options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        byte[] rendered = new Yaml(options).dump(tree).getBytes(StandardCharsets.UTF_8);
        if (rendered.length > MAX_BYTES) throw new IllegalArgumentException("CONFIG_INVALID");
        Path temp = Files.createTempFile(file.toAbsolutePath().getParent(), ".honeypot-", ".yml");
        try {
            Files.write(temp, rendered);
            if (!Arrays.equals(original, readFile())) throw new IOException("Config changed during save");
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
        return validated;
    }

    private Map<String, Object> readOrInitialize() throws IOException {
        if (Files.notExists(file)) {
            Files.createDirectories(file.toAbsolutePath().getParent());
            try (InputStream input = defaultsStream()) {
                Files.copy(input, file);
            } catch (FileAlreadyExistsException concurrent) {
                // Use the file that won creation.
            }
        }
        return merge(defaultMap(), parse(readFile()));
    }

    private byte[] readFile() throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            return input.readNBytes(MAX_BYTES + 1);
        }
    }

    private static Map<String, Object> defaultMap() throws IOException {
        try (InputStream input = defaultsStream()) {
            return parse(input.readNBytes(MAX_BYTES + 1));
        }
    }

    private static InputStream defaultsStream() throws IOException {
        InputStream input = HoneypotConfigFile.class.getResourceAsStream(DEFAULTS);
        if (input == null) throw new IOException("Missing Honeypot defaults");
        return input;
    }

    private static Map<String, Object> parse(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) throw invalid();
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setNestingDepthLimit(12);
        options.setCodePointLimit(MAX_BYTES);
        return mapping(new Yaml(new SafeConstructor(options)).load(new String(bytes, StandardCharsets.UTF_8)));
    }

    private HoneypotSettings settings(Map<String, Object> tree) {
        number(tree, "version", 1, 1);
        Map<String, Object> root = section(tree, "honeypot");
        Mode requested = Mode.valueOf(string(root, "mode").toUpperCase(Locale.ROOT));
        Mode mode = bool(root, "enabled") ? requested : Mode.DISABLED;
        var proxy = section(root, "proxy");
        var trusted = networks(proxy, "trusted-proxies", 32);
        String header = string(proxy, "client-ip-header");
        if (!bool(proxy, "require-trusted-proxy") || TRUSTED_CLIENT_IP_HEADERS.stream()
                .noneMatch(allowed -> allowed.equalsIgnoreCase(header))
                || trusted.stream().anyMatch(network -> !network.trustableProxyRange())) throw invalid();

        var detection = section(root, "detection");
        Set<Rule> rules = EnumSet.noneOf(Rule.class);
        for (Rule rule : Rule.values()) {
            if (bool(detection, rule.id())) rules.add(rule);
        }
        var scoring = section(root, "scoring");
        int window = number(scoring, "window-seconds", 30, 3600);
        var enforcement = section(root, "enforcement");
        var cloudflare = section(root, "cloudflare");
        if (!"hostname".equals(string(cloudflare, "scope"))) throw invalid();
        var hosts = strings(cloudflare, "hostnames", 8).stream().map(s -> s.toLowerCase(Locale.ROOT)).distinct().toList();
        if (hosts.stream().anyMatch(host -> !HOST.matcher(host).matches())) throw invalid();
        var notification = section(root, "notification");
        String channel = string(notification, "channel-id");
        if (!channel.isEmpty() && !channel.matches("[1-9][0-9]{0,19}")) throw invalid();
        var whitelist = section(root, "whitelist");
        List<IpNetwork> excluded = new ArrayList<>(networks(whitelist, "ips", 1024));
        excluded.addAll(networks(whitelist, "cidrs", 1024));
        if (excluded.size() > 1024) throw invalid();
        var retention = section(root, "retention");
        var logging = section(root, "logging");
        if (bool(logging, "log-request-body") || bool(logging, "log-query-values")
                || bool(logging, "log-sensitive-headers")) throw invalid();
        var dashboard = section(root, "dashboard");
        if (!bool(dashboard, "owner-only")) throw invalid();
        String edgeProof = "";
        boolean invalidEdgeProof;
        try {
            edgeProof = secretReference(string(proxy, "edge-proof"));
            invalidEdgeProof = !edgeProof.isEmpty() && !edgeProof.matches("[a-fA-F0-9]{64}");
        } catch (IllegalArgumentException invalid) {
            invalidEdgeProof = true;
        }
        return new HoneypotSettings(mode, new Proxy(trusted, header, invalidEdgeProof ? "" : edgeProof, invalidEdgeProof), Set.copyOf(rules),
                new Scoring(number(scoring, "threshold", 30, 1000), window,
                        number(scoring, "reset-after-seconds", window, 86_400)),
                new Enforcement(number(enforcement, "ban-duration-seconds", 60, 2_592_000),
                        bool(enforcement, "permanent-ban"), bool(enforcement, "auto-unban"),
                        number(enforcement, "max-blocks-per-minute", 1, 60),
                        number(enforcement, "max-active-blocks", 1, 1000)),
                new Cloudflare(bool(cloudflare, "enabled"), string(cloudflare, "provider"),
                        resolve(string(cloudflare, "api-token"), true), resolve(string(cloudflare, "account-id"), false),
                        string(cloudflare, "list-name"), bool(cloudflare, "auto-create-list"), hosts,
                        number(cloudflare, "timeout-seconds", 1, 30), number(cloudflare, "max-retries", 0, 5)),
                new Notification(bool(notification, "enabled"), channel, bool(notification, "notify-on-detection"),
                        bool(notification, "notify-on-block"), bool(notification, "notify-on-unblock"),
                        bool(notification, "notify-on-error"), number(notification, "cooldown-seconds", 5, 3600)),
                List.copyOf(excluded), number(retention, "events-days", 1, 365),
                number(retention, "blocks-days", 1, 730), bool(logging, "enabled"), bool(dashboard, "enabled"),
                bool(section(root, "intelligence"), "spamhaus-drop"));
    }

    private String resolve(String value, boolean token) {
        if (value.isEmpty()) return "";
        if (token) {
            value = secretReference(value);
            if (!value.isEmpty() && !value.matches("[a-zA-Z0-9_-]{20,256}")) throw invalid();
            return value;
        }
        var reference = ENV.matcher(value);
        if (reference.matches()) value = environment.apply(reference.group(1));
        if (value == null || value.isEmpty()) return "";
        return value;
    }

    private String secretReference(String value) {
        if (value.isEmpty()) return "";
        var reference = ENV.matcher(value);
        if (!reference.matches()) throw invalid();
        String secret = environment.apply(reference.group(1));
        return secret == null ? "" : secret;
    }

    private static void putIfPresent(Map<String, Object> target, String section, String field,
                                     Map<String, Object> edits, String key) {
        if (edits.containsKey(key)) section(target, section).put(field, edits.get(key));
    }

    private static List<IpNetwork> networks(Map<String, Object> map, String key, int max) {
        return strings(map, key, max).stream().map(IpNetwork::parse).toList();
    }

    private static List<String> strings(Map<String, Object> map, String key, int max) {
        if (!(map.get(key) instanceof List<?> list) || list.size() > max) throw invalid();
        return list.stream().map(value -> {
            if (!(value instanceof String text) || text.length() > 253) throw invalid();
            return text.trim();
        }).toList();
    }

    private static int number(Map<String, Object> map, String key, int min, int max) {
        if (!(map.get(key) instanceof Integer value) || value < min || value > max) throw invalid();
        return value;
    }

    private static boolean bool(Map<String, Object> map, String key) {
        if (!(map.get(key) instanceof Boolean value)) throw invalid();
        return value;
    }

    private static String string(Map<String, Object> map, String key) {
        if (!(map.get(key) instanceof String value)) throw invalid();
        return value.trim();
    }

    private static Map<String, Object> merge(Map<String, Object> defaults, Map<String, Object> actual) {
        actual.forEach((key, value) -> {
            if (defaults.get(key) instanceof Map<?, ?>) {
                defaults.put(key, merge(section(defaults, key), mapping(value)));
            } else {
                defaults.put(key, value);
            }
        });
        return defaults;
    }

    private static Map<String, Object> section(Map<String, Object> parent, String key) {
        Map<String, Object> result = mapping(parent.get(key));
        parent.put(key, result);
        return result;
    }

    private static Map<String, Object> mapping(Object value) {
        if (!(value instanceof Map<?, ?> map)) throw invalid();
        var result = new LinkedHashMap<String, Object>();
        map.forEach((key, data) -> {
            if (!(key instanceof String text)) throw invalid();
            result.put(text, data);
        });
        return result;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("CONFIG_INVALID");
    }
}

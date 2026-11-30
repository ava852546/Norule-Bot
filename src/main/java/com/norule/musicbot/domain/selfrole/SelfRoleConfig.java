package com.norule.musicbot.domain.selfrole;

import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public final class SelfRoleConfig {
    public static final int MAX_ITEMS = 25;
    public static final int MAX_PANELS = 100;

    private SelfRoleConfig() {}

    public enum Mode { TOGGLE, SINGLE, MULTIPLE, ADD_ONLY, REMOVE_ONLY }
    public enum Layout { BUTTONS, SELECT }
    public enum Style { PRIMARY, SECONDARY, SUCCESS, DANGER }
    public enum Conflict { REPLACE, REJECT }
    public enum Condition { ALL, ANY, NONE }

    public record Item(String roleId, String label, Style style, String emoji, boolean enabled, int capacity) {
        public Item {
            roleId = snowflake(roleId);
            label = length(label, 80);
            emoji = length(emoji, 100);
            require(style != null && capacity >= 0, "invalid");
        }
    }

    public record Panel(String id, int version, String name, String title, String description,
                        String color, String image, String thumbnail, String footer, String placeholder,
                        Layout layout, Mode mode, boolean enabled, int min, int max,
                        String channelId, String messageId, List<Item> items) {
        public Panel {
            id = panelId(id);
            require(version >= 1 && layout != null && mode != null && items != null, "invalid");
            name = length(name, 80);
            title = length(title, 256);
            description = length(description, 4000);
            footer = length(footer, 1000);
            placeholder = length(placeholder, 150);
            color = length(color, 7);
            require(!name.isBlank() && color.matches("#[0-9a-fA-F]{6}"), "invalid");
            image = imageUrl(image);
            thumbnail = imageUrl(thumbnail);
            channelId = optionalSnowflake(channelId);
            messageId = optionalSnowflake(messageId);
            items = List.copyOf(items);
            require(items.size() <= MAX_ITEMS && items.stream().map(Item::roleId).distinct().count() == items.size()
                    && min >= 0 && max >= min && max <= MAX_ITEMS && max > 0
                    && (mode != Mode.SINGLE || max == 1)
                    && (messageId.isEmpty() || !channelId.isEmpty()), "invalid");
        }

        public Set<String> roleIds() {
            return items.stream().filter(Item::enabled).map(Item::roleId).collect(Collectors.toUnmodifiableSet());
        }

        public Panel binding(int revision, String channel, String message) {
            return new Panel(id, revision, name, title, description, color, image, thumbnail, footer, placeholder,
                    layout, mode, enabled, min, max, channel, message, items);
        }

        public Panel configured(String key, String newName, boolean active, List<Item> entries) {
            return new Panel(key, version, newName, title, description, color, image, thumbnail, footer, placeholder,
                    layout, mode, active, min, max, channelId, messageId, entries);
        }

        public static Panel draft(String id, String name, Layout layout, Mode mode) {
            return new Panel(id, 1, name, "", "", "#5865f2", "", "", "", "", layout, mode, true, 0,
                    mode == Mode.SINGLE ? 1 : MAX_ITEMS, "", "", List.of());
        }
    }

    public record Group(String id, int max, Conflict conflict, Set<String> roleIds) {
        public Group {
            id = panelId(id);
            roleIds = roles(roleIds);
            require(max > 0 && max < roleIds.size() && conflict != null, "invalid");
        }
    }

    public record Rule(String roleId, Condition condition, Set<String> requires) {
        public Rule {
            roleId = snowflake(roleId);
            requires = roles(requires);
            require(condition != null && !requires.isEmpty() && !requires.contains(roleId), "invalid");
        }
    }

    public record Settings(int revision, int globalLimit, int retentionDays, boolean removeUnqualified,
                           List<Group> groups, List<Rule> rules, int cooldownSeconds) {
        public Settings {
            require(groups != null && rules != null && revision >= 0 && globalLimit >= 0 && globalLimit <= 250,
                    "invalid");
            groups = List.copyOf(groups);
            rules = List.copyOf(rules);
            require(retentionDays >= 1 && retentionDays <= 365 && cooldownSeconds >= 0 && cooldownSeconds <= 60
                    && groups.size() <= 100 && rules.size() <= 250
                    && groups.stream().map(Group::id).distinct().count() == groups.size()
                    && rules.stream().map(Rule::roleId).distinct().count() == rules.size(), "invalid");
            if (removeUnqualified) {
                var byRole = rules.stream().collect(Collectors.toMap(Rule::roleId, rule -> rule));
                Set<String> visited = new HashSet<>();
                Set<String> path = new HashSet<>();
                for (String role : byRole.keySet()) checkCycle(role, byRole, visited, path);
            }
        }

        private static void checkCycle(String role, java.util.Map<String, Rule> rules,
                                       Set<String> visited, Set<String> path) {
            if (visited.contains(role) || !rules.containsKey(role)) return;
            require(path.add(role), "cycle");
            for (String dependency : rules.get(role).requires()) checkCycle(dependency, rules, visited, path);
            path.remove(role);
            visited.add(role);
        }

        public static Settings defaults() {
            return new Settings(0, 0, 90, false, List.of(), List.of(), 2);
        }
    }

    public static String panelId(String id) {
        require(id != null && id.matches("[a-z0-9][a-z0-9_-]{0,31}"), "invalid");
        return id;
    }

    public static String snowflake(String id) {
        require(id != null && id.matches("[1-9][0-9]{0,19}"), "invalid");
        try {
            Long.parseUnsignedLong(id);
        } catch (NumberFormatException failure) {
            throw new Rejected("invalid");
        }
        return id;
    }

    private static String optionalSnowflake(String value) {
        return value == null || value.isEmpty() ? "" : snowflake(value);
    }

    private static Set<String> roles(Set<String> input) {
        require(input != null && input.size() <= MAX_ITEMS, "invalid");
        input.forEach(SelfRoleConfig::snowflake);
        return Set.copyOf(input);
    }

    private static String length(String text, int max) {
        if (text == null) return "";
        require(text.length() <= max, "invalid");
        return text;
    }

    private static String imageUrl(String text) {
        text = length(text, 1024);
        if (text.isEmpty()) return text;
        try {
            URI uri = URI.create(text);
            require("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getUserInfo() == null, "invalid");
        } catch (IllegalArgumentException failure) {
            throw new Rejected("invalid");
        }
        return text;
    }

    public static void require(boolean condition, String code) {
        if (!condition) throw new Rejected(code);
    }

    public static final class Rejected extends RuntimeException {
        private final String code;
        public Rejected(String code) {
            super(code);
            this.code = code;
        }
        public String code() { return code; }
    }
}

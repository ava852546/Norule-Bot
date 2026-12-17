package com.norule.musicbot.web.adapter;

import com.norule.musicbot.domain.honeypot.IpNetwork;
import net.dv8tion.jda.api.utils.data.DataObject;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class HoneypotDropFeed {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_NETWORKS = 10_000;
    private static final long MAX_AGE = 93_600;
    public static final HoneypotDropFeed EMPTY = new HoneypotDropFeed(List.of());
    private final List<Feed> feeds;

    private record Feed(long timestamp, List<IpNetwork> networks) { }

    private HoneypotDropFeed(List<Feed> feeds) {
        this.feeds = feeds;
    }

    public static HoneypotDropFeed load(Path directory, long now) throws IOException {
        List<Feed> feeds = new ArrayList<>();
        for (String name : List.of("drop_v4.json", "drop_v6.json")) {
            Path file = directory.resolve(name);
            if (Files.notExists(file)) continue;
            try (var source = Files.newInputStream(file)) {
                byte[] bytes = source.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) throw new IOException("DROP_FILE_LIMIT");
                List<IpNetwork> networks = new ArrayList<>();
                long timestamp = 0;
                for (String line : new String(bytes, StandardCharsets.UTF_8).split("\\R")) {
                    if (line.isBlank()) continue;
                    if (line.length() > 2048 || networks.size() >= MAX_NETWORKS) throw new IOException("DROP_FILE_LIMIT");
                    var item = DataObject.fromJson(line);
                    if (item.hasKey("cidr")) networks.add(IpNetwork.parse(item.getString("cidr")));
                    else if (item.hasKey("timestamp")) timestamp = item.getLong("timestamp");
                }
                if (timestamp > 0 && timestamp <= now + 300 && timestamp + MAX_AGE >= now) {
                    feeds.add(new Feed(timestamp, List.copyOf(networks)));
                }
            }
        }
        return new HoneypotDropFeed(List.copyOf(feeds));
    }

    public boolean matches(InetAddress address, long now) {
        for (Feed feed : feeds) {
            if (feed.timestamp() + MAX_AGE >= now && feed.networks().stream().anyMatch(network -> network.contains(address))) {
                return true;
            }
        }
        return false;
    }
}

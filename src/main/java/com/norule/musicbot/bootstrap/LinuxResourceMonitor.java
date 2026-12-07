package com.norule.musicbot.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/** Optional Linux process and cgroup metrics, using the process's actual cgroup mounts. */
final class LinuxResourceMonitor {
    private final Path proc;
    private Cgroup cpu;
    private Cgroup memory;
    private boolean discovered;
    private Long previousCpuNanos;
    private long previousTimeNanos;

    LinuxResourceMonitor(Path proc) {
        this.proc = proc;
    }

    Sample sample() {
        if (!Files.isDirectory(proc)) return new Sample(null, null, null, null);
        if (!discovered) discover();
        Long cpuNanos = cpuNanos();
        long now = System.nanoTime();
        Double cpuCores = cpuNanos != null && previousCpuNanos != null && cpuNanos >= previousCpuNanos
                && now > previousTimeNanos ? (double) (cpuNanos - previousCpuNanos) / (now - previousTimeNanos) : null;
        previousCpuNanos = cpuNanos;
        previousTimeNanos = now;
        Long usage = memory == null ? null : readNumber(memory.directory().resolve(
                memory.unified() ? "memory.current" : "memory.usage_in_bytes"));
        String rss = field(read(proc.resolve("status")), "VmRSS:", 1);
        Long rssKb = number(rss);
        return new Sample(rssKb == null || rssKb > Long.MAX_VALUE / 1024 ? null : rssKb * 1024,
                usage, memoryLimit(), cpuCores);
    }

    private void discover() {
        String memberships = read(proc.resolve("cgroup"));
        String mounts = read(proc.resolve("mountinfo"));
        discovered = memberships != null && mounts != null;
        if (!discovered) return;
        cpu = locate(memberships, mounts, "cpuacct");
        memory = locate(memberships, mounts, "memory");
    }

    private static Cgroup locate(String memberships, String mounts, String controller) {
        for (String line : memberships.lines().toList()) {
            String[] membership = line.split(":", 3);
            if (membership.length != 3) continue;
            boolean unified = membership[1].isEmpty();
            if (!unified && !Arrays.asList(membership[1].split(",")).contains(controller)) continue;
            for (String mount : mounts.lines().toList()) {
                String[] sides = mount.split(" - ", 2);
                if (sides.length != 2) continue;
                List<String> fs = Arrays.asList(sides[1].split(" "));
                if (fs.size() < 3 || (unified ? !"cgroup2".equals(fs.getFirst())
                        : !"cgroup".equals(fs.getFirst()) || !Arrays.asList(fs.get(2).split(",")).contains(controller))) continue;
                String[] fields = sides[0].split(" ");
                if (fields.length < 5) continue;
                Path root = Path.of(unescape(fields[3])).normalize();
                Path point = Path.of(unescape(fields[4])).normalize();
                Path member = Path.of(membership[2]).normalize();
                if (!member.isAbsolute() || !point.isAbsolute()) continue;
                Path result = member.startsWith(root) ? point.resolve(root.relativize(member))
                        : point.resolve(member.getRoot().relativize(member));
                result = result.normalize();
                if (result.startsWith(point) && Files.isDirectory(result)) return new Cgroup(result, point, unified);
            }
        }
        return null;
    }

    private static String unescape(String value) {
        return value.replace("\\040", " ").replace("\\011", "\t").replace("\\012", "\n").replace("\\134", "\\");
    }

    private Long cpuNanos() {
        if (cpu == null) return null;
        if (!cpu.unified()) return readNumber(cpu.directory().resolve("cpuacct.usage"));
        Long micros = number(field(read(cpu.directory().resolve("cpu.stat")), "usage_usec", 1));
        return micros == null || micros > Long.MAX_VALUE / 1_000 ? null : micros * 1_000;
    }

    private Long memoryLimit() {
        if (memory == null) return null;
        if (!memory.unified()) {
            Long limit = number(field(read(memory.directory().resolve("memory.stat")), "hierarchical_memory_limit", 1));
            if (limit == null) limit = readNumber(memory.directory().resolve("memory.limit_in_bytes"));
            return limit == null || limit >= (1L << 60) ? null : limit;
        }
        Long limited = null;
        for (Path dir = memory.directory(); dir.startsWith(memory.mount()); dir = dir.getParent()) {
            Long limit = readNumber(dir.resolve("memory.max"));
            if (limit != null) limited = limited == null ? limit : Math.min(limited, limit);
            if (dir.equals(memory.mount())) break;
        }
        return limited;
    }

    private static String field(String contents, String key, int index) {
        if (contents == null) return null;
        for (String line : contents.lines().toList()) {
            String[] parts = line.strip().split("\\s+");
            if (parts.length > index && key.equals(parts[0])) return parts[index];
        }
        return null;
    }

    private static Long readNumber(Path path) {
        String value = read(path);
        return value == null ? null : number(value.strip());
    }

    private static Long number(String value) {
        if (value == null) return null;
        try {
            long parsed = Long.parseLong(value);
            return parsed < 0 ? null : parsed;
        } catch (NumberFormatException unavailable) {
            return null; // Includes the cgroup v2 "max" marker.
        }
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException | SecurityException unavailable) {
            return null;
        }
    }

    record Sample(Long processRssBytes, Long containerMemoryUsageBytes, Long containerMemoryLimitBytes,
                  Double containerCpuCores) { }
    private record Cgroup(Path directory, Path mount, boolean unified) { }
}

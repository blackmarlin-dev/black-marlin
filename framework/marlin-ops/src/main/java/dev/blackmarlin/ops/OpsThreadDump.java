package dev.blackmarlin.ops;

import com.sun.management.HotSpotDiagnosticMXBean;
import dev.blackmarlin.core.json.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A thread dump in the JDK's JSON format, which includes virtual threads, summarised: threads by
 * state and by container, and the stacks most threads share. The last dump is kept for download.
 */
final class OpsThreadDump {

    private static final int FRAMES = 12;

    private volatile byte[] last;
    private volatile Instant lastAt;

    /** Takes a dump now. */
    synchronized Map<String, Object> take() {
        byte[] json;
        Path file = null;
        try {
            Path folder = Files.createTempDirectory("marlin-ops-threads-");
            file = folder.resolve("threads.json");
            ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
                .dumpThreads(file.toAbsolutePath().toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.JSON);
            json = Files.readAllBytes(file);
            Files.delete(file);
            Files.delete(folder);
        } catch (IOException e) {
            throw new UncheckedIOException("Couldn't take a thread dump: " + e.getMessage()
                + ". Check java.io.tmpdir is writable.", e);
        }
        last = json;
        lastAt = Instant.now();
        return summarise(json);
    }

    /** The last dump's JSON, or null. */
    byte[] last() {
        return last;
    }

    Instant lastAt() {
        return lastAt;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> summarise(byte[] json) {
        Map<String, Object> dump = (Map<String, Object>) ((Map<String, Object>) Json.parse(new String(json, java.nio.charset.StandardCharsets.UTF_8)))
            .get("threadDump");
        Map<String, Long> states = new TreeMap<>();
        List<Map<String, Object>> containers = new ArrayList<>();
        Map<String, Object[]> stacks = new LinkedHashMap<>();
        long total = 0;
        long virtual = 0;
        for (Object c : (List<Object>) dump.getOrDefault("threadContainers", List.of())) {
            Map<String, Object> container = (Map<String, Object>) c;
            List<Object> threads = (List<Object>) container.getOrDefault("threads", List.of());
            if (!threads.isEmpty()) {
                containers.add(Map.of("name", String.valueOf(container.get("container")), "threads", threads.size()));
            }
            for (Object t : threads) {
                Map<String, Object> thread = (Map<String, Object>) t;
                total++;
                boolean isVirtual = Boolean.TRUE.equals(thread.get("virtual"));
                if (isVirtual) {
                    virtual++;
                }
                String state = String.valueOf(thread.getOrDefault("state", "UNKNOWN"));
                states.merge(state, 1L, Long::sum);
                List<String> frames = ((List<Object>) thread.getOrDefault("stack", List.of())).stream()
                    .limit(FRAMES).map(f -> String.valueOf(f).replaceFirst("^[\\w.]+/", "")).toList();
                Object[] group = stacks.computeIfAbsent(state + "\n" + String.join("\n", frames),
                    k -> new Object[] {state, frames, 0L, new ArrayList<String>()});
                group[2] = (Long) group[2] + 1;
                List<String> names = (List<String>) group[3];
                String name = String.valueOf(thread.getOrDefault("name", ""));
                if (names.size() < 3) {
                    names.add(name.isEmpty() ? (isVirtual ? "virtual #" : "#") + thread.get("tid") : name);
                }
            }
        }
        containers.sort(Comparator.comparingInt((Map<String, Object> m) -> (Integer) m.get("threads")).reversed());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("at", String.valueOf(dump.get("time")));
        out.put("threads", total);
        out.put("virtual", virtual);
        out.put("states", states);
        out.put("containers", containers.stream().limit(10).toList());
        out.put("stacks", stacks.values().stream()
            .sorted(Comparator.comparingLong((Object[] g) -> (Long) g[2]).reversed())
            .limit(15)
            .map(g -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("state", g[0]);
                row.put("frames", g[1]);
                row.put("count", g[2]);
                row.put("names", g[3]);
                return row;
            }).toList());
        return out;
    }
}

package dev.blackmarlin.ops;

import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.http.HttpStatusException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;

/**
 * On-demand profiles with JDK Flight Recorder: one at a time, up to two minutes, with the hottest
 * methods and allocation sites worked out when it ends. The last three recordings are kept in a
 * temporary folder, deleted when the app stops.
 */
final class OpsProfiler implements Lifecycle {

    static final int MAX_SECONDS = 120;
    private static final int KEEP = 3;
    private static final int TOP = 25;

    /**
     * Events in JFR's {@code profile} settings that can hold secrets: environment variables, system
     * properties (including -D values), the JVM's command line and other processes' command lines.
     */
    static final List<String> LEFT_OUT = List.of("jdk.InitialEnvironmentVariable", "jdk.InitialSystemProperty",
        "jdk.InitialSecurityProperty", "jdk.JVMInformation", "jdk.SystemProcess", "jdk.ProcessStart");

    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private final Clock clock;
    private final String host;
    private final Deque<Profile> done = new ArrayDeque<>();
    private Profile running;
    private Recording recording;
    private Path folder;
    private int next;

    OpsProfiler(Clock clock, String host) {
        this.clock = clock;
        this.host = host;
    }

    /** One recording, while it runs and after. */
    static final class Profile {
        final String id;
        final Instant startedAt;
        final int seconds;
        final Path file;
        volatile String state = "recording";
        volatile Map<String, Object> result;
        volatile String error;

        Profile(String id, Instant startedAt, int seconds, Path file) {
            this.id = id;
            this.startedAt = startedAt;
            this.seconds = seconds;
            this.file = file;
        }

        Map<String, Object> describe() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            out.put("startedAt", startedAt.toString());
            out.put("seconds", seconds);
            out.put("state", state);
            out.put("error", error);
            out.put("fileBytes", "done".equals(state) ? size(file) : null);
            if (result != null) {
                out.putAll(result);
            }
            return out;
        }

        private static Long size(Path file) {
            try {
                return Files.size(file);
            } catch (IOException e) {
                return null;
            }
        }
    }

    /** Starts recording for {@code seconds}. */
    synchronized Profile start(int seconds) {
        Jfr.require();
        if (seconds < 1 || seconds > MAX_SECONDS) {
            throw HttpStatusException.badRequest("seconds must be 1 to " + MAX_SECONDS + ", such as ?seconds=30.");
        }
        if (running != null) {
            throw new HttpStatusException(409, "A profile is already recording; it ends at "
                + running.startedAt.plusSeconds(running.seconds) + ". Wait for it, then start another.");
        }
        Instant now = clock.instant();
        String id = String.valueOf(++next);
        Profile profile = new Profile(id, now, seconds, folder().resolve("profile-" + host + "-" + FILE_TIME.format(now) + "-" + id + ".jfr"));
        try {
            Recording r = new Recording(Configuration.getConfiguration("profile"));
            LEFT_OUT.forEach(r::disable);
            r.setName("marlin-ops-profile-" + id);
            r.setToDisk(true);
            r.setDestination(profile.file);
            r.start();
            recording = r;
        } catch (IOException | java.text.ParseException e) {
            throw new IllegalStateException("Couldn't start a JFR recording: " + e.getMessage()
                + ". Check the JDK has the jdk.jfr module and its profile settings.", e);
        }
        running = profile;
        Thread.ofVirtual().name("marlin-ops-profile-" + id).start(() -> finish(profile));
        return profile;
    }

    private void finish(Profile profile) {
        try {
            Thread.sleep(profile.seconds * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Recording r;
        synchronized (this) {
            r = recording;
            recording = null;
        }
        try {
            if (r == null) {
                throw new IllegalStateException("the app stopped before the profile ended");
            }
            r.stop();
            r.close();
            profile.state = "analysing";
            profile.result = analyse(profile.file);
            profile.state = "done";
        } catch (Exception e) {
            profile.state = "failed";
            profile.error = String.valueOf(e.getMessage());
        }
        synchronized (this) {
            running = null;
            done.addFirst(profile);
            while (done.size() > KEEP) {
                delete(done.removeLast().file);
            }
        }
    }

    /** The recording now, if any, then the finished ones, newest first. */
    synchronized List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (running != null) {
            out.add(running.describe());
        }
        done.forEach(p -> out.add(p.describe()));
        return out;
    }

    synchronized boolean recording() {
        return running != null;
    }

    /** A finished recording's file. */
    synchronized Optional<Path> file(String id) {
        return done.stream().filter(p -> p.id.equals(id) && "done".equals(p.state)).map(p -> p.file).findFirst();
    }

    @Override
    public synchronized void onStop() {
        if (recording != null) {
            recording.close();
            recording = null;
        }
        if (folder != null) {
            try (var files = Files.list(folder)) {
                files.forEach(OpsProfiler::delete);
            } catch (IOException e) {
                // A temporary folder: the OS clears it in the end.
            }
            delete(folder);
            folder = null;
        }
        done.clear();
    }

    private Path folder() {
        if (folder == null) {
            try {
                folder = Files.createTempDirectory("marlin-ops-");
            } catch (IOException e) {
                throw new UncheckedIOException("Couldn't make a temporary folder for profiles: " + e.getMessage()
                    + ". Check java.io.tmpdir is writable.", e);
            }
        }
        return folder;
    }

    private static void delete(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            // Left for the OS to clear.
        }
    }

    /** The hottest methods by CPU samples, and where memory was allocated. */
    static Map<String, Object> analyse(Path file) throws IOException {
        Map<String, long[]> methods = new HashMap<>();
        Map<String, long[]> allocations = new HashMap<>();
        long samples = 0;
        long allocated = 0;
        try (RecordingFile in = new RecordingFile(file)) {
            while (in.hasMoreEvents()) {
                RecordedEvent e = in.readEvent();
                String type = e.getEventType().getName();
                if (type.equals("jdk.ExecutionSample") && e.getStackTrace() != null) {
                    List<RecordedFrame> frames = e.getStackTrace().getFrames();
                    if (frames.isEmpty()) {
                        continue;
                    }
                    samples++;
                    methods.computeIfAbsent(method(frames.getFirst()), k -> new long[2])[0]++;
                    Set<String> seen = new HashSet<>();
                    for (RecordedFrame f : frames) {
                        String m = method(f);
                        if (seen.add(m)) {
                            methods.computeIfAbsent(m, k -> new long[2])[1]++;
                        }
                    }
                } else if (type.equals("jdk.ObjectAllocationSample") && e.getStackTrace() != null) {
                    long weight = e.getLong("weight");
                    allocated += weight;
                    String objectType = e.getClass("objectClass") == null ? "?" : typeName(e.getClass("objectClass").getName());
                    String site = site(e.getStackTrace().getFrames());
                    long[] a = allocations.computeIfAbsent(objectType + "\n" + site, k -> new long[2]);
                    a[0] += weight;
                    a[1]++;
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("samples", samples);
        out.put("hottest", top(methods, 0, samples));
        out.put("inclusive", top(methods, 1, samples));
        out.put("allocatedBytes", allocated);
        long all = allocated;
        out.put("allocations", allocations.entrySet().stream()
            .sorted(Comparator.comparingLong((Map.Entry<String, long[]> x) -> x.getValue()[0]).reversed())
            .limit(TOP)
            .map(x -> {
                String[] parts = x.getKey().split("\n", 2);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("type", parts[0]);
                row.put("site", parts[1]);
                row.put("bytes", x.getValue()[0]);
                row.put("share", all == 0 ? 0.0 : (double) x.getValue()[0] / all);
                return row;
            }).toList());
        return out;
    }

    private static List<Map<String, Object>> top(Map<String, long[]> methods, int by, long samples) {
        return methods.entrySet().stream()
            .filter(x -> x.getValue()[by] > 0)
            .sorted(Comparator.comparingLong((Map.Entry<String, long[]> x) -> x.getValue()[by]).reversed())
            .limit(TOP)
            .map(x -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("method", x.getKey());
                row.put("self", x.getValue()[0]);
                row.put("total", x.getValue()[1]);
                row.put("selfShare", samples == 0 ? 0.0 : (double) x.getValue()[0] / samples);
                row.put("totalShare", samples == 0 ? 0.0 : (double) x.getValue()[1] / samples);
                return row;
            }).toList();
    }

    /** {@code [I} as {@code int[]} and {@code [Ljava.lang.String;} as {@code java.lang.String[]}. */
    static String typeName(String jvm) {
        int dims = 0;
        while (dims < jvm.length() && jvm.charAt(dims) == '[') {
            dims++;
        }
        if (dims == 0) {
            return jvm;
        }
        String element = jvm.substring(dims);
        String base = switch (element) {
            case "Z" -> "boolean";
            case "B" -> "byte";
            case "C" -> "char";
            case "S" -> "short";
            case "I" -> "int";
            case "J" -> "long";
            case "F" -> "float";
            case "D" -> "double";
            default -> element.startsWith("L") && element.endsWith(";") ? element.substring(1, element.length() - 1) : element;
        };
        return base + "[]".repeat(dims);
    }

    static String method(RecordedFrame f) {
        return f.getMethod().getType().getName() + "." + f.getMethod().getName();
    }

    /** The first frame in the app or a library rather than the JDK, which is where to look. */
    private static String site(List<RecordedFrame> frames) {
        for (RecordedFrame f : frames) {
            String type = f.getMethod().getType().getName();
            if (!type.startsWith("java.") && !type.startsWith("jdk.") && !type.startsWith("sun.") && !type.startsWith("com.sun.")) {
                return method(f) + (f.getLineNumber() > 0 ? ":" + f.getLineNumber() : "");
            }
        }
        return frames.isEmpty() ? "?" : method(frames.getFirst());
    }
}

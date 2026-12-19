package dev.blackmarlin.ops;

import dev.blackmarlin.core.Lifecycle;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingStream;

/**
 * Virtual threads that blocked while pinned to their carrier thread for over 20 ms, from a JFR
 * stream that runs while the app does. Each one holds a carrier, so many of them starve the
 * others. Since JDK 24 {@code synchronized} no longer pins; native code and class initializers
 * still do.
 */
final class OpsPinned implements Lifecycle {

    static final Duration THRESHOLD = Duration.ofMillis(20);
    private static final int MAX_STACKS = 100;
    private static final int FRAMES = 12;

    private final LongAdder count = new LongAdder();
    private final Map<String, Stack> stacks = new ConcurrentHashMap<>();
    private RecordingStream stream;

    /** One place threads were pinned, with how often and how long. */
    private static final class Stack {
        final String reason;
        final List<String> frames;
        final LongAdder count = new LongAdder();
        final LongAdder nanos = new LongAdder();
        volatile long maxNanos;
        volatile Instant last;

        Stack(String reason, List<String> frames) {
            this.reason = reason;
            this.frames = frames;
        }
    }

    long count() {
        return count.sum();
    }

    boolean running() {
        return stream != null;
    }

    @Override
    public synchronized void onStart() {
        if (stream != null || !Jfr.available()) {
            return;
        }
        RecordingStream s = new RecordingStream();
        s.enable("jdk.VirtualThreadPinned").withThreshold(THRESHOLD).withStackTrace();
        s.onEvent("jdk.VirtualThreadPinned", this::record);
        s.startAsync();
        stream = s;
    }

    @Override
    public synchronized void onStop() {
        if (stream != null) {
            stream.close();
            stream = null;
        }
    }

    void record(RecordedEvent e) {
        count.increment();
        List<String> frames = new ArrayList<>();
        if (e.getStackTrace() != null) {
            for (RecordedFrame f : e.getStackTrace().getFrames()) {
                String type = f.getMethod().getType().getName();
                if (frames.isEmpty() && (type.startsWith("java.lang.VirtualThread") || type.startsWith("jdk.internal."))) {
                    continue;
                }
                frames.add(OpsProfiler.method(f) + (f.getLineNumber() > 0 ? ":" + f.getLineNumber() : ""));
                if (frames.size() == FRAMES) {
                    break;
                }
            }
        }
        String reason = e.hasField("pinnedReason") ? e.getString("pinnedReason") : null;
        String key = reason + "\n" + String.join("\n", frames);
        Stack stack = stacks.get(key);
        if (stack == null) {
            if (stacks.size() >= MAX_STACKS) {
                return;
            }
            stack = stacks.computeIfAbsent(key, k -> new Stack(reason, List.copyOf(frames)));
        }
        long nanos = e.getDuration().toNanos();
        stack.count.increment();
        stack.nanos.add(nanos);
        if (nanos > stack.maxNanos) {
            stack.maxNanos = nanos;
        }
        stack.last = e.getEndTime();
    }

    /** For the snapshot: the total and the most frequent stacks. */
    Map<String, Object> describe() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", Jfr.available());
        out.put("on", running());
        out.put("thresholdMs", THRESHOLD.toMillis());
        out.put("count", count());
        out.put("stacks", stacks.values().stream()
            .sorted(Comparator.comparingLong((Stack s) -> s.count.sum()).reversed())
            .limit(10)
            .map(s -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("reason", s.reason);
                row.put("frames", s.frames);
                row.put("count", s.count.sum());
                row.put("totalMs", s.nanos.sum() / 1_000_000.0);
                row.put("maxMs", s.maxNanos / 1_000_000.0);
                row.put("last", s.last == null ? null : s.last.toString());
                return row;
            }).toList());
        return out;
    }
}

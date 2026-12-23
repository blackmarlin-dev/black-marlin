package dev.blackmarlin.locks;

import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.config.Config;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Runs the app's {@link Leader} methods: each instance keeps trying to take each leader's lock,
 * and the one holding it runs the method on a virtual thread until it returns, throws, loses the
 * lock or the app stops.
 */
public final class LeaderRunner implements Lifecycle {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.locks");
    private static final long LONGEST_PAUSE_MS = 30_000;

    private final Locks locks;
    private final List<Entry> entries = new ArrayList<>();
    private final boolean enabled;
    private final Duration grace;
    private volatile boolean stopped;

    /** One leader, with what this instance knows of it. */
    private static final class Entry {
        final Leaders.Definition leader;
        volatile String state = "off";
        volatile Instant since;
        volatile long terms;
        volatile String lastError;
        volatile Thread loop;
        volatile Thread work;

        Entry(Leaders.Definition leader) {
            this.leader = leader;
        }
    }

    /** How a term as leader ended. */
    private enum End { RETURNED, THREW, LOST, STOPPED }

    public LeaderRunner(Config config, Locks locks, List<Leaders.Definition> leaders) {
        this.locks = locks;
        this.enabled = config.getBoolean("marlin.leaders.enabled", !config.hasProfile("test"));
        this.grace = config.getDuration("marlin.server.shutdown-grace", Duration.ofSeconds(10));
        for (Leaders.Definition leader : leaders) {
            entries.add(new Entry(leader));
        }
    }

    /** Whether leaders run here: false in the test profile unless marlin.leaders.enabled is true. */
    public boolean enabled() {
        return enabled;
    }

    @Override
    public void onStart() {
        if (!enabled) {
            LOG.log(System.Logger.Level.INFO, "Leaders are off (" + entries.size() + "): set marlin.leaders.enabled: true to"
                + " run them here.");
            return;
        }
        for (Entry entry : entries) {
            entry.state = "waiting";
            entry.loop = Thread.ofVirtual().name("leader-loop-" + entry.leader.name()).start(() -> loop(entry));
        }
    }

    @Override
    public void onStop() {
        stopped = true;
        for (Entry entry : entries) {
            Thread loop = entry.loop;
            if (loop != null) {
                loop.interrupt();
            }
        }
        long deadline = System.nanoTime() + grace.toNanos();
        for (Entry entry : entries) {
            Thread loop = entry.loop;
            long left = deadline - System.nanoTime();
            try {
                if (loop != null && left > 0) {
                    loop.join(Duration.ofNanos(left));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void loop(Entry entry) {
        Duration lease = entry.leader.lease();
        long poll = Math.clamp(lease.toMillis() / 3, 100, 5_000);
        long pause = 0;
        long failurePause = 1_000;
        while (!stopped) {
            if (pause > 0 && !sleep(pause)) {
                break;
            }
            Optional<Lock> lock;
            try {
                lock = locks.tryAcquire(entry.leader.name(), lease);
            } catch (RuntimeException e) {
                entry.lastError = "Couldn't reach the lock store: " + e.getMessage();
                LOG.log(System.Logger.Level.WARNING, "Leader " + entry.leader.name() + " couldn't try its lock: " + e.getMessage()
                    + ". Trying again; check the " + locks.store().getClass().getSimpleName() + "'s connection.");
                pause = failurePause;
                failurePause = Math.min(failurePause * 2, LONGEST_PAUSE_MS);
                continue;
            }
            if (lock.isEmpty()) {
                pause = poll;
                continue;
            }
            End end = lead(entry, lock.get(), poll);
            if (end == End.STOPPED) {
                break;
            }
            if (end == End.THREW) {
                pause = failurePause;
                failurePause = Math.min(failurePause * 2, LONGEST_PAUSE_MS);
            } else {
                pause = poll;
                failurePause = 1_000;
            }
        }
        entry.state = "stopped";
    }

    private End lead(Entry entry, Lock lock, long poll) {
        String name = entry.leader.name();
        entry.state = "leading";
        entry.since = Instant.now();
        entry.terms++;
        LOG.log(System.Logger.Level.INFO, "This instance leads " + name + " (token " + lock.token() + ").");
        Throwable[] failure = new Throwable[1];
        Thread work = Thread.ofVirtual().name("leader-" + name).start(() -> {
            try {
                entry.leader.task().run();
            } catch (Throwable e) {
                failure[0] = e;
            }
        });
        entry.work = work;
        try {
            while (true) {
                boolean done;
                try {
                    done = work.join(Duration.ofMillis(poll));
                } catch (InterruptedException e) {
                    // The app is stopping.
                    finish(work, name, "the app is stopping");
                    return End.STOPPED;
                }
                if (done) {
                    break;
                }
                if (stopped) {
                    finish(work, name, "the app is stopping");
                    return End.STOPPED;
                }
                if (!lock.isHeld()) {
                    LOG.log(System.Logger.Level.WARNING, "This instance lost " + name + " (token " + lock.token() + "), so its"
                        + " leader method was interrupted; another instance may lead now.");
                    finish(work, name, "the lock was lost");
                    return End.LOST;
                }
            }
            if (failure[0] != null && !(stopped && failure[0] instanceof InterruptedException)) {
                entry.lastError = failure[0].toString();
                LOG.log(System.Logger.Level.ERROR, "Leader " + name + " (" + entry.leader.source() + ") threw, so it released"
                    + " the lock; any instance may lead again shortly: " + failure[0], failure[0]);
                return End.THREW;
            }
            LOG.log(System.Logger.Level.INFO, "Leader " + name + " returned, so it released the lock.");
            return stopped ? End.STOPPED : End.RETURNED;
        } finally {
            entry.work = null;
            lock.close();
            if (!stopped) {
                entry.state = "waiting";
            }
        }
    }

    /** Interrupts the leader's work and waits for it; a method that ignores interrupts is waited for in full. */
    private void finish(Thread work, String name, String why) {
        work.interrupt();
        boolean interrupted = false;
        try {
            if (!work.join(grace)) {
                LOG.log(System.Logger.Level.WARNING, "Leader " + name + " was interrupted because " + why + ", but it's still"
                    + " running after " + grace.toSeconds() + "s. Leave the work when Thread.currentThread().isInterrupted(),"
                    + " or another instance's leader runs alongside it.");
                if (!stopped) {
                    work.join();
                }
            }
        } catch (InterruptedException e) {
            interrupted = true;
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            return false;
        }
    }

    /** Each leader, its state here and who holds its lock, for the Dev UI. */
    public List<Map<String, Object>> status() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Entry e : entries) {
            Map<String, Object> leader = new LinkedHashMap<>();
            leader.put("name", e.leader.name());
            leader.put("source", e.leader.source());
            leader.put("leaseMs", e.leader.lease().toMillis());
            leader.put("state", e.state);
            leader.put("since", "leading".equals(e.state) && e.since != null ? e.since.toString() : null);
            leader.put("terms", e.terms);
            leader.put("lastError", e.lastError);
            leader.put("holder", holder(e.leader.name()));
            out.add(leader);
        }
        return out;
    }

    /** The lock's holder as a map, null when free; and the error when the store can't be read. */
    Map<String, Object> holder(String name) {
        try {
            return locks.holder(name).map(this::describe).orElse(null);
        } catch (RuntimeException ex) {
            return Map.of("error", String.valueOf(ex.getMessage()));
        }
    }

    Map<String, Object> describe(LockHolder h) {
        Map<String, Object> holder = new LinkedHashMap<>();
        holder.put("instance", h.instance());
        holder.put("here", h.instance().equals(locks.instance()));
        holder.put("token", h.token());
        holder.put("leaseLeftMs", h.leaseLeftMs());
        return holder;
    }
}

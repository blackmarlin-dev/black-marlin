package dev.blackmarlin.queue;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Jobs in this process's memory. For development, tests and single-instance apps whose jobs may
 * be lost on restart: they're gone when the app stops, and each instance has its own queues.
 */
public final class InMemoryQueueStore implements QueueStore {

    private static final class Job {
        final String id;
        final String payload;
        final int priority;
        final int maxAttempts;
        final String backoff;
        final Instant addedAt;
        final String trace;
        State state;
        int attempts;
        long seq;
        Instant runAt;
        Instant lockedUntil;
        String owner;
        Instant finishedAt;
        String error;

        Job(QueueStore.NewJob j) {
            this.id = j.id();
            this.payload = j.payload();
            this.priority = j.priority();
            this.maxAttempts = j.maxAttempts();
            this.backoff = j.backoff();
            this.addedAt = j.addedAt();
            this.trace = j.trace();
            this.runAt = j.runAt();
        }

        View view() {
            return new View(id, state, payload, priority, attempts, maxAttempts, addedAt, runAt, finishedAt, error);
        }
    }

    private static final class Queue {
        final Map<String, Job> jobs = new HashMap<>();
        final TreeSet<Job> waiting = new TreeSet<>(Comparator.<Job>comparingInt(j -> -j.priority).thenComparingLong(j -> j.seq));
        final TreeSet<Job> delayed = new TreeSet<>(Comparator.<Job, Instant>comparing(j -> j.runAt).thenComparingLong(j -> j.seq));
        final Map<String, Job> active = new HashMap<>();
        final Deque<Job> completed = new ArrayDeque<>();
        final Deque<Job> failed = new ArrayDeque<>();
        long seq;

        void schedule(Job job, Instant now) {
            job.seq = ++seq;
            job.owner = null;
            job.lockedUntil = null;
            if (job.runAt.isAfter(now)) {
                job.state = State.DELAYED;
                delayed.add(job);
            } else {
                job.state = State.WAITING;
                waiting.add(job);
            }
        }

        void promote(Instant now) {
            while (!delayed.isEmpty() && !delayed.first().runAt.isAfter(now)) {
                Job job = delayed.pollFirst();
                job.state = State.WAITING;
                job.seq = ++seq;
                waiting.add(job);
            }
        }

        Job held(String id, String owner) {
            Job job = active.get(id);
            return job != null && owner.equals(job.owner) ? job : null;
        }

        void finish(Job job, State state, Instant now, String error) {
            active.remove(job.id);
            job.state = state;
            job.owner = null;
            job.lockedUntil = null;
            job.finishedAt = now;
            job.error = error;
            (state == State.COMPLETED ? completed : failed).addFirst(job);
        }
    }

    private final Map<String, Queue> queues = new ConcurrentHashMap<>();

    private Queue queue(String name) {
        return queues.computeIfAbsent(name, n -> new Queue());
    }

    @Override
    public boolean add(NewJob j) {
        Queue q = queue(j.queue());
        synchronized (q) {
            if (q.jobs.containsKey(j.id())) {
                return false;
            }
            Job job = new Job(j);
            q.jobs.put(job.id, job);
            q.schedule(job, j.addedAt());
            return true;
        }
    }

    @Override
    public Optional<Claimed> claim(String name, Instant now, Instant lockedUntil, String owner) {
        Queue q = queue(name);
        synchronized (q) {
            q.promote(now);
            Job job = q.waiting.pollFirst();
            if (job == null) {
                return Optional.empty();
            }
            job.state = State.ACTIVE;
            job.attempts++;
            job.owner = owner;
            job.lockedUntil = lockedUntil;
            q.active.put(job.id, job);
            return Optional.of(new Claimed(name, job.id, job.payload, job.attempts, job.maxAttempts, job.backoff, job.addedAt,
                job.trace));
        }
    }

    @Override
    public void extend(String name, Collection<String> ids, Instant lockedUntil, String owner) {
        Queue q = queue(name);
        synchronized (q) {
            for (String id : ids) {
                Job job = q.held(id, owner);
                if (job != null) {
                    job.lockedUntil = lockedUntil;
                }
            }
        }
    }

    @Override
    public boolean complete(String name, String id, String owner, Instant now) {
        Queue q = queue(name);
        synchronized (q) {
            Job job = q.held(id, owner);
            if (job == null) {
                return false;
            }
            q.finish(job, State.COMPLETED, now, null);
            return true;
        }
    }

    @Override
    public boolean release(String name, String id, String owner, Instant runAt, Instant now, String error) {
        Queue q = queue(name);
        synchronized (q) {
            Job job = q.held(id, owner);
            if (job == null) {
                return false;
            }
            q.active.remove(id);
            job.runAt = runAt;
            job.error = error;
            q.schedule(job, now);
            return true;
        }
    }

    @Override
    public boolean fail(String name, String id, String owner, Instant now, String error) {
        Queue q = queue(name);
        synchronized (q) {
            Job job = q.held(id, owner);
            if (job == null) {
                return false;
            }
            q.finish(job, State.FAILED, now, error);
            return true;
        }
    }

    @Override
    public int reclaim(String name, Instant now, String error) {
        Queue q = queue(name);
        synchronized (q) {
            int n = 0;
            for (Iterator<Job> it = q.active.values().iterator(); it.hasNext(); ) {
                Job job = it.next();
                if (job.lockedUntil.isBefore(now)) {
                    it.remove();
                    n++;
                    if (job.attempts >= job.maxAttempts) {
                        job.state = State.FAILED;
                        job.owner = null;
                        job.finishedAt = now;
                        job.error = error;
                        q.failed.addFirst(job);
                    } else {
                        job.runAt = now;
                        job.error = error;
                        q.schedule(job, now);
                    }
                }
            }
            return n;
        }
    }

    @Override
    public void trim(String name, int keepCompleted, int keepFailed) {
        Queue q = queue(name);
        synchronized (q) {
            while (q.completed.size() > keepCompleted) {
                q.jobs.remove(q.completed.removeLast().id);
            }
            while (q.failed.size() > keepFailed) {
                q.jobs.remove(q.failed.removeLast().id);
            }
        }
    }

    @Override
    public Map<State, Long> counts(String name, Instant now) {
        Queue q = queue(name);
        synchronized (q) {
            q.promote(now);
            Map<State, Long> out = new EnumMap<>(State.class);
            out.put(State.WAITING, (long) q.waiting.size());
            out.put(State.DELAYED, (long) q.delayed.size());
            out.put(State.ACTIVE, (long) q.active.size());
            out.put(State.COMPLETED, (long) q.completed.size());
            out.put(State.FAILED, (long) q.failed.size());
            return out;
        }
    }

    @Override
    public List<View> list(String name, State state, int limit, Instant now) {
        Queue q = queue(name);
        synchronized (q) {
            q.promote(now);
            Collection<Job> jobs = switch (state) {
                case WAITING -> q.waiting;
                case DELAYED -> q.delayed;
                case ACTIVE -> q.active.values().stream().sorted(Comparator.comparing(j -> j.lockedUntil)).toList();
                case COMPLETED -> q.completed;
                case FAILED -> q.failed;
            };
            List<View> out = new ArrayList<>();
            for (Job job : jobs) {
                if (out.size() == limit) {
                    break;
                }
                out.add(job.view());
            }
            return out;
        }
    }

    @Override
    public boolean requeue(String name, String id, Instant now) {
        Queue q = queue(name);
        synchronized (q) {
            Job job = q.jobs.get(id);
            if (job == null || job.state != State.FAILED) {
                return false;
            }
            q.failed.remove(job);
            job.attempts = 0;
            job.finishedAt = null;
            job.error = null;
            job.runAt = now;
            q.schedule(job, now);
            return true;
        }
    }

    @Override
    public boolean remove(String name, String id) {
        Queue q = queue(name);
        synchronized (q) {
            Job job = q.jobs.remove(id);
            if (job == null) {
                return false;
            }
            switch (job.state) {
                case WAITING -> q.waiting.remove(job);
                case DELAYED -> q.delayed.remove(job);
                case ACTIVE -> q.active.remove(id);
                case COMPLETED -> q.completed.remove(job);
                case FAILED -> q.failed.remove(job);
            }
            return true;
        }
    }
}

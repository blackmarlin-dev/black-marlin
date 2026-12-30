package dev.blackmarlin.firebase;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/**
 * Sends push messages through Firebase Cloud Messaging's HTTP v1 API, to a device token, a topic,
 * a condition, or every device an account registered.
 *
 * <pre>{@code
 * @Provides
 * static Push push(Config config, Db db, Queues queues) {
 *     return Push.builder().fromConfig(config)
 *         .tokens(new DatabasePushTokens(db))
 *         .queues(queues)
 *         .build();
 * }
 * }</pre>
 *
 * <p>{@link #send} and {@link #sendToAccount} wait for FCM's answer. With marlin-queue,
 * {@link #queue} and {@link #queueToAccount} return at once and send from the {@code marlin.push}
 * queue: when FCM is busy or down (429 or 5xx), the message is sent again after FCM's
 * {@code Retry-After}, or a growing wait, up to five times. A token FCM says no longer reaches a
 * device is deleted. Sending needs credentials ({@link FirebaseCredentials}).
 */
public final class Push {

    static final String FCM = "https://fcm.googleapis.com";
    static final String IID = "https://iid.googleapis.com";
    /** The queue {@link #queue} sends through. */
    public static final String QUEUE = "marlin.push";
    static final int ATTEMPTS = 5;

    /** A queued message: to the account's devices, or to the message's own target. */
    public record PushJob(String accountId, PushMessage message, int attempt) {
    }

    /** What a topic change did: how many tokens it applied to, and the tokens it didn't, with FCM's reason. */
    public record TopicResult(int succeeded, Map<String, String> failed) {
    }

    private final FirebaseCredentials credentials;
    private final HttpClient http;
    private final PushTokens tokens;
    private final Clock clock;
    private final int concurrency;
    private final URI send;
    private final String iid;
    private final dev.blackmarlin.queue.Queue<PushJob> queue;
    private final FakeFirebase fake;
    final FirebaseActivity activity;

    private Push(Builder b) {
        this.credentials = b.credentials;
        this.http = b.http != null ? b.http : HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        this.tokens = b.tokens;
        this.clock = b.clock;
        this.concurrency = b.concurrency;
        this.send = URI.create(b.fcm + "/v1/projects/" + b.projectId + "/messages:send");
        this.iid = b.iid;
        this.fake = b.fake;
        this.activity = new FirebaseActivity(b.clock);
        this.queue = b.queues == null ? null : queue(b.queues);
    }

    private dev.blackmarlin.queue.Queue<PushJob> queue(Object queues) {
        dev.blackmarlin.queue.Queues q = (dev.blackmarlin.queue.Queues) queues;
        q.worker(QUEUE, PushJob.class, (job, attempt) -> work(job), "marlin-firebase (Push)", 4);
        return q.of(QUEUE, PushJob.class);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Where the app keeps its accounts' tokens, or null without one. */
    public PushTokens tokens() {
        return tokens;
    }

    /** Sends one message to its token, topic or condition, and returns FCM's answer. */
    public PushResult send(PushMessage message) {
        if (message.token() == null && message.topic() == null && message.condition() == null) {
            throw new IllegalArgumentException("This push message has no target: give it a token, a topic or a condition,"
                + " or send it with sendToAccount(accountId, message).");
        }
        PushResult result = deliver(message);
        record(result);
        return result;
    }

    /** Sends the message to each token, several at once, and returns the answers in the same order. */
    public List<PushResult> sendAll(List<String> deviceTokens, PushMessage message) {
        Semaphore slots = new Semaphore(concurrency);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<PushResult>> answers = new ArrayList<>();
            for (String token : deviceTokens) {
                answers.add(pool.submit(() -> {
                    slots.acquire();
                    try {
                        return send(message.toToken(token));
                    } finally {
                        slots.release();
                    }
                }));
            }
            List<PushResult> results = new ArrayList<>();
            for (Future<PushResult> answer : answers) {
                try {
                    results.add(answer.get());
                } catch (java.util.concurrent.ExecutionException e) {
                    throw new IllegalStateException("Sending a push message failed: " + e.getCause().getMessage(), e.getCause());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while sending push messages", e);
                }
            }
            return results;
        }
    }

    /** Sends the message to every device the account registered; an account without any gets none. */
    public List<PushResult> sendToAccount(String accountId, PushMessage message) {
        if (tokens == null) {
            throw new IllegalStateException("Push.sendToAccount needs the accounts' tokens: build Push with"
                + " tokens(new DatabasePushTokens(db)), as `marlin add firebase` writes it.");
        }
        return sendAll(tokens.forAccount(accountId).stream().map(PushTokens.PushToken::token).toList(), message);
    }

    /** Queues the message for its token, topic or condition, and returns the job's id. */
    public String queue(PushMessage message) {
        return queued().add(new PushJob(null, message, 1));
    }

    /** Queues the message for every device the account has when it's sent, and returns the job's id. */
    public String queueToAccount(String accountId, PushMessage message) {
        return queued().add(new PushJob(accountId, message, 1));
    }

    private dev.blackmarlin.queue.Queue<PushJob> queued() {
        if (queue == null) {
            throw new IllegalStateException("Push.queue sends through marlin-queue, but this Push has no Queues. Build it"
                + " with queues(queues) (`marlin add queue` first), or call send(...) to wait for FCM.");
        }
        return queue;
    }

    /** One queued job: sent, and what FCM couldn't take now queued again for later. */
    void work(PushJob job) {
        List<String> targets = new ArrayList<>();
        List<PushResult> results;
        if (job.accountId() != null) {
            List<String> deviceTokens = tokens == null ? List.of()
                : tokens.forAccount(job.accountId()).stream().map(PushTokens.PushToken::token).toList();
            targets.addAll(deviceTokens);
            results = sendAll(deviceTokens, job.message());
        } else {
            targets.add(job.message().token());
            results = List.of(send(job.message()));
        }
        for (int i = 0; i < results.size(); i++) {
            if (results.get(i) instanceof PushResult.Failed failed && failed.retryable() && job.attempt() < ATTEMPTS) {
                PushMessage again = targets.get(i) == null ? job.message() : job.message().toToken(targets.get(i));
                Duration wait = failed.retryAfter() != null ? failed.retryAfter()
                    : Duration.ofSeconds(10L << Math.min(job.attempt() - 1, 10));
                queue.job(new PushJob(null, again, job.attempt() + 1)).delay(wait).add();
            }
        }
        if (job.accountId() == null && results.getFirst() instanceof PushResult.Failed failed && !failed.retryable()) {
            throw new dev.blackmarlin.queue.PermanentFailure("FCM refused the push message to " + failed.target() + ": "
                + failed.code() + ", " + failed.message());
        }
    }

    private PushResult deliver(PushMessage message) {
        String target = message.target();
        if (fake != null) {
            PushResult result = fake.deliver(message);
            if (result instanceof PushResult.Unregistered && tokens != null) {
                tokens.remove(message.token());
            }
            return result;
        }
        String token;
        try {
            token = credentials.accessToken();
        } catch (HttpStatusException e) {
            return new PushResult.Failed(target, e.status(), "NO_ACCESS_TOKEN", e.getMessage(), null);
        }
        HttpResponse<String> response;
        try {
            response = http.send(HttpRequest.newBuilder(send).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(message.fcm(clock.instant())))).build(),
                HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            return new PushResult.Failed(target, 0, "UNREACHABLE", "FCM can't be reached: " + e.getMessage(), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new PushResult.Failed(target, 0, "INTERRUPTED", "interrupted", null);
        }
        if (response.statusCode() == 200) {
            return new PushResult.Sent(target, Json.parse(response.body()) instanceof Map<?, ?> body
                && body.get("name") instanceof String name ? name : "");
        }
        Error error = Error.of(response.body());
        if (message.token() != null && error.tokenGone()) {
            if (tokens != null) {
                tokens.remove(message.token());
            }
            return new PushResult.Unregistered(target);
        }
        return new PushResult.Failed(target, response.statusCode(), error.code(), error.message(),
            retryAfter(response.headers().firstValue("Retry-After").orElse(null)));
    }

    /** FCM's error: its code from the details, or the status, and its message. */
    private record Error(String code, String message) {
        static Error of(String body) {
            try {
                if (Json.parse(body) instanceof Map<?, ?> map && map.get("error") instanceof Map<?, ?> error) {
                    String code = error.get("status") instanceof String s ? s : "UNKNOWN";
                    if (error.get("details") instanceof List<?> details) {
                        for (Object detail : details) {
                            if (detail instanceof Map<?, ?> d && d.get("errorCode") instanceof String c) {
                                code = c;
                            }
                        }
                    }
                    return new Error(code, error.get("message") instanceof String m ? m : "");
                }
            } catch (RuntimeException ignored) {
                // not JSON: say what came back
            }
            return new Error("UNKNOWN", body.length() > 200 ? body.substring(0, 200) : body);
        }

        /** The token no longer reaches a device, isn't a token, or belongs to another project. */
        boolean tokenGone() {
            return code.equals("UNREGISTERED") || code.equals("SENDER_ID_MISMATCH")
                || code.equals("INVALID_ARGUMENT") && message.toLowerCase(java.util.Locale.ROOT).contains("registration token");
        }
    }

    private static Duration retryAfter(String header) {
        if (header == null) {
            return null;
        }
        try {
            return Duration.ofSeconds(Long.parseLong(header.trim()));
        } catch (NumberFormatException e) {
            return null;                              // an HTTP date: the growing wait is used instead
        }
    }

    private void record(PushResult result) {
        switch (result) {
            case PushResult.Sent sent -> activity.ok("push", sent.target());
            case PushResult.Unregistered gone -> activity.failed("push", gone.target(),
                "The token no longer reaches a device, so it was deleted.");
            case PushResult.Failed failed -> activity.failed("push", failed.target(),
                (failed.status() == 0 ? "" : failed.status() + " ") + failed.code() + ": " + failed.message());
        }
    }

    /** Subscribes the tokens to a topic, so messages to the topic reach their devices. */
    public TopicResult subscribe(String topic, List<String> deviceTokens) {
        return topics("batchAdd", topic, deviceTokens);
    }

    /** Unsubscribes the tokens from a topic. */
    public TopicResult unsubscribe(String topic, List<String> deviceTokens) {
        return topics("batchRemove", topic, deviceTokens);
    }

    private TopicResult topics(String action, String topic, List<String> deviceTokens) {
        if (topic == null || !topic.matches("[a-zA-Z0-9\\-_.~%]+")) {
            throw new IllegalArgumentException("A topic name uses letters, digits and -_.~% only, without /topics/, not "
                + topic + ".");
        }
        if (fake != null) {
            return fake.topics(action.equals("batchAdd"), topic, deviceTokens);
        }
        int succeeded = 0;
        Map<String, String> failed = new java.util.LinkedHashMap<>();
        for (int from = 0; from < deviceTokens.size(); from += 1000) {
            List<String> chunk = deviceTokens.subList(from, Math.min(from + 1000, deviceTokens.size()));
            HttpResponse<String> response;
            try {
                response = http.send(HttpRequest.newBuilder(URI.create(iid + "/iid/v1:" + action))
                    .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + credentials.accessToken())
                    .header("access_token_auth", "true").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(Map.of("to", "/topics/" + topic,
                        "registration_tokens", chunk)))).build(), HttpResponse.BodyHandlers.ofString());
            } catch (IOException e) {
                throw new HttpStatusException(503, "Can't change topic " + topic + " at FCM: " + e.getMessage() + ".");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while changing topic " + topic, e);
            }
            if (response.statusCode() != 200) {
                throw new HttpStatusException(503, "Can't change topic " + topic + " at FCM: it answered "
                    + response.statusCode() + ".");
            }
            List<?> results = Json.parse(response.body()) instanceof Map<?, ?> body && body.get("results") instanceof List<?> r
                ? r : List.of();
            for (int i = 0; i < chunk.size(); i++) {
                Object error = i < results.size() && results.get(i) instanceof Map<?, ?> m ? m.get("error") : null;
                if (error == null) {
                    succeeded++;
                } else {
                    failed.put(chunk.get(i), error.toString());
                }
            }
        }
        return new TopicResult(succeeded, failed);
    }

    public static final class Builder {
        private String projectId;
        private FirebaseCredentials credentials;
        private PushTokens tokens;
        private Object queues;
        private HttpClient http;
        private Clock clock = Clock.systemUTC();
        private int concurrency = 16;
        private String fcm = FCM;
        private String iid = IID;
        private FakeFirebase fake;

        private Builder() {
        }

        /** For {@link FakeFirebase#push()}: messages go to the fake, and no credentials are needed. */
        Builder fake(FakeFirebase fake) {
            this.fake = fake;
            return this;
        }

        public Builder projectId(String projectId) {
            this.projectId = projectId;
            return this;
        }

        public Builder credentials(FirebaseCredentials credentials) {
            this.credentials = credentials;
            return this;
        }

        /** Where accounts' tokens are kept, for {@link #sendToAccount}; tokens FCM says are gone are deleted there. */
        public Builder tokens(PushTokens tokens) {
            this.tokens = tokens;
            return this;
        }

        /** Send {@link #queue}d messages through marlin-queue, with retries. */
        public Builder queues(dev.blackmarlin.queue.Queues queues) {
            this.queues = queues;
            return this;
        }

        /** How many messages one {@link #sendAll} sends at once. Default 16. */
        public Builder concurrency(int concurrency) {
            this.concurrency = concurrency;
            return this;
        }

        public Builder httpClient(HttpClient client) {
            this.http = client;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /** Where FCM and the topics API are, for tests. */
        public Builder api(String fcm, String iid) {
            this.fcm = fcm;
            this.iid = iid;
            return this;
        }

        /**
         * Reads {@code marlin.firebase.project-id}, the credentials as
         * {@link FirebaseCredentials#fromConfig}, and {@code marlin.firebase.push.concurrency}.
         */
        public Builder fromConfig(Config config) {
            config.get("marlin.firebase.project-id").filter(v -> !v.isBlank()).ifPresent(this::projectId);
            credentials = FirebaseCredentials.fromConfig(config);
            concurrency = config.getInt("marlin.firebase.push.concurrency", concurrency);
            return this;
        }

        public Push build() {
            if (projectId == null || projectId.isBlank()) {
                throw new IllegalStateException("Push needs the Firebase project id: set marlin.firebase.project-id.");
            }
            if (credentials == null && fake == null) {
                throw new IllegalStateException("Push sends through FCM and needs credentials: set FIREBASE_CREDENTIALS to"
                    + " a service account key, or run on Google Cloud.");
            }
            if (concurrency < 1) {
                throw new IllegalStateException("marlin.firebase.push.concurrency is at least 1, not " + concurrency + ".");
            }
            return new Push(this);
        }
    }
}

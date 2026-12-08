package dev.rail8.bench;

import io.vertx.core.json.JsonObject;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Admin requests sent to a node while its messages are measured, closed loop from as many virtual threads as the node's access
 * pool has connections, so every request waits for that pool as a busy installation's would. A caller's state alternates
 * {@code GET /admin/me} (200; its statement reads no protected mark) and {@code POST /admin/me/logout} with the caller's token
 * (403 {@code session-required} once the statement read the marks too); {@code counts} sends {@code GET
 * /admin/message-status-counts} over the run's messages (from an hour before the load starts to a day after) as the
 * {@code whole} caller, all at once. Each request's latency is kept.
 */
final class AdminLoad {

    /** The states: {@code off} (no admin request), each caller of {@link AccessCallers}, and {@code counts}. */
    static final List<String> STATES = states();

    /** The threads that send: the node's access pool's connections. */
    static final int SENDERS = 2;

    private final AtomicBoolean running = new AtomicBoolean(true);
    /** The most requests one load sends: it stops sending at this many. */
    static final int MAX_REQUESTS = 1_000_000;

    private final LatencyStats latency = new LatencyStats(MAX_REQUESTS);
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger unexpected = new AtomicInteger();
    private final AtomicReference<String> first = new AtomicReference<>();
    private final List<Thread> senders = new ArrayList<>();
    private final String state;

    private AdminLoad(String state) {
        this.state = state;
    }

    private static List<String> states() {
        List<String> states = new ArrayList<>(List.of("off"));
        states.addAll(AccessCallers.NAMES);
        states.add("counts");
        return List.copyOf(states);
    }

    /** {@code state} checked against {@link #STATES}. */
    static String state(String state) {
        if (!STATES.contains(state)) throw new IllegalArgumentException("--admin-load must be one of " + STATES + ", was '" + state + "'");
        return state;
    }

    /** The load of {@code state} on the admin API at 127.0.0.1:{@code port}, with the callers' {@code tokens}, sending from now. */
    static AdminLoad start(String state, int port, Map<String, String> tokens) {
        AdminLoad load = new AdminLoad(state);
        if (state.equals("off")) return load;
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        String base = "http://127.0.0.1:" + port;
        Instant now = Instant.now();
        String counts = base + "/admin/message-status-counts?from=" + now.minus(Duration.ofHours(1)) + "&to=" + now.plus(Duration.ofDays(1));
        for (int s = 0; s < SENDERS; s++) {
            load.senders.add(Thread.ofVirtual().name("node-bench-admin-" + s).start(() -> {
                boolean change = false;
                while (load.running.get()) {
                    HttpRequest request;
                    int expected;
                    if (state.equals("counts")) {
                        request = get(counts, tokens.get("whole"));
                        expected = 200;
                    } else if (change) {
                        request = HttpRequest.newBuilder(URI.create(base + "/admin/me/logout")).header("Authorization", "Bearer " + tokens.get(state))
                                .POST(HttpRequest.BodyPublishers.noBody()).build();
                        expected = 403;
                    } else {
                        request = get(base + "/admin/me", tokens.get(state));
                        expected = 200;
                    }
                    change = !change;
                    load.send(client, request, expected);
                }
            }));
        }
        return load;
    }

    private static HttpRequest get(String uri, String token) {
        return HttpRequest.newBuilder(URI.create(uri)).header("Authorization", "Bearer " + token).GET().build();
    }

    private void send(HttpClient client, HttpRequest request, int expected) {
        long t0 = System.nanoTime();
        try {
            HttpResponse<String> answer = client.send(request, HttpResponse.BodyHandlers.ofString());
            synchronized (latency) {
                if (requests.get() >= MAX_REQUESTS) {
                    running.set(false);
                    return;
                }
                latency.record(System.nanoTime() - t0);
                requests.incrementAndGet();
            }
            if (answer.statusCode() != expected) {
                unexpected.incrementAndGet();
                first.compareAndSet(null, request.method() + " " + request.uri().getPath() + ": " + answer.statusCode() + " " + answer.body());
            }
        } catch (IOException failed) {
            unexpected.incrementAndGet();
            first.compareAndSet(null, request.uri().getPath() + ": " + failed);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            running.set(false);
        }
    }

    /**
     * Stops sending, waits for the requests in flight, and gives what was sent: {@code state}, {@code requests}, {@code unexpected}
     * (an answer of another status, or no answer), {@code firstUnexpected}, and the latency's {@code p50Ms}, {@code p99Ms} and
     * {@code maxMs}.
     */
    JsonObject stop() throws InterruptedException {
        running.set(false);
        for (Thread t : senders) t.join();
        JsonObject json = new JsonObject().put("state", state).put("requests", requests.get()).put("unexpected", unexpected.get())
                .put("firstUnexpected", first.get());
        if (requests.get() > 0) {
            json.put("p50Ms", latency.percentileMillis(50)).put("p99Ms", latency.percentileMillis(99)).put("maxMs", latency.maxMillis());
        }
        return json;
    }

    /** Whether every request was answered as expected. */
    boolean clean() {
        return unexpected.get() == 0;
    }
}

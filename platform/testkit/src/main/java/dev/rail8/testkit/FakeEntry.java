package dev.rail8.testkit;

import dev.rail8.api.Ack;
import dev.rail8.api.Entry;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Presented;
import dev.rail8.api.Refused;
import dev.rail8.api.plugin.HttpIngress;
import io.vertx.core.Future;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * An entry for the tests of a component and of the code around it, built with {@link Entry#of}: it admits a caller as a
 * system or refuses it with a reason, by script, as the node's entry would. The script is the decisions queued with
 * {@link #thenAdmit} and {@link #thenRefuse}, taken one per entered message in order, then the default ({@link #admitting} or
 * {@link #refusing}; admitting as {@value #SYSTEM} at first).
 *
 * <p>It records every {@link Presented} it was handed and every envelope a handler it gave delivered. A handler it gave takes
 * one envelope of its flow, once: it fails with an {@link IllegalArgumentException} for another flow's and with an
 * {@link IllegalStateException} when applied again, counted in {@link #secondApplies()}. It hands each envelope to the flow's
 * handler as the adapter delivered it, so an adapter's test over it sees whatever proof the adapter passes on.
 *
 * @since 0.4
 */
public final class FakeEntry {

    /** The system a fresh fake admits every caller as. */
    public static final String SYSTEM = "contract";

    /** What the entry decides for one message: admit as a system, or refuse. */
    public sealed interface Decision {
        /** Admits the caller as {@code system}. */
        record Admit(String system) implements Decision {
            public Admit { Objects.requireNonNull(system, "system"); }
        }

        /** Refuses the caller for {@code reason}; a refusal that waits says to try again after a second. */
        record Refuse(Refused.Reason reason) implements Decision {
            public Refuse { Objects.requireNonNull(reason, "reason"); }
        }
    }

    private final ConcurrentLinkedDeque<Decision> script = new ConcurrentLinkedDeque<>();
    private volatile Decision otherwise = new Decision.Admit(SYSTEM);
    private final List<Presented> presented = new CopyOnWriteArrayList<>();
    private final List<Envelope> delivered = new CopyOnWriteArrayList<>();
    private final List<String> admitted = new CopyOnWriteArrayList<>();
    private final AtomicInteger refused = new AtomicInteger();
    private final AtomicInteger secondApplies = new AtomicInteger();

    /** From now on, a caller with no decision queued is admitted as {@code system}. */
    public FakeEntry admitting(String system) {
        otherwise = new Decision.Admit(system);
        return this;
    }

    /** From now on, a caller with no decision queued is refused for {@code reason}. */
    public FakeEntry refusing(Refused.Reason reason) {
        otherwise = new Decision.Refuse(reason);
        return this;
    }

    /** The next caller with no decision before it is admitted as {@code system}. */
    public FakeEntry thenAdmit(String system) {
        script.addLast(new Decision.Admit(system));
        return this;
    }

    /** The next caller with no decision before it is refused for {@code reason}. */
    public FakeEntry thenRefuse(Refused.Reason reason) {
        script.addLast(new Decision.Refuse(reason));
        return this;
    }

    /** An entry of the flow {@code flow} whose admitted messages reach {@code handler}, as the node's would reach the flow. */
    public Entry entry(String flow, Function<Envelope, Future<Ack>> handler) {
        Objects.requireNonNull(flow, "flow");
        Objects.requireNonNull(handler, "handler");
        return Entry.of(p -> {
            presented.add(Objects.requireNonNull(p, "presented"));
            Decision decision = Optional.ofNullable(script.pollFirst()).orElse(otherwise);
            return switch (decision) {
                case Decision.Refuse(Refused.Reason reason) -> {
                    refused.incrementAndGet();
                    boolean waits = reason == Refused.Reason.TOO_MANY || reason == Refused.Reason.BUSY;
                    yield Future.failedFuture(new Refused(reason, waits ? Optional.of(Duration.ofSeconds(1)) : Optional.empty()));
                }
                case Decision.Admit(String system) -> {
                    admitted.add(system);
                    yield Future.succeededFuture(once(flow, handler));
                }
            };
        });
    }

    private Function<Envelope, Future<Ack>> once(String flow, Function<Envelope, Future<Ack>> handler) {
        AtomicBoolean applied = new AtomicBoolean();
        return e -> {
            if (!flow.equals(e.flow())) return Future.failedFuture(new IllegalArgumentException("an envelope of flow '" + e.flow() + "' entered flow '" + flow + "'"));
            if (!applied.compareAndSet(false, true)) {
                secondApplies.incrementAndGet();
                return Future.failedFuture(new IllegalStateException("the handler of one message of flow '" + flow + "' was applied twice"));
            }
            delivered.add(e);
            return handler.apply(e);
        };
    }

    /**
     * What a caller whose request carries {@code headers} presents, as the node's HTTP port reads a request's head, a name in
     * any case: {@code authorization} ({@code Basic} or {@code Bearer}), then {@code x-api-key}; a value that cannot be read,
     * or a name given more than once, presents an empty user and password, or an empty token or key. The answer's via is
     * {@code via} with the sender choice of the one {@code rail8-sender}, none when there is none or more. For a mock that
     * stands in for an adapter on that port.
     */
    public static Presented presented(Headers headers, Presented.Via via) {
        List<String> sender = header(headers, "rail8-sender");
        Presented.Via v = new Presented.Via(via.remote(), via.secure(), via.browser(), sender.size() == 1 ? Optional.of(sender.getFirst().strip()) : Optional.empty());
        List<String> authorizations = header(headers, "authorization");
        if (authorizations.size() > 1) return new Presented.Basic("", "", v);
        if (authorizations.size() == 1) {
            String value = authorizations.getFirst().strip();
            int space = value.indexOf(' ');
            String kind = (space < 0 ? value : value.substring(0, space)).toLowerCase(Locale.ROOT);
            String rest = space < 0 ? "" : value.substring(space + 1).strip();
            if (kind.equals("bearer")) return new Presented.Bearer(rest, v);
            if (!kind.equals("basic")) return new Presented.Bearer("", v);
            try {
                String decoded = new String(Base64.getDecoder().decode(rest), StandardCharsets.UTF_8);
                int colon = decoded.indexOf(':');
                return colon < 0 ? new Presented.Basic("", "", v) : new Presented.Basic(decoded.substring(0, colon), decoded.substring(colon + 1), v);
            } catch (IllegalArgumentException notBase64) {
                return new Presented.Basic("", "", v);
            }
        }
        List<String> keys = header(headers, "x-api-key");
        if (keys.isEmpty()) return new Presented.Nothing(v);
        return new Presented.ApiKey(keys.size() == 1 ? keys.getFirst().strip() : "", v);
    }

    /**
     * {@code headers} as the node's HTTP port hands a request's head on: without the {@link HttpIngress#PROOF_HEADERS}, in any
     * case, and with each cookie {@link HttpIngress#platformCookie} finds cut from its {@code cookie} headers, in any case. The
     * other cookies are kept, each without the spaces and tabs around it, joined with {@code "; "} into one {@code cookie}
     * (under the one name given, else {@code cookie}), and none is left when none is kept; one {@code cookie} without such a
     * cookie is left as written. Headers without any of them are returned as they are. For a mock that stands in for an
     * adapter on that port.
     *
     * @since 0.5
     */
    public static Headers head(Headers headers) {
        Map<String, String> m = new HashMap<>(headers.asMap());
        boolean changed = m.keySet().removeIf(name -> HttpIngress.PROOF_HEADERS.contains(name.toLowerCase(Locale.ROOT)));
        List<String> cookies = m.keySet().stream().filter(name -> name.equalsIgnoreCase("cookie")).sorted().toList();
        List<String> kept = new ArrayList<>();
        boolean cut = false;
        for (String name : cookies) {
            for (String pair : m.get(name).split(";")) {
                String spaced = pair.replaceAll("^[ \\t]+|[ \\t]+$", "");   // only what the UI's reading of a name also removes
                if (HttpIngress.platformCookie(pair)) cut = true;
                else if (!spaced.isEmpty()) kept.add(spaced);
            }
        }
        if (cut || cookies.size() > 1) {
            changed = true;
            cookies.forEach(m::remove);
            if (!kept.isEmpty()) m.put(cookies.size() == 1 ? cookies.getFirst() : "cookie", String.join("; ", kept));
        }
        return changed ? new Headers(m) : headers;
    }

    /** The values of the header {@code name}, in any case: one for each name it is given under. */
    private static List<String> header(Headers headers, String name) {
        List<String> values = new ArrayList<>();
        for (Map.Entry<String, String> h : headers.asMap().entrySet()) if (h.getKey().equalsIgnoreCase(name)) values.add(h.getValue());
        return values;
    }

    /** What every entered caller presented, in order. */
    public List<Presented> presented() { return List.copyOf(presented); }

    /** What the handlers this entry gave delivered, in order, as the flow got it. */
    public List<Envelope> delivered() { return List.copyOf(delivered); }

    /** The system of every admitted caller, in order. */
    public List<String> admitted() { return List.copyOf(admitted); }

    /** How many callers were refused. */
    public int refused() { return refused.get(); }

    /** How many times a handler this entry gave was applied after its first. */
    public int secondApplies() { return secondApplies.get(); }
}

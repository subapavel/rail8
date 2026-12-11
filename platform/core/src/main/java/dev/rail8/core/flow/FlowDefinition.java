package dev.rail8.core.flow;

import dev.rail8.api.Envelope;
import dev.rail8.core.pattern.SetProp;
import dev.rail8.api.StepConfig;
import dev.rail8.api.settings.Direction;
import dev.rail8.core.key.Keys;
import dev.rail8.core.node.Schedule;
import dev.rail8.core.key.Names;
import dev.rail8.core.record.RecordingPolicy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;

/**
 * A flow file as core sees it: a plain map in (the YAML as {@code rail8-schemas} parsed and validated it), a typed definition
 * out. Core does not depend on the schema module, so the parts it needs are checked again here with the same paths in the
 * messages ({@code steps[2]}); a file that passed the schema never fails here, except for a zero {@code saveTimeout} or
 * {@code timeout}, a {@code timeout} over {@link #MAX_TIMEOUT}, or a {@code language} of a {@code route}, {@code filter},
 * {@code extractKey}, {@code validate} or {@code split} that is no text or empty text, which the schema admits. {@code recording} is the flow's policy (default:
 * all, keep); a step's own {@code recording} stays in its config and overrides it in the builder. {@code saveTimeout} bounds
 * an at-least-once flow's durable save ({@code delivery.saveTimeout}, default {@link #DEFAULT_SAVE_TIMEOUT}); {@code timeout} is
 * the time each run of a message has, in any delivery mode: its deadline is the run's start plus it ({@code delivery.timeout},
 * default {@link #DEFAULT_TIMEOUT}). A body limit above the in-flight byte limit is refused, since such a body could never be
 * admitted. A {@code partitionBy} flow keeps its order through a failure: an item that failed for good is parked and stops its
 * key until an operator retries or cancels it; there is no choice to state, and a document that still sets {@code onFailure}
 * is refused with {@link #ON_FAILURE_GONE}. {@code retries} is an at-least-once flow's own schedule
 * of retries ({@code delivery.retries}, refused for any other mode); empty, its worker runs under the node's default
 * ({@link FlowBuilder#retries}). {@code retry} is the in-thread retry of the steps marked {@code retryable}, a key of its own.
 * Every step entry, a call of a process too, carries its {@code id} ({@link StepIds}): one missing, of another form, or that
 * another entry of the file has, in any list, is refused, naming its place and its label (both places for an id twice). A
 * step's {@code name} is optional free text for people, under the flow title's rule ({@link Names#name}, no space at either
 * end); names need not be unique. {@code processes} names blocks of steps that a {@value #PROCESS} step runs where it stands:
 * {@code steps} is the run's steps, each call replaced by the steps of its process, numbered in run order; a step's
 * {@link StepConfig#path() path} is the ids from the outermost call to it and its {@link StepConfig#labels() labels} the chain
 * the path names. A problem inside a process names its step as {@code processes.<process>.steps[i]}. Processes run inside each other at most {@link #MAX_NESTING}
 * deep, and a flow runs at most {@link #MAX_STEPS} steps. The key of an {@code extractKey}, the prop of a {@code setProp}, the
 * {@code byProp} of a {@code to} and {@code partitionBy} may not start with {@link Envelope#RESERVED_PREFIX}, the platform's own.
 * The {@code language} of a built-in step that reads one ({@code route}, {@code setProp}, {@code filter}, {@code extractKey},
 * {@code validate}, {@code split}) is the name of an expression language in text; a number, an empty text or any other value is
 * refused at its place, naming the step, and never taken as {@link FlowBuilder#DEFAULT_LANGUAGE}.
 *
 * <p>A {@code setProp} sets its {@code prop} either to the constant {@code set} or to the value of the expression {@code value}
 * (with an optional {@code language} and {@code default}); exactly one of {@code set} and {@code value} is given, and
 * {@code language} and {@code default} go only with {@code value}. {@code value} is 1 to {@value #MAX_EXPRESSION} characters,
 * {@code set} and {@code default} 1 to {@value dev.rail8.core.pattern.SetProp#MAX_LENGTH}.
 *
 * <p>A {@code route} is a router with branches: {@code routes} holds 1 to {@link #MAX_WAYS} ways, each
 * {@code {id, name?, when, steps}}, and an optional {@code otherwise} way {@code {id, name?, steps}}; it takes no
 * {@code retryable}, and a {@code set} in a way is refused. A {@code route} with {@code prop}, the form that set a prop, is gone:
 * it is refused at its {@code prop} with {@link #ROUTE_PROP_GONE}, wherever it stands, and never converted. A way's id has a step id's form and is unique together with every step id; a way counts toward
 * {@link #MAX_NESTING} as a call does, and its steps toward {@link #MAX_STEPS}. {@code steps} stays one list, numbered depth
 * first: the router, the steps of each way in order, the {@code otherwise}'s, then the step after the router. A step in a way
 * keeps its own path, and its labels hold the way's ({@value #WHEN} or {@value #OTHERWISE}) between the router's and its own;
 * the router's config holds no ways. {@link #ways()} gives each router's ways, by the router's number.
 *
 * <p>A flow of {@code schemaVersion: 1} names endpoint files: {@code fromEndpoint} is its {@code from.endpoint}, and a
 * {@code to} names {@code endpoint}, or {@code byProp} and {@code endpoints}. One of {@code schemaVersion: 2} names systems'
 * connections: its {@code sender} is present ({@link AdapterUse}), {@code fromEndpoint} is {@code <id>/from}, a name no endpoint
 * file has, and each {@code to} names its {@code adapter}, its {@code connection} by key when the adapter connects, its
 * {@code settings} and its {@code maxReplyBytes} ({@link #sends()}). Every setting is literal: a value that holds {@code ${} is
 * refused, and so are {@code by} and {@code connections}, a computed receiver not supported yet, the reserved {@code agreement},
 * and {@code endpoint}, {@code byProp} and {@code endpoints}, which belong to the other shape.
 *
 * @since 0.1
 */
public record FlowDefinition(String id, String version, String fromEndpoint, String deliveryMode, Duration saveTimeout, Duration timeout,
                             long maxBodyBytes, Optional<Long> maxInFlight, Optional<Long> maxInFlightBytes, Optional<String> partitionBy,
                             List<String> forwardHeaders, RetryPolicy retry, Optional<RetryPolicy> retries, RecordingPolicy recording,
                             List<StepConfig> steps, Optional<AdapterUse> sender, Map<Integer, List<Way>> ways) {

    /**
     * One way of a router with branches, as the run takes it.
     *
     * @param router the router's number
     * @param path the ids from the outermost call of a local process to the way, joined by {@code /}: the path of the router's
     *             row when the message takes this way
     * @param labels the chain for people: the calls, the router, then the way, whose label has the way's name, if any, the type
     *               {@value #WHEN} or {@value #OTHERWISE}, and the text that names the way when it has no name: its condition
     *               cut ({@link #cut(String)}), or {@value #OTHERWISE_TEXT}; that text is empty for a named way
     * @param when the way's condition; empty for the {@code otherwise}
     * @param first the number of the way's first step; for an empty way, the number its first step would have
     * @param end the number after the way's last step: its steps are {@code first} to {@code end - 1}
     */
    public record Way(int router, String path, List<StepConfig.Label> labels, Optional<String> when, int first, int end) {

        public Way {
            Objects.requireNonNull(path, "path");
            labels = List.copyOf(labels);
            Objects.requireNonNull(when, "when");
            if (end < first || first <= router) throw new IllegalArgumentException("a way's steps follow its router: " + router + ", " + first + ".." + end);
        }

        /** The condition as {@link FlowDefinition#cut(String)} cuts it, what names a way without a name; empty for a named way and the otherwise. */
        public Optional<String> cut() {
            if (labels.getLast().name().isPresent()) return Optional.empty();
            return when.map(FlowDefinition::cut);
        }
    }

    /** The type in the label of a way that has a condition. */
    public static final String WHEN = "when";

    /** The type in the label of a router's {@code otherwise} way. */
    public static final String OTHERWISE = "otherwise";

    /** The text that names a router's {@code otherwise} way when it has no name. */
    public static final String OTHERWISE_TEXT = "Otherwise";

    /** The most ways a router has in its {@code routes}, its {@code otherwise} not counted. */
    public static final int MAX_WAYS = 64;

    /** The most code points of a cut condition, its {@code …} counted. */
    private static final int MAX_CUT = 100;

    /**
     * {@code condition} as it names a way without a name: each run of spaces, tabs, carriage returns and line feeds becomes one
     * space and the ends are trimmed; a result longer than {@value #MAX_CUT} code points becomes its first {@code MAX_CUT - 1}
     * code points followed by {@code …}, which never splits a surrogate pair.
     */
    public static String cut(String condition) {
        String one = condition.replaceAll("[ \\t\\r\\n]+", " ");
        int from = one.startsWith(" ") ? 1 : 0;
        int to = one.length() > from && one.endsWith(" ") ? one.length() - 1 : one.length();
        String trimmed = one.substring(from, to);
        if (trimmed.codePointCount(0, trimmed.length()) <= MAX_CUT) return trimmed;
        return trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_CUT - 1)) + "…";
    }

    /** Keys of a step entry that are the step's shape, not its configuration. */
    private static final Set<String> STRUCTURAL = Set.of("type", "id", "name", "retryable");

    /** The option of a step that names a key or a prop, by the step's type: none of them may start with {@link Envelope#RESERVED_PREFIX}. */
    static final Map<String, String> NAMES_A_KEY_OR_PROP = Map.of("extractKey", "key", "setProp", "prop", "to", "byProp");

    /**
     * The built-in steps that read an expression language, other than the router and {@code setProp}, by type: the words a
     * refusal uses for what the step's {@code language} applies to.
     */
    private static final Map<String, String> READS_A_LANGUAGE = Map.of("filter", "a filter's condition", "extractKey", "an extractKey's expression",
            "validate", "a validate's requirement", "split", "a split's expression");

    /** What a flow that still holds a {@code route} with {@code prop} is told, at that {@code prop}: the form is gone. */
    public static final String ROUTE_PROP_GONE = "a router no longer sets a prop: give it branches, each with its own steps, or set the prop with a"
            + " setProp step (type: setProp, prop, value or set) before the send by prop";

    /** The most characters the expression of a {@code setProp}'s {@code value} has. */
    public static final int MAX_EXPRESSION = 1024;

    /** The step type that runs a process of the flow file where it stands. */
    public static final String PROCESS = "process";

    /** The keys of a {@value #PROCESS} step: it stands for the steps of its process and has no options of its own. */
    private static final Set<String> CALL = Set.of("type", "id", "name", PROCESS);

    /** The most steps a flow runs once its processes are expanded. */
    public static final int MAX_STEPS = 1024;

    /** The most processes that run inside each other: a step calls a process, a step of that one calls another, this many in all. */
    public static final int MAX_NESTING = 8;

    /** How long an at-least-once save may take before the sender is told to retry, when the flow names nothing. */
    public static final Duration DEFAULT_SAVE_TIMEOUT = Duration.ofSeconds(5);

    /** The time each run of a message has when the flow names none. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
    /** The longest {@code delivery.timeout}: a day. */
    public static final Duration MAX_TIMEOUT = Duration.ofHours(24);

    /** Why a flow document that sets {@code onFailure} is refused. */
    public static final String ON_FAILURE_GONE = "onFailure is gone: an ordered flow (partitionBy) always stops behind a message that"
            + " failed for good, until an operator retries or cancels it; remove onFailure";

    /** The most retries {@code delivery.retries.count} may schedule. */
    public static final int MAX_RETRIES = 100;

    /** The shortest {@code delivery.retries.interval}. */
    public static final Duration MIN_RETRY_INTERVAL = Duration.ofSeconds(1);

    /** The longest {@code delivery.retries.interval} and {@code maxInterval}. */
    public static final Duration MAX_RETRY_INTERVAL = Duration.ofHours(24);

    public FlowDefinition {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(version, "version");
        Objects.requireNonNull(fromEndpoint, "from.endpoint");
        Objects.requireNonNull(deliveryMode, "delivery.mode");
        Objects.requireNonNull(saveTimeout, "delivery.saveTimeout");
        if (saveTimeout.compareTo(Duration.ZERO) <= 0) throw new IllegalArgumentException("delivery.saveTimeout must be positive, was " + saveTimeout);
        Objects.requireNonNull(timeout, "delivery.timeout");
        if (!timeout.isPositive() || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalArgumentException("delivery.timeout must be positive and at most " + MAX_TIMEOUT + ", was " + timeout);
        }
        Objects.requireNonNull(retry, "retry");
        Objects.requireNonNull(retries, "delivery.retries");
        retries.ifPresent(r -> withinRetryBounds(r, "delivery.retries"));
        if (retries.isPresent() && !"at-least-once".equals(deliveryMode)) {
            throw new IllegalArgumentException("delivery.retries schedules the retries of an at-least-once flow; a " + deliveryMode
                    + " flow has no durable item to retry: remove it");
        }
        Objects.requireNonNull(recording, "recording");
        if (maxBodyBytes <= 0) throw new IllegalArgumentException("limits.maxBodyBytes must be positive, was " + maxBodyBytes);
        if (maxInFlightBytes.isPresent() && maxBodyBytes > maxInFlightBytes.get()) {
            throw new IllegalArgumentException("limits.maxBodyBytes " + maxBodyBytes + " exceeds limits.maxInFlightBytes " + maxInFlightBytes.get()
                    + ": such a body could never be admitted");
        }
        forwardHeaders = List.copyOf(forwardHeaders);
        steps = List.copyOf(steps);
        if (steps.isEmpty()) throw new IllegalArgumentException("steps must name at least one step");
        Objects.requireNonNull(sender, "sender");
        Map<Integer, List<Way>> routers = new LinkedHashMap<>();
        for (Map.Entry<Integer, List<Way>> e : new TreeMap<>(ways).entrySet()) {
            int router = e.getKey();
            if (router < 1 || router > steps.size() || !"route".equals(steps.get(router - 1).type()) || e.getValue().isEmpty()) {
                throw new IllegalArgumentException("ways of step " + router + ", which is no route of this flow or has none");
            }
            routers.put(router, List.copyOf(e.getValue()));
        }
        ways = Collections.unmodifiableMap(routers);
    }

    /** A definition without routers with branches. */
    public FlowDefinition(String id, String version, String fromEndpoint, String deliveryMode, Duration saveTimeout, Duration timeout,
                          long maxBodyBytes, Optional<Long> maxInFlight, Optional<Long> maxInFlightBytes, Optional<String> partitionBy,
                          List<String> forwardHeaders, RetryPolicy retry, Optional<RetryPolicy> retries, RecordingPolicy recording,
                          List<StepConfig> steps, Optional<AdapterUse> sender) {
        this(id, version, fromEndpoint, deliveryMode, saveTimeout, timeout, maxBodyBytes, maxInFlight, maxInFlightBytes, partitionBy,
                forwardHeaders, retry, retries, recording, steps, sender, Map.of());
    }

    /** A definition of {@code schemaVersion: 1}: its sender and its send steps name endpoint files. */
    public FlowDefinition(String id, String version, String fromEndpoint, String deliveryMode, Duration saveTimeout, Duration timeout,
                          long maxBodyBytes, Optional<Long> maxInFlight, Optional<Long> maxInFlightBytes, Optional<String> partitionBy,
                          List<String> forwardHeaders, RetryPolicy retry, Optional<RetryPolicy> retries, RecordingPolicy recording,
                          List<StepConfig> steps) {
        this(id, version, fromEndpoint, deliveryMode, saveTimeout, timeout, maxBodyBytes, maxInFlight, maxInFlightBytes, partitionBy,
                forwardHeaders, retry, retries, recording, steps, Optional.empty());
    }

    /** A definition whose messages have the {@link #DEFAULT_TIMEOUT} per run and that schedules no retries of its own. */
    public FlowDefinition(String id, String version, String fromEndpoint, String deliveryMode, Duration saveTimeout, long maxBodyBytes,
                          Optional<Long> maxInFlight, Optional<Long> maxInFlightBytes, Optional<String> partitionBy,
                          List<String> forwardHeaders, RetryPolicy retry, RecordingPolicy recording, List<StepConfig> steps) {
        this(id, version, fromEndpoint, deliveryMode, saveTimeout, DEFAULT_TIMEOUT, maxBodyBytes, maxInFlight, maxInFlightBytes, partitionBy,
                forwardHeaders, retry, Optional.empty(), recording, steps, Optional.empty());
    }

    /** Builds the definition from the parsed flow document. */
    public static FlowDefinition from(Map<String, Object> doc) {
        Objects.requireNonNull(doc, "flow document");
        if (doc.containsKey("onFailure")) throw new IllegalArgumentException(ON_FAILURE_GONE);
        Map<String, Object> from = section(doc, "from");
        Map<String, Object> delivery = section(doc, "delivery");
        Map<String, Object> limits = section(doc, "limits");
        Object version = doc.get("schemaVersion");
        boolean named = version instanceof Number n && n.intValue() == 2;
        if (version != null && !named && !(version instanceof Number n && n.intValue() == 1)) {
            throw new IllegalArgumentException("schemaVersion must be 1 or 2, was " + version);
        }
        String id = string(doc, "id");
        Map<Integer, List<Way>> ways = new LinkedHashMap<>();
        List<StepConfig> steps = steps(doc.get("steps"), doc.get("processes"), ways);
        steps.forEach(FlowDefinition::retryOnSendOnly);
        if (named) steps.forEach(FlowDefinition::sendStep);
        return new FlowDefinition(
                id, string(doc, "version"), named ? id + "/" + AdapterUse.SENDER : string(from, "from.endpoint", "endpoint"), string(delivery, "delivery.mode", "mode"),
                delivery.get("saveTimeout") == null ? DEFAULT_SAVE_TIMEOUT : duration(delivery, "delivery.saveTimeout", "saveTimeout"),
                delivery.get("timeout") == null ? DEFAULT_TIMEOUT : duration(delivery, "delivery.timeout", "timeout"),
                number(limits, "limits.maxBodyBytes", "maxBodyBytes").orElseThrow(() -> new IllegalArgumentException("limits.maxBodyBytes is required")),
                number(limits, "limits.maxInFlight", "maxInFlight"), number(limits, "limits.maxInFlightBytes", "maxInFlightBytes"),
                Optional.ofNullable(doc.get("partitionBy")).map(Object::toString).map(p -> notReserved("partitionBy", p, "")),
                strings(doc.get("forwardHeaders")), retry(doc.get("retry")), retries(delivery.get("retries")), RecordingPolicy.from(doc.get("recording"), RecordingPolicy.DEFAULT), steps,
                named ? Optional.of(sender(from)) : Optional.empty(), ways);
    }

    /** The keys a sender of {@code schemaVersion: 2} takes. */
    private static final Set<String> SENDER_KEYS = Set.of("adapter", "connection", "settings", "schedule", "senders");
    /** The keys a send step of {@code schemaVersion: 2} takes beside the structural ones and its {@code recording}. */
    private static final Set<String> SEND_KEYS = Set.of("adapter", "connection", "agreement", "by", "connections", "settings", "maxReplyBytes", "retryOn", "recording");
    /** The keys of a send step that belong to a flow of {@code schemaVersion: 1}. */
    private static final List<String> ENDPOINT_KEYS = List.of("endpoint", "byProp", "endpoints");

    /** The sender {@code from} of a flow of {@code schemaVersion: 2}. */
    private static AdapterUse sender(Map<String, Object> from) {
        for (String key : from.keySet()) {
            if ("endpoint".equals(key)) throw new IllegalArgumentException("from.endpoint: a flow of schemaVersion 2 names its sender's adapter and connection, not an endpoint");
            if ("senders".equals(key)) throw new IllegalArgumentException("from.senders: who may send to a flow is not supported yet; remove it");
            if (!SENDER_KEYS.contains(key)) throw new IllegalArgumentException("from." + key + ": a sender takes adapter, connection, settings and schedule");
        }
        return new AdapterUse(AdapterUse.SENDER, AdapterUse.SENDER, string(from, "from.adapter", "adapter"), connection(from, "from.connection"), Direction.IN,
                settings(from, "from"), OptionalLong.empty(), schedule(from));
    }

    /** The sender's {@code schedule}, empty when absent; one that is not exactly one valid form is refused, naming what is wrong. */
    private static Optional<Schedule> schedule(Map<String, Object> from) {
        Object block = from.get("schedule");
        if (block == null) return Optional.empty();
        if (!(block instanceof Map<?, ?> m)) throw new IllegalArgumentException("from.schedule: an object, every or at, was " + block);
        Map<String, Object> keyed = new LinkedHashMap<>();
        m.forEach((k, v) -> keyed.put(String.valueOf(k), v));
        try {
            return Optional.of(Schedule.parse(keyed));
        } catch (IllegalArgumentException refused) {
            throw new IllegalArgumentException("from." + refused.getMessage(), refused);
        }
    }

    /** {@code step} when it is a {@code to} or takes no {@code retryOn}; else refused: only a send step retries on its adapter's conditions. */
    private static void retryOnSendOnly(StepConfig step) {
        if (step.config().containsKey("retryOn") && !"to".equals(step.type())) {
            throw new IllegalArgumentException("step '" + step.name() + "' retryOn: only a send step (to) takes retryOn");
        }
    }

    /** {@code step}, a step of a flow of {@code schemaVersion: 2}, when it is no {@code to} or one this shape takes; else refused. */
    private static void sendStep(StepConfig step) {
        if (!"to".equals(step.type())) return;
        Map<String, Object> config = step.config();
        String at = "step '" + step.label() + "'";
        for (String key : ENDPOINT_KEYS) {
            if (config.containsKey(key)) {
                throw new IllegalArgumentException(at + " " + key + ": a flow of schemaVersion 2 names its receiver's adapter and connection, not an endpoint");
            }
        }
        if (config.containsKey("by") || config.containsKey("connections")) {
            throw new IllegalArgumentException(at + ": a computed receiver (by, connections) is not supported yet; name the connection");
        }
        if (config.containsKey("agreement")) throw new IllegalArgumentException(at + " agreement: a receiver by agreement is reserved, not supported");
        for (String key : config.keySet()) {
            if (!SEND_KEYS.contains(key)) throw new IllegalArgumentException(at + " " + key + ": a send step takes adapter, connection, settings, maxReplyBytes and retryOn");
        }
        string(config, at + " adapter", "adapter");
        connection(config, at + " connection");
        settings(config, at);
        maxReply(config, at);
    }

    /** The connection key at {@code key} {@code connection} of {@code m}, read through {@link Keys#connection}; empty when absent. */
    private static Optional<String> connection(Map<?, ?> m, String path) {
        Object key = m.get("connection");
        if (key == null) return Optional.empty();
        if (!(key instanceof String s)) throw new IllegalArgumentException(path + " must be a connection key, was " + key);
        try {
            return Optional.of(Keys.connection(s));
        } catch (IllegalArgumentException refused) {
            throw new IllegalArgumentException(path + ": " + refused.getMessage(), refused);
        }
    }

    /** The {@code settings} of {@code m}, each value literal: a string, a whole number or a boolean, never holding {@code ${}. */
    private static Map<String, Object> settings(Map<?, ?> m, String at) {
        Object node = m.get("settings");
        if (node == null) return Map.of();
        if (!(node instanceof Map<?, ?> settings)) throw new IllegalArgumentException(at + " settings must be an object");
        Map<String, Object> copy = new LinkedHashMap<>();
        settings.forEach((key, value) -> {
            String where = at + " settings." + key;
            if (value instanceof String s && s.contains("${")) throw new IllegalArgumentException(where + ": '${' is not supported yet: every setting is literal");
            if (!(value instanceof String || value instanceof Boolean || value instanceof Number n && !(n instanceof Double || n instanceof Float))) {
                throw new IllegalArgumentException(where + " must be a string, a whole number or a boolean, was " + value);
            }
            copy.put(String.valueOf(key), value);
        });
        return copy;
    }

    /** A send step's {@code maxReplyBytes}: positive when present. */
    private static OptionalLong maxReply(Map<?, ?> m, String at) {
        Optional<Long> reply = number(m, at + " maxReplyBytes", "maxReplyBytes");
        if (reply.isPresent() && reply.get() < 1) throw new IllegalArgumentException(at + " maxReplyBytes must be at least 1, was " + reply.get());
        return reply.map(OptionalLong::of).orElse(OptionalLong.empty());
    }

    /**
     * The send steps of a flow of {@code schemaVersion: 2}, in run order, a process's under each of its calls; empty for one of
     * {@code schemaVersion: 1}.
     */
    public List<AdapterUse> sends() {
        if (sender.isEmpty()) return List.of();
        List<AdapterUse> sends = new ArrayList<>();
        for (StepConfig step : steps) {
            if ("to".equals(step.type())) sends.add(send(step));
        }
        return List.copyOf(sends);
    }

    /** The send of the step {@code step}, a {@code to} of this flow of {@code schemaVersion: 2}, as {@link #sends()} lists it. */
    AdapterUse send(StepConfig step) {
        String at = "step '" + step.label() + "'";
        return new AdapterUse(step.path(), step.label(), string(step.config(), at + " adapter", "adapter"), connection(step.config(), at + " connection"),
                Direction.OUT, settings(step.config(), at), maxReply(step.config(), at), Optional.empty());
    }

    /** The sender and the send steps of a flow of {@code schemaVersion: 2}; empty for one of {@code schemaVersion: 1}. */
    public List<AdapterUse> uses() {
        List<AdapterUse> uses = new ArrayList<>();
        sender.ifPresent(uses::add);
        uses.addAll(sends());
        return List.copyOf(uses);
    }

    /** Endpoints the steps send to, in order, each once: {@code to.endpoint} and the values of {@code to.endpoints}. The {@code from} endpoint is a consumer and not listed. */
    public List<String> referencedEndpoints() {
        List<String> names = new ArrayList<>();
        for (StepConfig step : steps) {
            if (step.config().get("endpoint") instanceof String s && !names.contains(s)) names.add(s);
            if (step.config().get("endpoints") instanceof Map<?, ?> m) {
                for (Object v : m.values()) if (v instanceof String s && !names.contains(s)) names.add(s);
            }
        }
        return List.copyOf(names);
    }

    private static RetryPolicy retry(Object node) {
        if (node == null) return RetryPolicy.NONE;
        if (!(node instanceof Map<?, ?> m)) throw new IllegalArgumentException("retry must be an object");
        Object multiplier = m.get("multiplier");
        return new RetryPolicy(
                Math.toIntExact(number(m, "retry.attempts", "attempts").orElseThrow(() -> new IllegalArgumentException("retry.attempts is required"))),
                RetryPolicy.parseDuration(string(m, "retry.initial", "initial")),
                RetryPolicy.parseDuration(string(m, "retry.max", "max")),
                multiplier instanceof Number n ? n.doubleValue() : 2.0);
    }

    /**
     * {@code delivery.retries}: empty when absent (the node's default applies); else {@code count}
     * 0..{@value #MAX_RETRIES} and {@code interval} 1s..24h, both required, {@code multiplier} a number of at least 1 (default 1),
     * {@code maxInterval} from the interval to 24h (default the interval) — as a {@link RetryPolicy} whose attempts are the count,
     * initial the interval and max the maxInterval. A value out of its bounds is refused naming its key.
     */
    private static Optional<RetryPolicy> retries(Object node) {
        if (node == null) return Optional.empty();
        if (!(node instanceof Map<?, ?> m)) throw new IllegalArgumentException("delivery.retries must be an object with count and interval");
        long count = number(m, "delivery.retries.count", "count").orElseThrow(() -> new IllegalArgumentException("delivery.retries.count is required"));
        if (count > MAX_RETRIES) throw new IllegalArgumentException("delivery.retries.count must be at most " + MAX_RETRIES + ", was " + count);
        Duration interval = retryInterval(m, "interval", MIN_RETRY_INTERVAL);
        Duration maxInterval = m.get("maxInterval") == null ? interval : retryInterval(m, "maxInterval", interval);
        Object multiplier = m.get("multiplier");
        if (multiplier != null && !(multiplier instanceof Number n && n.doubleValue() >= 1.0)) {
            throw new IllegalArgumentException("delivery.retries.multiplier must be a number of at least 1, was " + multiplier);
        }
        return Optional.of(new RetryPolicy((int) count, interval, maxInterval, multiplier == null ? 1.0 : ((Number) multiplier).doubleValue()));
    }

    /**
     * {@code policy} when it is within the bounds of a schedule of retries: at most {@value #MAX_RETRIES} retries (so a
     * worker's bound, count + 1, never overflows), an interval from {@link #MIN_RETRY_INTERVAL} to {@link #MAX_RETRY_INTERVAL}
     * and a cap no longer than that; else refused naming {@code what}. A schedule read from a flow file is held to them key by key before it gets here.
     */
    static RetryPolicy withinRetryBounds(RetryPolicy policy, String what) {
        if (policy.attempts() > MAX_RETRIES) {
            throw new IllegalArgumentException(what + ": count must be at most " + MAX_RETRIES + ", was " + policy.attempts());
        }
        if (policy.initial().compareTo(MIN_RETRY_INTERVAL) < 0 || policy.initial().compareTo(MAX_RETRY_INTERVAL) > 0) {
            throw new IllegalArgumentException(what + ": interval must be from " + MIN_RETRY_INTERVAL + " to " + MAX_RETRY_INTERVAL + ", was " + policy.initial());
        }
        if (policy.max().compareTo(MAX_RETRY_INTERVAL) > 0) {
            throw new IllegalArgumentException(what + ": maxInterval must be at most " + MAX_RETRY_INTERVAL + ", was " + policy.max());
        }
        return policy;
    }

    /** {@code delivery.retries.<key>}: a duration from {@code min} to {@link #MAX_RETRY_INTERVAL}, else refused naming the key. */
    private static Duration retryInterval(Map<?, ?> m, String key, Duration min) {
        String path = "delivery.retries." + key;
        Duration d = duration(m, path, key);
        if (d.compareTo(min) < 0 || d.compareTo(MAX_RETRY_INTERVAL) > 0) {
            throw new IllegalArgumentException(path + " must be from " + min + " to " + MAX_RETRY_INTERVAL + ", was " + d);
        }
        return d;
    }

    /**
     * The run's steps: those of {@code stepsNode} (the flow's {@code steps}) with each {@code process} step replaced by the steps
     * of the process it names in {@code processesNode} (the flow's {@code processes}, may be null) and each router with branches
     * followed by the steps of its ways in turn, numbered 1.. depth first in file order, each with its path and labels from the
     * outermost call; each router's ways go to {@code ways} under its number. The ids of all the lists and of the ways are unique
     * together: of two entries with one id, the later is refused, the flow's own steps read first and then each process's in
     * turn. Every process is checked, called or not; a process that calls itself, directly or through others, is refused, and
     * so are a step inside more than {@link #MAX_NESTING} calls and ways and a run of more than {@link #MAX_STEPS} steps, at the
     * call, way or step that would pass the cap.
     */
    private static List<StepConfig> steps(Object stepsNode, Object processesNode, Map<Integer, List<Way>> ways) {
        Map<String, Object> declared = processesNode == null ? Map.of() : declared(processesNode);
        Map<String, List<Written>> processes = new LinkedHashMap<>();
        Map<String, String> ids = new HashMap<>();   // each id to the entry that has it, by place and label
        List<Written> flow = written(stepsNode, "steps", false, declared.keySet(), ids, List.of());
        declared.forEach((name, steps) -> processes.put(name, written(steps, "processes." + name + ".steps", false, declared.keySet(), ids, List.of())));
        Map<String, Integer> heights = new HashMap<>();
        nesting(flow, processes, new ArrayList<>(), 0, heights);
        processes.forEach((name, steps) -> {
            if (!heights.containsKey(name)) heights.put(name, 1 + nesting(steps, processes, new ArrayList<>(List.of(name)), 1, heights));
        });
        List<StepConfig> run = new ArrayList<>();
        expand(flow, "", List.of(), processes, run, ways);
        return run;
    }

    /**
     * A step entry as written at {@code path}, with its id and label: a step, or a call of the process {@code process} (null for a
     * step); {@code ways} are a router's with branches, null for any other entry. {@code named} is its chain as people read it
     * in a refusal: the routers and ways it lies in within its list, then its own label.
     */
    private record Written(String path, String type, String id, StepConfig.Label label, boolean retryable, Map<String, Object> config, String process,
                           List<WrittenWay> ways, String named) { }

    /**
     * A way as written at {@code path}: its id, its label, its condition (empty for the {@code otherwise}), its steps, and its
     * chain as people read it in a refusal ({@code named}).
     */
    private record WrittenWay(String path, String id, StepConfig.Label label, Optional<String> when, List<Written> steps, String named) { }

    /** The labels {@code around} an entry and its own {@code label} as people read them: each label's text, joined by {@code " › "}. */
    private static String named(List<StepConfig.Label> around, StepConfig.Label label) {
        StringBuilder out = new StringBuilder();
        for (StepConfig.Label l : around) out.append(l.text()).append(" › ");
        return out.append(label.text()).toString();
    }

    /** The chain {@code named} as a refusal names it after a place: {@code " ('R › Domestic')"}; nothing for an empty chain. */
    private static String in(String named) {
        return named.isEmpty() ? "" : " ('" + named + "')";
    }

    /** The labels {@code around} as people read them, joined by {@code " › "}; empty for none. */
    private static String named(List<StepConfig.Label> around) {
        return String.join(" › ", around.stream().map(StepConfig.Label::text).toList());
    }

    /** {@code around} followed by {@code label}. */
    private static List<StepConfig.Label> with(List<StepConfig.Label> around, StepConfig.Label label) {
        List<StepConfig.Label> chain = new ArrayList<>(around);
        chain.add(label);
        return List.copyOf(chain);
    }

    /**
     * The type of the step that ends the message where it stands: a router whose every way ends with it ends every message, so
     * no step may follow it. No step factory may register it.
     */
    public static final String END = "end";

    /** The keys of a way with a condition. */
    private static final Set<String> WAY = Set.of("id", "name", "when", "steps");

    /** The keys of a router's {@code otherwise} way. */
    private static final Set<String> OTHERWISE_WAY = Set.of("id", "name", "steps");

    /** {@code processes}: each process's name to its {@code steps} as written (null when it has none). */
    private static Map<String, Object> declared(Object node) {
        if (!(node instanceof Map<?, ?> m)) throw new IllegalArgumentException("processes must be an object that names each process");
        Map<String, Object> declared = new LinkedHashMap<>();
        m.forEach((key, value) -> {
            String name = String.valueOf(key);
            if (!(value instanceof Map<?, ?> process)) throw new IllegalArgumentException("processes." + name + " must be an object with steps");
            declared.put(name, process.get("steps"));
        });
        return declared;
    }

    /**
     * The entries of the step list {@code node} at {@code path}, each with its id and its label: its {@code name}, if any, its type,
     * and for a call the process it calls. The list may be empty only when {@code mayBeEmpty}, as a way's is. Each id is checked
     * and recorded in {@code ids}, the file's, against its entry; an id that is there already is refused naming both entries. A
     * {@code process} step takes only {@code type}, {@code id}, {@code name} and {@code process}, which must be one of
     * {@code processes}. A {@code route} holds ways ({@link #ways}); one with {@code prop} is refused ({@link #ROUTE_PROP_GONE}). The
     * key or prop a step names may not start with {@link Envelope#RESERVED_PREFIX}. {@code around} are the labels of the routers and
     * ways the list lies in, within its own list of the flow or a process; a refusal names its place, then the chain of these
     * labels and the entry's own label as far as it is known.
     */
    private static List<Written> written(Object node, String path, boolean mayBeEmpty, Set<String> processes, Map<String, String> ids,
                                         List<StepConfig.Label> around) {
        if (!(node instanceof List<?> list) || list.isEmpty() && !mayBeEmpty) {
            throw new IllegalArgumentException(path + in(named(around)) + " must be a " + (mayBeEmpty ? "" : "non-empty ") + "list");
        }
        List<Written> entries = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            String at = path + "[" + i + "]";
            if (!(list.get(i) instanceof Map<?, ?> m)) throw new IllegalArgumentException(at + in(named(around)) + " must be an object");
            String type = string(m, at + ".type" + in(named(around)), "type");
            String process = PROCESS.equals(type) && m.get("process") instanceof String p ? p : null;
            String unnamed = named(around, new StepConfig.Label(Optional.empty(), type, Optional.ofNullable(process)));
            if (PROCESS.equals(type)) {
                for (Object key : m.keySet()) {
                    if (!CALL.contains(String.valueOf(key))) {
                        throw new IllegalArgumentException(at + in(unnamed) + " runs a process and takes only type, id, name and process, not " + key);
                    }
                }
                process = string(m, at + ".process" + in(unnamed), "process");
                if (!processes.contains(process)) {
                    throw new IllegalArgumentException(at + ".process '" + process + "'" + in(unnamed) + " names no process of this flow");
                }
            }
            StepConfig.Label label = new StepConfig.Label(name(m, at, unnamed), type, Optional.ofNullable(process));
            String named = named(around, label);
            if ("route".equals(type) && m.containsKey("prop")) throw new IllegalArgumentException(at + ".prop" + in(named) + ": " + ROUTE_PROP_GONE);
            String id = id(m, at, named, ids);
            if (process != null) {
                entries.add(new Written(at, type, id, label, false, Map.of(), process, null, named));
                continue;
            }
            Map<String, Object> config = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String key = String.valueOf(e.getKey());
                if (!STRUCTURAL.contains(key) && e.getValue() != null) config.put(key, e.getValue());
            }
            String option = NAMES_A_KEY_OR_PROP.get(type);
            if (option != null && config.get(option) instanceof String keyOrProp) notReserved(at + "." + option, keyOrProp, named);
            List<WrittenWay> ways = null;
            if ("route".equals(type)) {
                ways = ways(m, at, around, label, processes, ids);
                config.remove("routes");
                config.remove("otherwise");
            } else if ("setProp".equals(type)) {
                setProp(m, at, named);
            } else if (READS_A_LANGUAGE.containsKey(type)) {
                language(m, at, named, READS_A_LANGUAGE.get(type), "the step");
            }
            entries.add(new Written(at, type, id, label, Boolean.TRUE.equals(m.get("retryable")), config, null, ways, named));
        }
        for (int i = 0; i + 1 < entries.size(); i++) {
            if (alwaysEnds(entries.get(i))) {
                Written next = entries.get(i + 1);
                throw new IllegalArgumentException(next.path() + in(next.named()) + ": no message reaches this step: each branch of the router before it ('"
                        + entries.get(i).label().text() + "') ends the message");
            }
        }
        return entries;
    }

    /**
     * Whether {@code w} is a router with branches that ends every message it takes: each of its ways ends with an {@code end}
     * or with such a router. With no {@code otherwise}, a message no way takes fails at the router, so it ends there too.
     */
    private static boolean alwaysEnds(Written w) {
        if (w.ways() == null) return false;
        for (WrittenWay way : w.ways()) {
            if (way.steps().isEmpty()) return false;
            Written last = way.steps().getLast();
            if (!END.equals(last.type()) && !alwaysEnds(last)) return false;
        }
        return true;
    }

    /**
     * The {@code setProp} {@code m} at {@code at}, whose chain people read as {@code named}: its {@code prop} is required, exactly
     * one of {@code set} and {@code value} is given, {@code language} and {@code default} only with {@code value}, each text within
     * its length.
     */
    private static void setProp(Map<?, ?> m, String at, String named) {
        string(m, at + ".prop" + in(named), "prop");
        boolean set = m.containsKey("set");
        boolean value = m.containsKey("value");
        if (set == value) {
            throw new IllegalArgumentException(at + in(named) + ": a setProp takes exactly one of set (a constant) and value (an expression), "
                    + (set ? "not both" : "and has neither"));
        }
        if (set) {
            for (String withValue : List.of("language", "default")) {
                if (m.containsKey(withValue)) throw new IllegalArgumentException(at + "." + withValue + in(named) + ": " + withValue + " goes only with value, not with set");
            }
            text(m, at + ".set", "set", SetProp.MAX_LENGTH, named);
            return;
        }
        text(m, at + ".value", "value", MAX_EXPRESSION, named);
        if (m.containsKey("default")) text(m, at + ".default", "default", SetProp.MAX_LENGTH, named);
        if (m.containsKey("language") && !(m.get("language") instanceof String language && !language.isEmpty())) {
            throw new IllegalArgumentException(at + ".language" + in(named) + ": the language of a setProp's value is the name of an expression language, in text;"
                    + " without it the step takes " + FlowBuilder.DEFAULT_LANGUAGE);
        }
    }

    /**
     * The {@code language} of the step {@code m} at {@code at}, whose chain people read as {@code named}: absent, null or the name of
     * an expression language in text; else refused, saying that it is the language of {@code what} and that without it
     * {@code taker} takes {@link FlowBuilder#DEFAULT_LANGUAGE}.
     */
    private static void language(Map<?, ?> m, String at, String named, String what, String taker) {
        if (m.get("language") != null && !(m.get("language") instanceof String language && !language.isEmpty())) {
            throw new IllegalArgumentException(at + ".language" + in(named) + ": the language of " + what + " is the name of an"
                    + " expression language, in text; without it " + taker + " takes " + FlowBuilder.DEFAULT_LANGUAGE);
        }
    }

    /** The text {@code m} holds under {@code key} at {@code path}, of 1 to {@code max} code points; else refused naming {@code named}. */
    private static void text(Map<?, ?> m, String path, String key, int max, String named) {
        if (!(m.get(key) instanceof String s) || s.isEmpty() || s.codePointCount(0, s.length()) > max) {
            throw new IllegalArgumentException(path + in(named) + " must be text of 1 to " + max + " characters");
        }
    }

    /**
     * The ways of the router with branches {@code m} at {@code at}, labelled {@code router} inside {@code around}: 1 to {@value #MAX_WAYS} in its
     * {@code routes}, each with its id, optional name, {@code when} and {@code steps} (which may be empty), and an optional
     * {@code otherwise} way without {@code when}. A way's id is a step id, unique in the file with every other. Refused: such a
     * router marked {@code retryable}, a {@code language} that is not the name of one in text, a way with {@code set} or any
     * other key, and an {@code otherwise} that is no way.
     */
    private static List<WrittenWay> ways(Map<?, ?> m, String at, List<StepConfig.Label> around, StepConfig.Label router, Set<String> processes,
                                         Map<String, String> ids) {
        String named = named(around, router);
        List<StepConfig.Label> chain = with(around, router);
        if (m.containsKey("retryable")) {
            throw new IllegalArgumentException(at + ".retryable ('" + named + "'): a router is never retried, since it decides the same each time;"
                    + " remove retryable");
        }
        language(m, at, named, "a router's conditions", "the router");
        if (!(m.get("routes") instanceof List<?> routes) || routes.isEmpty() || routes.size() > MAX_WAYS) {
            throw new IllegalArgumentException(at + ".routes ('" + named + "'): a router holds 1 to " + MAX_WAYS
                    + " branches in its routes, each with its when and its steps");
        }
        List<WrittenWay> ways = new ArrayList<>(routes.size() + 1);
        for (int i = 0; i < routes.size(); i++) ways.add(way(routes.get(i), at + ".routes[" + i + "]", true, chain, processes, ids));
        Object otherwise = m.get("otherwise");
        if (otherwise != null) {
            if (!(otherwise instanceof Map<?, ?>)) {
                throw new IllegalArgumentException(at + ".otherwise ('" + named + "'): a router takes a branch as its otherwise, with its id and its steps");
            }
            ways.add(way(otherwise, at + ".otherwise", false, chain, processes, ids));
        }
        return ways;
    }

    /**
     * The way {@code node} at {@code at} of the router whose chain, from the outermost router of its list, is {@code router}: one
     * with a condition when {@code conditioned}, else its {@code otherwise}. A way without a name is labelled by the text that
     * names it: its condition cut, or {@value #OTHERWISE_TEXT}.
     */
    private static WrittenWay way(Object node, String at, boolean conditioned, List<StepConfig.Label> router, Set<String> processes, Map<String, String> ids) {
        String of = named(router.subList(0, router.size() - 1), router.getLast());
        if (!(node instanceof Map<?, ?> w)) throw new IllegalArgumentException(at + " ('" + of + "') must be a branch: an object with its id and its steps");
        for (Object k : w.keySet()) {
            String key = String.valueOf(k);
            if ("set".equals(key)) throw new IllegalArgumentException(at + ".set ('" + of + "'): a branch holds steps and sets nothing; a setProp step in its steps sets a prop");
            if (!conditioned && WHEN.equals(key)) {
                throw new IllegalArgumentException(at + ".when ('" + of + "'): the otherwise has no condition; it is taken when no branch's condition holds");
            }
            if (!(conditioned ? WAY : OTHERWISE_WAY).contains(key)) {
                throw new IllegalArgumentException(at + "." + key + " ('" + of + "'): a branch takes only " + (conditioned ? "id, name, when" : "id, name") + " and steps");
            }
        }
        Optional<String> when = conditioned ? Optional.of(string(w, at + ".when" + in(of), WHEN)) : Optional.empty();
        Optional<String> unnamed = Optional.of(when.map(FlowDefinition::cut).orElse(OTHERWISE_TEXT));
        Optional<String> name = name(w, at, named(router, new StepConfig.Label(Optional.empty(), conditioned ? WHEN : OTHERWISE, unnamed)));
        StepConfig.Label label = new StepConfig.Label(name, conditioned ? WHEN : OTHERWISE, name.isPresent() ? Optional.empty() : unnamed);
        String named = named(router, label);
        String id = id(w, at, named, ids);
        return new WrittenWay(at, id, label, when, written(w.get("steps"), at + ".steps", true, processes, ids, with(router, label)), named);
    }
    /**
     * The {@code name} of the entry {@code m} at {@code at}, empty when it has none. A name is text under the flow title's rule:
     * 1 to {@value Names#MAX_NAME} characters, no space at either end, no control or format character; any other is refused,
     * naming the entry by {@code unnamed}, its chain with its own label as it reads without a name.
     */
    private static Optional<String> name(Map<?, ?> m, String at, String unnamed) {
        Object name = m.get("name");
        if (name == null) return Optional.empty();
        String problem = null;
        if (!(name instanceof String text)) {
            problem = "must be text";
        } else if (!text.isEmpty() && (edgeSpace(text.codePointAt(0)) || edgeSpace(text.codePointBefore(text.length())))) {
            problem = "starts or ends with a space";
        } else {
            try {
                Names.name(text);
            } catch (IllegalArgumentException e) {
                problem = "breaks the rule of a name: " + e.getMessage();
            }
        }
        if (problem != null) throw new IllegalArgumentException(at + ".name" + in(unnamed) + " " + problem + "; a step's name is text for people, as a flow's title is");
        return Optional.of((String) name);
    }

    private static boolean edgeSpace(int c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    /**
     * The {@code id} of the entry {@code m} at {@code at}, whose chain people read as {@code named}, recorded in {@code ids} against it. One
     * missing, of another form than {@link StepIds#FORM}, or that {@code ids} already holds is refused.
     */
    private static String id(Map<?, ?> m, String at, String named, Map<String, String> ids) {
        String here = at + " ('" + named + "')";
        Object id = m.get("id");
        if (id == null) throw new IllegalArgumentException(here + " has no id; flows get their ids from the editor");
        if (!StepIds.isId(id)) {
            throw new IllegalArgumentException(at + ".id '" + id + "' ('" + named + "') is no step id: 6 characters, a to z and 0 to 9,"
                    + " the first a letter; flows get their ids from the editor");
        }
        String first = ids.putIfAbsent((String) id, here);
        if (first != null) {
            throw new IllegalArgumentException(at + ".id '" + id + "' ('" + named + "') is the id of " + first + " too; a step's id is"
                    + " unique in its flow file: open the flow in the editor, which gives one of them a new id");
        }
        return (String) id;
    }

    /**
     * The most lists that a call or a way among {@code entries} adds around a step, the called process and the way counted; 0
     * when there is none. {@code entries} lie inside {@code depth} lists; {@code calling} is the chain of processes that led to
     * them; {@code heights} holds that number for each process already followed to its end, so each is followed once. Refuses a
     * call of a process on {@code calling}, naming the cycle, and a call or way that puts a step inside more than
     * {@link #MAX_NESTING} lists, naming the chain or the way.
     */
    private static int nesting(List<Written> entries, Map<String, List<Written>> processes, List<String> calling, int depth, Map<String, Integer> heights) {
        int most = 0;
        for (Written w : entries) {
            if (w.ways() != null) {
                for (WrittenWay way : w.ways()) {
                    if (depth == MAX_NESTING) {
                        throw new IllegalArgumentException(way.path() + " ('" + way.named() + "'): calls and branches lie inside each other at most "
                                + MAX_NESTING + " deep, and this branch goes deeper");
                    }
                    most = Math.max(most, 1 + nesting(way.steps(), processes, calling, depth + 1, heights));
                }
                continue;
            }
            if (w.process() == null) continue;
            Integer height = heights.get(w.process());
            if (height == null) {
                int at = calling.indexOf(w.process());
                if (at >= 0) {
                    throw new IllegalArgumentException(w.path() + ".process" + in(w.named()) + ": process '" + w.process() + "' calls itself: "
                            + String.join(" -> ", calling.subList(at, calling.size())) + " -> " + w.process());
                }
                if (depth == MAX_NESTING) throw tooDeep(w, calling);
                calling.add(w.process());
                height = 1 + nesting(processes.get(w.process()), processes, calling, depth + 1, heights);
                calling.removeLast();
                heights.put(w.process(), height);
            }
            if (depth + height > MAX_NESTING) throw tooDeep(w, calling);
            most = Math.max(most, height);
        }
        return most;
    }

    /** The refusal of the call {@code w} at the end of {@code calling}, which nests processes and ways more than {@link #MAX_NESTING} deep. */
    private static IllegalArgumentException tooDeep(Written w, List<String> calling) {
        List<String> chain = new ArrayList<>(calling);
        chain.add(w.process());
        return new IllegalArgumentException(w.path() + ".process" + in(w.named()) + ": processes run inside each other at most " + MAX_NESTING
                + " deep, and this call goes deeper: " + String.join(" -> ", chain));
    }

    /**
     * Adds {@code entries} to {@code run}, each call as its process's steps, each step with the path {@code prefix} (the ids of
     * the calls that lead to it, each followed by {@code /}) and its own id, and the labels {@code chain} and its own label; a
     * router with branches is followed by the steps of each of its ways in turn, each with the router's and the way's labels in
     * its chain, and its ways go to {@code ways} under its number.
     */
    private static void expand(List<Written> entries, String prefix, List<StepConfig.Label> chain, Map<String, List<Written>> processes,
                               List<StepConfig> run, Map<Integer, List<Way>> ways) {
        for (Written w : entries) {
            List<StepConfig.Label> labels = new ArrayList<>(chain);
            labels.add(w.label());
            if (w.process() != null) {
                expand(processes.get(w.process()), prefix + w.id() + "/", labels, processes, run, ways);
                continue;
            }
            StepConfig step = new StepConfig(run.size() + 1, w.type(), prefix + w.id(), labels, w.retryable(), w.config());
            if (run.size() == MAX_STEPS) {
                throw new IllegalArgumentException("a flow runs at most " + MAX_STEPS + " steps once its processes are expanded; " + w.path()
                        + " ('" + step.label() + "') would be one more");
            }
            run.add(step);
            if (w.ways() == null) continue;
            List<Way> taken = new ArrayList<>(w.ways().size());
            for (WrittenWay way : w.ways()) {
                List<StepConfig.Label> wayLabels = new ArrayList<>(labels);
                wayLabels.add(way.label());
                int first = run.size() + 1;
                expand(way.steps(), prefix, wayLabels, processes, run, ways);
                taken.add(new Way(step.index(), prefix + way.id(), wayLabels, way.when(), first, run.size() + 1));
            }
            ways.put(step.index(), taken);
        }
    }

    /**
     * {@code name}, the key or prop named at {@code path}, unless it starts with {@link Envelope#RESERVED_PREFIX}: then refused,
     * naming the step by its chain {@code named} (empty for none).
     */
    private static String notReserved(String path, String name, String named) {
        if (name.startsWith(Envelope.RESERVED_PREFIX)) {
            throw new IllegalArgumentException(path + " '" + name + "'" + in(named) + " starts with '" + Envelope.RESERVED_PREFIX
                    + "', which is reserved for the platform's own keys and props: name it otherwise");
        }
        return name;
    }

    private static Map<String, Object> section(Map<String, Object> doc, String key) {
        if (!(doc.get(key) instanceof Map<?, ?> m)) throw new IllegalArgumentException(key + " is required and must be an object");
        Map<String, Object> copy = new LinkedHashMap<>();
        m.forEach((k, v) -> copy.put(String.valueOf(k), v));
        return copy;
    }

    private static String string(Map<?, ?> m, String key) { return string(m, key, key); }

    private static String string(Map<?, ?> m, String path, String key) {
        Object v = m.get(key);
        if (!(v instanceof String s) || s.isEmpty()) throw new IllegalArgumentException(path + " is required and must be a non-empty string");
        return s;
    }

    /** A duration string ({@link RetryPolicy#parseDuration}); one that does not parse is refused naming its key. */
    private static Duration duration(Map<?, ?> m, String path, String key) {
        String text = string(m, path, key);
        try {
            return RetryPolicy.parseDuration(text);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(path + ": " + e.getMessage(), e);
        }
    }

    private static Optional<Long> number(Map<?, ?> m, String path, String key) {
        Object v = m.get(key);
        if (v == null) return Optional.empty();
        if (!(v instanceof Number n) || n.longValue() < 0 || (n instanceof Double || n instanceof Float)) {
            throw new IllegalArgumentException(path + " must be a non-negative integer, was " + v);
        }
        return Optional.of(n.longValue());
    }

    private static List<String> strings(Object node) {
        if (node == null) return List.of();
        if (!(node instanceof List<?> list)) throw new IllegalArgumentException("forwardHeaders must be a list of strings");
        List<String> out = new ArrayList<>(list.size());
        for (Object o : list) out.add(String.valueOf(o));
        return out;
    }
}

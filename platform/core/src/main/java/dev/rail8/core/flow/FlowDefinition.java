package dev.rail8.core.flow;

import dev.rail8.api.Envelope;
import dev.rail8.api.StepConfig;
import dev.rail8.api.settings.Direction;
import dev.rail8.core.key.Keys;
import dev.rail8.core.node.Schedule;
import dev.rail8.core.key.Names;
import dev.rail8.core.record.RecordingPolicy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * A flow file as core sees it: a plain map in (the YAML as {@code rail8-schemas} parsed and validated it), a typed definition
 * out. Core does not depend on the schema module, so the parts it needs are checked again here with the same paths in the
 * messages ({@code steps[2]}); a file that passed the schema never fails here, except for a zero {@code saveTimeout} or
 * {@code timeout}, or a {@code timeout} over {@link #MAX_TIMEOUT}, which the schema admits. {@code recording} is the flow's policy (default:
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
 * deep, and a flow runs at most {@link #MAX_STEPS} steps. The key of an {@code extractKey}, the prop of a {@code route}, the
 * {@code byProp} of a {@code to} and {@code partitionBy} may not start with {@link Envelope#RESERVED_PREFIX}, the platform's own.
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
                             List<StepConfig> steps, Optional<AdapterUse> sender) {

    /** Keys of a step entry that are the step's shape, not its configuration. */
    private static final Set<String> STRUCTURAL = Set.of("type", "id", "name", "retryable");

    /** The option of a step that names a key or a prop, by the step's type: none of them may start with {@link Envelope#RESERVED_PREFIX}. */
    private static final Map<String, String> NAMES_A_KEY_OR_PROP = Map.of("extractKey", "key", "route", "prop", "to", "byProp");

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
        List<StepConfig> steps = steps(doc.get("steps"), doc.get("processes"));
        steps.forEach(FlowDefinition::retryOnSendOnly);
        if (named) steps.forEach(FlowDefinition::sendStep);
        return new FlowDefinition(
                id, string(doc, "version"), named ? id + "/" + AdapterUse.SENDER : string(from, "from.endpoint", "endpoint"), string(delivery, "delivery.mode", "mode"),
                delivery.get("saveTimeout") == null ? DEFAULT_SAVE_TIMEOUT : duration(delivery, "delivery.saveTimeout", "saveTimeout"),
                delivery.get("timeout") == null ? DEFAULT_TIMEOUT : duration(delivery, "delivery.timeout", "timeout"),
                number(limits, "limits.maxBodyBytes", "maxBodyBytes").orElseThrow(() -> new IllegalArgumentException("limits.maxBodyBytes is required")),
                number(limits, "limits.maxInFlight", "maxInFlight"), number(limits, "limits.maxInFlightBytes", "maxInFlightBytes"),
                Optional.ofNullable(doc.get("partitionBy")).map(Object::toString).map(p -> notReserved("partitionBy", p)),
                strings(doc.get("forwardHeaders")), retry(doc.get("retry")), retries(delivery.get("retries")), RecordingPolicy.from(doc.get("recording"), RecordingPolicy.DEFAULT), steps,
                named ? Optional.of(sender(from)) : Optional.empty());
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
     * of the process it names in {@code processesNode} (the flow's {@code processes}, may be null), numbered 1.. in run order, each
     * with its path and labels from the outermost call. The ids of all the lists are unique together: of two entries with one id,
     * the later is refused, the flow's own steps read first and then each process's in turn. Every process is checked, called or not; a process that calls itself, directly or through
     * others, is refused, and so are processes nested more than {@link #MAX_NESTING} deep and a run of more than
     * {@link #MAX_STEPS} steps, at the call or step that would pass the cap.
     */
    private static List<StepConfig> steps(Object stepsNode, Object processesNode) {
        Map<String, Object> declared = processesNode == null ? Map.of() : declared(processesNode);
        Map<String, List<Written>> processes = new LinkedHashMap<>();
        Map<String, String> ids = new HashMap<>();   // each id to the entry that has it, by place and label
        List<Written> flow = written(stepsNode, "steps", declared.keySet(), ids);
        declared.forEach((name, steps) -> processes.put(name, written(steps, "processes." + name + ".steps", declared.keySet(), ids)));
        Map<String, Integer> heights = new HashMap<>();
        nesting(flow, processes, new ArrayList<>(), heights);
        processes.forEach((name, steps) -> {
            if (!heights.containsKey(name)) heights.put(name, 1 + nesting(steps, processes, new ArrayList<>(List.of(name)), heights));
        });
        List<StepConfig> run = new ArrayList<>();
        expand(flow, "", List.of(), processes, run);
        return run;
    }

    /** A step entry as written at {@code path}, with its id and label: a step, or a call of the process {@code process} (null for a step). */
    private record Written(String path, String type, String id, StepConfig.Label label, boolean retryable, Map<String, Object> config, String process) { }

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
     * and for a call the process it calls. Each id is checked and recorded in {@code ids}, the file's, against its entry; an id
     * that is there already is refused naming both entries. A {@code process} step takes only {@code type}, {@code id},
     * {@code name} and {@code process}, which must be one of {@code processes}. The key or prop a step names may not start with
     * {@link Envelope#RESERVED_PREFIX}.
     */
    private static List<Written> written(Object node, String path, Set<String> processes, Map<String, String> ids) {
        if (!(node instanceof List<?> list) || list.isEmpty()) throw new IllegalArgumentException(path + " must be a non-empty list");
        List<Written> entries = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            String at = path + "[" + i + "]";
            if (!(list.get(i) instanceof Map<?, ?> m)) throw new IllegalArgumentException(at + " must be an object");
            String type = string(m, at + ".type", "type");
            String process = null;
            if (PROCESS.equals(type)) {
                for (Object key : m.keySet()) {
                    if (!CALL.contains(String.valueOf(key))) {
                        throw new IllegalArgumentException(at + " runs a process and takes only type, id, name and process, not " + key);
                    }
                }
                process = string(m, at + ".process", "process");
                if (!processes.contains(process)) throw new IllegalArgumentException(at + ".process '" + process + "' names no process of this flow");
            }
            StepConfig.Label label = new StepConfig.Label(name(m, at), type, Optional.ofNullable(process));
            String id = id(m, at, label, ids);
            if (process != null) {
                entries.add(new Written(at, type, id, label, false, Map.of(), process));
                continue;
            }
            Map<String, Object> config = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String key = String.valueOf(e.getKey());
                if (!STRUCTURAL.contains(key) && e.getValue() != null) config.put(key, e.getValue());
            }
            String option = NAMES_A_KEY_OR_PROP.get(type);
            if (option != null && config.get(option) instanceof String keyOrProp) notReserved(at + "." + option, keyOrProp);
            entries.add(new Written(at, type, id, label, Boolean.TRUE.equals(m.get("retryable")), config, null));
        }
        return entries;
    }

    /**
     * The {@code name} of the entry {@code m} at {@code at}, empty when it has none. A name is text under the flow title's rule:
     * 1 to {@value Names#MAX_NAME} characters, no space at either end, no control or format character; any other is refused.
     */
    private static Optional<String> name(Map<?, ?> m, String at) {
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
        if (problem != null) throw new IllegalArgumentException(at + ".name " + problem + "; a step's name is text for people, as a flow's title is");
        return Optional.of((String) name);
    }

    private static boolean edgeSpace(int c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    /**
     * The {@code id} of the entry {@code m} at {@code at}, whose label is {@code label}, recorded in {@code ids} against it. One
     * missing, of another form than {@link StepIds#FORM}, or that {@code ids} already holds is refused.
     */
    private static String id(Map<?, ?> m, String at, StepConfig.Label label, Map<String, String> ids) {
        String here = at + " ('" + label.text() + "')";
        Object id = m.get("id");
        if (id == null) throw new IllegalArgumentException(here + " has no id; flows get their ids from the editor");
        if (!StepIds.isId(id)) {
            throw new IllegalArgumentException(at + ".id '" + id + "' ('" + label.text() + "') is no step id: 6 characters, a to z and 0 to 9,"
                    + " the first a letter; flows get their ids from the editor");
        }
        String first = ids.putIfAbsent((String) id, here);
        if (first != null) {
            throw new IllegalArgumentException(at + ".id '" + id + "' ('" + label.text() + "') is the id of " + first + " too; a step's id is"
                    + " unique in its flow file: open the flow in the editor, which gives one of them a new id");
        }
        return (String) id;
    }

    /**
     * The most processes that a call among {@code entries} runs inside each other, the called one counted; 0 when none calls one.
     * {@code calling} is the chain of processes that led to {@code entries}; {@code heights} holds that number for each process
     * already followed to its end, so each is followed once. Refuses a call of a process on {@code calling}, naming the cycle, and
     * a call that nests processes more than {@link #MAX_NESTING} deep, naming the chain.
     */
    private static int nesting(List<Written> entries, Map<String, List<Written>> processes, List<String> calling, Map<String, Integer> heights) {
        int most = 0;
        for (Written w : entries) {
            if (w.process() == null) continue;
            Integer height = heights.get(w.process());
            if (height == null) {
                int at = calling.indexOf(w.process());
                if (at >= 0) {
                    throw new IllegalArgumentException(w.path() + ".process: process '" + w.process() + "' calls itself: "
                            + String.join(" -> ", calling.subList(at, calling.size())) + " -> " + w.process());
                }
                if (calling.size() == MAX_NESTING) throw tooDeep(w, calling);
                calling.add(w.process());
                height = 1 + nesting(processes.get(w.process()), processes, calling, heights);
                calling.removeLast();
                heights.put(w.process(), height);
            }
            if (calling.size() + height > MAX_NESTING) throw tooDeep(w, calling);
            most = Math.max(most, height);
        }
        return most;
    }

    /** The refusal of the call {@code w} at the end of {@code calling}, which nests processes more than {@link #MAX_NESTING} deep. */
    private static IllegalArgumentException tooDeep(Written w, List<String> calling) {
        List<String> chain = new ArrayList<>(calling);
        chain.add(w.process());
        return new IllegalArgumentException(w.path() + ".process: processes run inside each other at most " + MAX_NESTING
                + " deep, and this call goes deeper: " + String.join(" -> ", chain));
    }

    /**
     * Adds {@code entries} to {@code run}, each call as its process's steps, each step with the path {@code prefix} (the ids of
     * the calls that lead to it, each followed by {@code /}) and its own id, and the labels {@code chain} and its own label.
     */
    private static void expand(List<Written> entries, String prefix, List<StepConfig.Label> chain, Map<String, List<Written>> processes,
                               List<StepConfig> run) {
        for (Written w : entries) {
            List<StepConfig.Label> labels = new ArrayList<>(chain);
            labels.add(w.label());
            if (w.process() != null) {
                expand(processes.get(w.process()), prefix + w.id() + "/", labels, processes, run);
                continue;
            }
            StepConfig step = new StepConfig(run.size() + 1, w.type(), prefix + w.id(), labels, w.retryable(), w.config());
            if (run.size() == MAX_STEPS) {
                throw new IllegalArgumentException("a flow runs at most " + MAX_STEPS + " steps once its processes are expanded; " + w.path()
                        + " ('" + step.label() + "') would be one more");
            }
            run.add(step);
        }
    }

    /** {@code name}, the key or prop named at {@code path}, unless it starts with {@link Envelope#RESERVED_PREFIX}: then refused. */
    private static String notReserved(String path, String name) {
        if (name.startsWith(Envelope.RESERVED_PREFIX)) {
            throw new IllegalArgumentException(path + " '" + name + "' starts with '" + Envelope.RESERVED_PREFIX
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

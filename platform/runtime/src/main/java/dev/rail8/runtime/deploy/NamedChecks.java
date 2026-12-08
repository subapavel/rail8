package dev.rail8.runtime.deploy;

import dev.rail8.api.Component;
import dev.rail8.api.Connection;
import dev.rail8.api.Inbound;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.core.flow.AdapterUse;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.key.Keys;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.runtime.config.ConnectionState;
import dev.rail8.runtime.config.Environment;
import dev.rail8.runtime.deploy.DeploymentStore.Configuration;
import dev.rail8.runtime.deploy.DeploymentStore.ConnectionUse;
import dev.rail8.runtime.deploy.DeploymentStore.Reached;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * The checks of a deploy of what names connections: its flows of {@code schemaVersion: 2}, the senders of the pool, and the
 * configuration of the environment, which defines every system and connection. Every problem is one line naming the flow, the
 * step, the key, the field and the environment, never a value of a connection.
 */
final class NamedChecks {

    /** What a probe connection's server fields hold: a polled place is compared within one connection, never with its values. */
    private static final String PROBE = "connection";

    /**
     * What a deploy reads of the pool and of the environment, under the pool's lock.
     *
     * @param environment the environment's name
     * @param snapshot    the configuration the node holds now
     * @param uses        the connections the pool's deployed and retiring flows reach
     */
    record Pooled(String environment, Environment.Snapshot snapshot, List<ConnectionUse> uses) {
        Pooled {
            uses = List.copyOf(uses);
        }
    }

    private NamedChecks() {}

    /**
     * The problems of the flow {@code id} of {@code schemaVersion: 2} on its own: each use's adapter on this node and serving its
     * direction, a connection named exactly when the adapter connects in it, its settings against the adapter's flow form, and a
     * sender's schedule given exactly when its adapter receives in rounds.
     */
    static List<String> flow(String id, FlowDefinition def, Map<String, Component> components) {
        List<String> problems = new ArrayList<>();
        for (AdapterUse use : def.uses()) {
            String where = "flow '" + id + "' " + use.label();
            String direction = use.direction().name().toLowerCase(Locale.ROOT);
            Component component = components.get(use.adapter());
            if (component == null) {
                problems.add(where + ": no adapter '" + use.adapter() + "' on this node");
                continue;
            }
            Forms forms = component.forms();
            if (!forms.serves(use.direction())) {
                problems.add(where + ": the adapter '" + use.adapter() + "' does not serve the " + direction + " direction");
                continue;
            }
            boolean connects = forms.connects(use.direction());
            if (connects && use.connection().isEmpty()) {
                problems.add(where + ": the adapter '" + use.adapter() + "' reaches a connection in the " + direction + " direction: name it");
            } else if (!connects && use.connection().isPresent()) {
                problems.add(where + ": the adapter '" + use.adapter() + "' reaches no connection in the " + direction + " direction: name none");
            }
            for (Settings.Problem p : forms.flow().check(use.settings(), use.direction())) {
                problems.add(where + " settings." + field(p.path()) + ": " + p.message());
            }
            if (use.direction() == Direction.IN) {
                boolean rounds = component instanceof AdapterComponent a && a.receiveMode().orElse(null) == Mode.ROUNDS;
                if (rounds && use.schedule().isEmpty()) {
                    problems.add(where + ": the adapter '" + use.adapter() + "' receives in rounds: give it a schedule (from.schedule: every, or at with zone)");
                } else if (!rounds && use.schedule().isPresent()) {
                    problems.add(where + ".schedule: the adapter '" + use.adapter() + "' does not receive in rounds: only one that does takes a schedule");
                }
            }
        }
        return problems;
    }

    /**
     * The place the sender of {@code def}, through {@code component}, polls within its connection; empty when it does not poll.
     * Asked of a connection that holds no value of the environment: two senders on one connection poll one place when their
     * settings name one.
     *
     * @throws RuntimeException the adapter cannot say which place it polls: it threw, or answered null
     */
    static Optional<String> polled(Component component, FlowDefinition def, AdapterUse sender) {
        Settings form = component.forms().connection();
        Map<String, Object> values = new LinkedHashMap<>(form.defaults(Direction.IN));
        for (String server : form.servers()) values.putIfAbsent(server, PROBE);
        Connection probe = new Connection(sender.connection().orElseThrow(), values, Map.of());
        Inbound in = new Inbound(def.id(), Optional.of(probe), sender.settings(), def.maxBodyBytes());
        return Objects.requireNonNull(component.polledPlace(in), "polledPlace answered null");
    }

    /**
     * The checks of package {@code name}'s flows of {@code schemaVersion: 2} ({@code flows}, by local id) across the pool and the
     * environment; each problem a line in {@code problems}. Without {@code pooled} (a validate, a restore, a follow) only what the
     * package holds is checked: no environment and no sender of another package. Answers what the deploy's record writes, with
     * {@code pooled}; null without.
     */
    static Configuration check(String name, Map<String, FlowDefinition> flows, Map<String, Component> components, Secrets secrets,
                               Optional<Pooled> pooled, List<String> problems) {
        List<ConnectionUse> uses = new ArrayList<>();
        flows.forEach((id, def) -> {
            for (AdapterUse use : def.uses()) {
                if (use.connection().isEmpty()) continue;
                String key = use.connection().get();
                String where = "flow '" + id + "' " + use.label() + " connection '" + key + "'";
                Component component = components.get(use.adapter());
                Optional<String> polled = Optional.empty();
                if (use.direction() == Direction.IN && component != null) {
                    try {
                        polled = polled(component, def, use);
                    } catch (RuntimeException unanswered) {
                        problems.add(where + ": the adapter '" + use.adapter() + "' cannot say which place it polls: "
                                + Objects.toString(unanswered.getMessage(), unanswered.toString()));
                    }
                }
                ConnectionUse u = new ConnectionUse(name, def.id(), use.step(), key, use.adapter(), use.direction() == Direction.IN ? "in" : "out", false, polled);
                if (!uses.contains(u)) uses.add(u);   // steps of one name sending through one connection are one use
            }
        });
        twoSenders(name, uses, pooled.map(Pooled::uses).orElse(List.of()), problems);
        if (pooled.isEmpty()) return null;
        return environment(uses, flows, components, secrets, pooled.get(), problems);
    }

    /**
     * No two senders poll one connection at one place: in this package, or this package and a deployed flow of another. A
     * retiring flow, whose uses the pool keeps under its own id, only drains its work and polls nothing.
     */
    private static void twoSenders(String name, List<ConnectionUse> mine, List<ConnectionUse> pool, List<String> problems) {
        Map<String, String> taken = new LinkedHashMap<>();   // by connection and place: the flow that polls it
        for (ConnectionUse u : pool) {
            boolean retiring = u.deployment().equals(u.flow());
            if (u.polled().isPresent() && !u.deployment().equals(name) && !retiring) {
                taken.putIfAbsent(u.connection() + " " + u.polled().get(), u.flow());
            }
        }
        for (ConnectionUse u : mine) {
            if (u.polled().isEmpty()) continue;
            String other = taken.putIfAbsent(u.connection() + " " + u.polled().get(), u.flow());
            if (other != null) {
                problems.add("flow '" + u.flow() + "' from connection '" + u.connection() + "': it polls the place the flow '" + other
                        + "' polls: two senders never poll one place of a connection");
            }
        }
    }

    /**
     * The configuration of the environment as {@code pooled} holds it, for every connection the flows reach: set for its
     * adapter and complete for each direction it is used in, every secret it names set, and its system's instance name. Answers
     * what the record writes.
     */
    private static Configuration environment(List<ConnectionUse> uses, Map<String, FlowDefinition> flows, Map<String, Component> components,
                                             Secrets secrets, Pooled pooled, List<String> problems) {
        Environment.Snapshot snapshot = pooled.snapshot();
        Map<String, Reached> reached = new TreeMap<>();
        Map<String, Boolean> named = new TreeMap<>();
        Set<String> lines = new LinkedHashSet<>();
        flows.forEach((id, def) -> {
            for (AdapterUse use : def.uses()) {
                if (use.connection().isEmpty() || !components.containsKey(use.adapter())) continue;
                String key = use.connection().get();
                String where = "flow '" + id + "' " + use.label() + " connection '" + key + "' in the environment '" + pooled.environment() + "'";
                Optional<ConnectionState> state = snapshot.connection(key);
                state.ifPresent(s -> reached.put(key, new Reached(s.version(), s.stopped().isPresent())));
                Optional<Reason> problem = Serving.problem(snapshot, key, use.adapter(), use.direction(), components, secrets, false);
                problem.ifPresent(p -> lines.add(where + ": " + p.text()));
                String system = Keys.systemOf(key);
                boolean hasName = snapshot.instanceName(system).isPresent();
                named.put(system, hasName);
                if (!hasName) lines.add("flow '" + id + "' " + use.label() + " system '" + system + "' has no instance name in the environment '"
                        + pooled.environment() + "'");
            }
        });
        problems.addAll(lines);
        return new Configuration(snapshot.generation(), uses, reached, named);
    }

    /** The field a problem's JSON pointer names. */
    private static String field(String pointer) {
        String name = pointer.startsWith("/") ? pointer.substring(1) : pointer;
        return name.replace("~1", "/").replace("~0", "~");
    }
}

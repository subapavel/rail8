package dev.rail8.runtime.deploy;

import dev.rail8.api.Component;
import dev.rail8.api.Connection;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.EndpointConfig;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.core.flow.EndpointUse;
import dev.rail8.runtime.config.ConnectionState;
import dev.rail8.runtime.config.Environment;
import dev.rail8.runtime.config.Ref;
import dev.rail8.runtime.config.StoredEnvironment;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether a connection of one snapshot of the environment can serve a use of one adapter in one direction, and the
 * {@link Connection} it hands that adapter. A reason names the connection's fields and its stop, never a value.
 */
final class Serving {

    /** The field of a connection's values that the platform reads, never the adapter. */
    static final String ALLOWED_HOSTS = "allowedHosts";
    private static final String REFERENCE = "secret://";
    private static final String LEFT_OUT = "left out by this node: ";
    /** The reason the node leaves out an object of a format it does not read ({@link StoredEnvironment#unread}). */
    private static final Pattern UNREAD = Pattern.compile("its format ([0-9]{1,9}) is not one this node reads");
    /** The most fields an incomplete connection's phrase names: two placeholders each, with the connection and the direction. */
    static final int MAX_NAMED_FIELDS = 7;

    private Serving() {}

    /**
     * Why the connection {@code key} of {@code snapshot} cannot serve a use of {@code adapter} in {@code direction}: not set, left
     * out by this node (naming why), stopped (by whom and when), set for another adapter, incomplete (naming the fields), or a
     * secret its values name not set or not readable; empty when it can serve. A stop counts only when {@code stopCounts}: a
     * deploy through a stopped connection is not refused, its sends are.
     */
    static Optional<Reason> problem(Environment.Snapshot snapshot, String key, String adapter, Direction direction,
                                    Map<String, Component> components, Secrets secrets, boolean stopCounts) {
        Optional<ConnectionState> held = snapshot.connection(key);
        if (held.isEmpty()) {
            String why = snapshot.leftOut().get(Ref.connection(key));
            return Optional.of(why == null ? Reason.of("unset", "not set") : leftOut(why));
        }
        ConnectionState state = held.get();
        if (stopCounts && state.stopped().isPresent()) {
            ConnectionState.Stop stop = state.stopped().get();
            return Optional.of(Reason.of("stopped", "stopped by {by} at {at}", "by", stop.by(), "at", stop.at().toString()));
        }
        if (!state.adapter().equals(adapter)) {
            return Optional.of(Reason.of("adapter", "set for the adapter '{adapter}', not '{expected}'", "adapter", state.adapter(), "expected", adapter));
        }
        if (!(state instanceof ConnectionState.Values values)) {
            return Optional.of(Reason.of("mocked", "left out by this node: it is mocked, and this node serves no mocked connection yet"));
        }
        Component component = components.get(adapter);
        if (component == null) return Optional.of(Reason.of("no-adapter", "left out by this node: no adapter '{adapter}' on this node", "adapter", adapter));
        return lacks(component.forms(), direction, values.values(), secrets);
    }

    /** A connection the node left out for {@code why}: one of the node's own reasons by its code, any other as plain English. */
    private static Reason leftOut(String why) {
        if (why.equals(StoredEnvironment.NOT_VERIFIED)) return Reason.of("binding", LEFT_OUT + StoredEnvironment.NOT_VERIFIED);
        if (why.equals(StoredEnvironment.MOCKS_REFUSED)) return Reason.of("mocks-refused", LEFT_OUT + StoredEnvironment.MOCKS_REFUSED);
        Matcher unread = UNREAD.matcher(why);
        if (unread.matches()) return Reason.of("format", LEFT_OUT + "its format {format} is not one this node reads", "format", Integer.parseInt(unread.group(1)));
        return Reason.plain(LEFT_OUT + why);
    }

    /**
     * What {@code values} lack for {@code direction} of an adapter with {@code forms}: the fields its connection form refuses, then
     * a secret a field names that cannot be read as a kind the field takes; empty when nothing.
     */
    static Optional<Reason> lacks(Forms forms, Direction direction, Map<String, Object> values, Secrets secrets) {
        String name = direction.name().toLowerCase(Locale.ROOT);
        if (!forms.connects(direction)) return Optional.of(Reason.of("direction", "set for an adapter that connects in no {direction} direction", "direction", name));
        Settings form = forms.connection();
        Map<String, Object> checked = new LinkedHashMap<>(values);
        checked.remove(ALLOWED_HOSTS);
        List<Map.Entry<String, String>> fields = new ArrayList<>();
        Set<String> otherDirection = new HashSet<>();
        for (Settings.Problem p : form.check(checked, direction)) {
            String field = field(p.path());
            if (p.code().equals(Settings.Problem.DIRECTION)) otherDirection.add(field);
            else fields.add(Map.entry(field, p.code()));
        }
        if (!fields.isEmpty()) return Optional.of(incomplete(name, fields));
        for (String field : form.secrets()) {
            if (otherDirection.contains(field) || !(checked.get(field) instanceof String s) || !s.startsWith(REFERENCE)) continue;
            Optional<Reason> problem = secrets.reason(s, form.kinds(field));
            if (problem.isPresent()) return Optional.of(problem.get().led("not set: its field '{setting}': ", "setting", dev.rail8.api.text.Ref.setting(field)));
        }
        return Optional.empty();
    }

    /**
     * The connection is incomplete for {@code direction}: each problem of {@code fields}, a field and its code. Its phrase
     * names each field as a numbered pair of placeholders, {@code field<n>} and {@code code<n>}, for at most
     * {@value #MAX_NAMED_FIELDS} fields. More fields, or a problem of no one field (such as one of two fields required, whose
     * field is empty), are plain English.
     */
    static Reason incomplete(String direction, List<Map.Entry<String, String>> fields) {
        List<String> listed = new ArrayList<>();
        fields.forEach(f -> listed.add(f.getKey() + " (" + f.getValue() + ")"));
        String text = "incomplete for the " + direction + " direction: ";
        if (fields.size() > MAX_NAMED_FIELDS || fields.stream().anyMatch(f -> f.getKey().isEmpty())) return Reason.plain(text + String.join(", ", listed));
        List<String> parts = new ArrayList<>();
        List<Object> args = new ArrayList<>(List.of("direction", direction));
        int n = 0;
        for (Map.Entry<String, String> e : fields) {
            n++;
            parts.add("{field" + n + "} ({code" + n + "})");
            args.addAll(List.of("field" + n, dev.rail8.api.text.Ref.setting(e.getKey()), "code" + n, e.getValue()));
        }
        return Reason.of("incomplete", "incomplete for the {direction} direction: " + String.join(", ", parts), args.toArray());
    }

    /**
     * The connection {@code key} with {@code values} as an adapter with {@code forms} gets it for {@code direction}: the connection
     * form's fields with their defaults, each secret field a live handle of the secret its reference names, which {@code handed}
     * is told.
     */
    static Connection connection(String key, String adapter, Forms forms, Direction direction, Map<String, Object> values, Secrets secrets,
                                 java.util.function.Consumer<String> handed) {
        Map<String, Object> options = new LinkedHashMap<>(values);
        options.remove(ALLOWED_HOSTS);
        EndpointConfig cfg = new EndpointConfig(key, URI.create(adapter + "://" + key), options);
        return EndpointUse.connection(forms, direction, cfg, (reference, kinds) -> {
            handed.accept(reference);
            return secrets.live(reference, kinds);
        }).orElseThrow();
    }

    /** The field a problem's JSON pointer names: {@code /name} unescaped. */
    private static String field(String pointer) {
        String name = pointer.startsWith("/") ? pointer.substring(1) : pointer;
        return name.replace("~1", "/").replace("~0", "~");
    }
}

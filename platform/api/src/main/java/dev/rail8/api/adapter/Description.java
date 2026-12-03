package dev.rail8.api.adapter;

import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What an adapter is and offers: its type, the api version it was built against, its two forms and its sides. Immutable,
 * and built only through {@link #of}, so a later declaration is a new builder method with a default.
 *
 * @since 0.5
 */
public final class Description {

    private static final Pattern TYPE = Pattern.compile("[a-z][a-z0-9-]{0,31}");
    private static final Pattern API = Pattern.compile("\\d{1,4}\\.\\d{1,4}");
    private static final Set<String> PLATFORM_TYPES = Set.of("mock", "rail8", "step");
    private static final List<String> PLATFORM_PREFIXES = List.of("rail8.", "step.");

    private final String type;
    private final String api;
    private final Forms forms;
    private final @Nullable ReceiveSide receive;
    private final @Nullable SendSide send;

    private Description(String type, String api, Forms forms, @Nullable ReceiveSide receive, @Nullable SendSide send) {
        this.type = type;
        this.api = api;
        this.forms = forms;
        this.receive = receive;
        this.send = send;
    }

    /**
     * The builder of the description of the adapter type {@code type}: a lower-case letter, then at most 31 lower-case
     * letters, digits or dashes. {@code mock}, {@code rail8}, {@code step} and the prefixes {@code rail8.} and {@code step.}
     * are the platform's.
     *
     * @param api pass {@link Adapter#API}
     */
    public static Builder of(String type, String api) {
        return new Builder(Objects.requireNonNull(type, "type"), Objects.requireNonNull(api, "api"));
    }

    /** The adapter type, as a flow names it. */
    public String type() { return type; }

    /** The api version the adapter was built against, {@code major.minor}. */
    public String api() { return api; }

    /** The two forms and the directions the adapter serves. */
    public Forms forms() { return forms; }

    /** The receive side, when the adapter receives. */
    public Optional<ReceiveSide> receive() { return Optional.ofNullable(receive); }

    /** The send side, when the adapter sends. */
    public Optional<SendSide> send() { return Optional.ofNullable(send); }

    @Override
    public String toString() {
        return "Description[" + type + ", api " + api + (receive != null ? ", receives" : "") + (send != null ? ", sends" : "") + "]";
    }

    /**
     * Collects a description; {@link #build()} checks it whole.
     *
     * @since 0.5
     */
    public static final class Builder {

        private final String type;
        private final String api;
        private @Nullable Forms forms;
        private @Nullable ReceiveSide receive;
        private @Nullable SendSide send;

        private Builder(String type, String api) {
            this.type = type;
            this.api = api;
        }

        /**
         * The adapter's two forms: the connection form, the flow form, and the reach of each direction it serves, with the
         * difference between {@link Settings#NONE} and a described empty form. Each form keeps its own rules.
         */
        public Builder forms(Forms forms) {
            this.forms = Objects.requireNonNull(forms, "forms");
            return this;
        }

        /** The receive side. */
        public Builder receive(ReceiveSide side) {
            this.receive = Objects.requireNonNull(side, "side");
            return this;
        }

        /** The send side. */
        public Builder send(SendSide side) {
            this.send = Objects.requireNonNull(side, "side");
            return this;
        }

        /**
         * The description.
         *
         * @throws IllegalArgumentException naming every problem at once: a type or an api version not of their form, a type
         *                                  of the platform's, no forms, no side, a side the forms do not serve or a direction
         *                                  served without its side, a field a side names that is not in its form or does not
         *                                  serve the side's direction, a place on a side that does not hold one, a
         *                                  {@link Mode#CONNECTION} side without one, and a listener on a side that does not
         *                                  listen or two listeners on one side
         */
        public Description build() {
            List<String> problems = new ArrayList<>();
            if (!TYPE.matcher(type).matches()) {
                problems.add("the type '" + type + "' is not a lower-case letter followed by at most 31 lower-case letters, digits or dashes");
            }
            if (PLATFORM_TYPES.contains(type) || PLATFORM_PREFIXES.stream().anyMatch(type::startsWith)) {
                problems.add("the type '" + type + "' is the platform's");
            }
            if (!API.matcher(api).matches()) problems.add("the api version '" + api + "' is not major.minor");
            if (receive == null && send == null) problems.add("no side: an adapter receives, sends or both");
            if (forms == null) {
                problems.add("no forms");
            } else {
                Forms f = forms;
                if (f.serves(Direction.IN) != (receive != null)) {
                    problems.add(receive == null ? "the forms serve the in direction, but there is no receive side"
                            : "there is a receive side, but the forms do not serve the in direction");
                }
                if (f.serves(Direction.OUT) != (send != null)) {
                    problems.add(send == null ? "the forms serve the out direction, but there is no send side"
                            : "there is a send side, but the forms do not serve the out direction");
                }
                if (receive != null) receiveProblems(f, receive, problems);
                if (send != null) sendProblems(f, send, problems);
            }
            if (!problems.isEmpty()) throw new IllegalArgumentException("adapter '" + type + "': " + String.join("; ", problems));
            return new Description(type, api, Objects.requireNonNull(forms), receive, send);
        }

        private static void receiveProblems(Forms f, ReceiveSide side, List<String> problems) {
            boolean ownPort = side.listenHost().isPresent();
            if ((side.isOnNodePort() || ownPort) && side.mode() != Mode.LISTENS) {
                problems.add("the receive side listens, but its mode is " + side.mode());
            }
            if (side.isOnNodePort() && ownPort) problems.add("the receive side listens both on the node's HTTP port and on a port of its own");
            if (!side.placeFields().isEmpty() && side.mode() == Mode.LISTENS) problems.add("a receive side that listens holds no place");
            if (side.mode() == Mode.CONNECTION && side.placeFields().isEmpty()) problems.add("a CONNECTION receive side names its place");
            side.listenHost().ifPresent(h -> inForm(f.flow(), "flow", h, Direction.IN, "listensOn", problems));
            side.listenPort().ifPresent(p -> inForm(f.flow(), "flow", p, Direction.IN, "listensOn", problems));
            side.internalAddress().ifPresent(a -> inForm(f.flow(), "flow", a, Direction.IN, "internal", problems));
            for (Field<?> p : side.placeFields()) {
                if (!f.flow().has(p.name()) && !f.connection().has(p.name())) problems.add("place: field '" + p.name() + "' is in neither form");
                else if (!p.serves(Direction.IN)) problems.add("place: field '" + p.name() + "' does not serve the in direction");
            }
        }

        private static void sendProblems(Forms f, SendSide side, List<String> problems) {
            side.targetUrl().ifPresent(u -> inForm(f.connection(), "connection", u, Direction.OUT, "target", problems));
            side.targetHost().ifPresent(h -> inForm(f.connection(), "connection", h, Direction.OUT, "target", problems));
            side.targetPort().ifPresent(p -> inForm(f.connection(), "connection", p, Direction.OUT, "target", problems));
            side.internalAddress().ifPresent(a -> inForm(f.flow(), "flow", a, Direction.OUT, "internal", problems));
        }

        private static void inForm(Settings form, String formName, Field<?> field, Direction direction, String what, List<String> problems) {
            if (!form.has(field.name())) {
                problems.add(what + ": field '" + field.name() + "' is not in the " + formName + " form");
            } else if (!field.serves(direction)) {
                problems.add(what + ": field '" + field.name() + "' does not serve the " + (direction == Direction.IN ? "in" : "out") + " direction");
            }
        }
    }
}

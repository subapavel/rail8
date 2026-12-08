package dev.rail8.api.adapter;

import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.api.text.Phrase;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What an adapter is and offers: its type, the api version it was built against, its two forms, its sides, and its own texts
 * beside its forms: its title and the phrases it says. Immutable, and built only through {@link #of}, so a later declaration
 * is a new builder method with a default.
 *
 * <p>The keys of its own texts come from its type: {@code <type>.title} for the title and {@code <type>.phrase.<code>} for a
 * phrase. A translation of either, in the adapter's texts files, is an ICU message; the title itself is plain text, and a
 * template is in {@link Phrase}'s syntax, {@code {name}} placeholders with every other character literal.
 *
 * @since 0.5
 */
public final class Description {

    private static final Pattern TYPE = Pattern.compile("[a-z][a-z0-9-]{0,31}");
    private static final Pattern API = Pattern.compile("\\d{1,4}\\.\\d{1,4}");
    private static final Set<String> PLATFORM_TYPES = Set.of("mock", "rail8", "step");
    private static final List<String> PLATFORM_PREFIXES = List.of("rail8.", "step.");
    private static final Pattern CODE = Pattern.compile("[a-z][a-z0-9]*(-[a-z0-9]+)*");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-zA-Z][a-zA-Z0-9]*)}");
    private static final int MAX_TITLE = 64;
    private static final int MAX_CODE = 64;
    private static final int MAX_TEMPLATE = 512;
    private static final int MAX_PLACEHOLDERS = 16;
    private static final int MAX_PHRASES = 256;
    private static final int MAX_CONDITION = 32;
    private static final int MAX_CONDITIONS = 16;
    private static final int MAX_LABEL = 64;
    private static final long MAX_RETRY_CODE = 999_999_999L;
    private static final int MAX_CODES = 256;
    private static final Pattern CODES = Pattern.compile("\\d{1,9}(-\\d{1,9})?(,\\d{1,9}(-\\d{1,9})?)*");

    private final String type;
    private final String api;
    private final Forms forms;
    private final @Nullable ReceiveSide receive;
    private final @Nullable SendSide send;
    private final @Nullable String title;
    private final Map<String, String> phrases;

    private Description(String type, String api, Forms forms, @Nullable ReceiveSide receive, @Nullable SendSide send, @Nullable String title,
                        Map<String, String> phrases) {
        this.type = type;
        this.api = api;
        this.forms = forms;
        this.receive = receive;
        this.send = send;
        this.title = title;
        this.phrases = phrases;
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

    /** The name people read for the adapter, in English, such as {@code SFTP}; empty when it declares none. */
    public Optional<String> title() { return Optional.ofNullable(title); }

    /** Each phrase the adapter declares, its code to its English template, in the order declared; unmodifiable. */
    public Map<String, String> phrases() { return phrases; }

    /**
     * The declared phrase {@code code}, with the arguments as pairs of a placeholder's name and its argument: the same as
     * {@link Phrase#of} with the declared template. A code the adapter does not declare makes a phrase without a template,
     * which is malformed. Never throws.
     */
    public Phrase say(String code, Object... nameArgPairs) {
        return Phrase.of(code, phrases.get(code), nameArgPairs);
    }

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
        private final List<String> titles = new ArrayList<>(1);
        private final Map<String, String> phrases = new LinkedHashMap<>();
        private final Set<String> twice = new HashSet<>();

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
         * The adapter's title, the name people read for it, in English and plain text: such as {@code SFTP}, {@code HTTP} or
         * {@code Direct call}. Given once, of at most 64 characters, with no control character and no brace.
         */
        public Builder title(String english) {
            titles.add(Objects.requireNonNull(english, "english"));
            return this;
        }

        /**
         * One phrase the adapter says: its {@code code}, kebab case of at most 64 characters, and its English {@code template}
         * in {@link Phrase}'s syntax, of at most 512 characters, with at most 16 distinct placeholders and no brace that is
         * not part of one. One call per code; at most 256 phrases.
         */
        public Builder phrase(String code, String template) {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(template, "template");
            if (phrases.putIfAbsent(code, template) != null) twice.add(code);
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
         *                                  listen or two listeners on one side; a title given twice, blank, over 64
         *                                  characters, or holding a control character or a brace; a phrase's code not in
         *                                  kebab case, over 64 characters or declared twice; a template blank, over 512
         *                                  characters, with more than 16 placeholders or a brace that is no placeholder; and
         *                                  more than 256 phrases; on the send side, a retry condition's name not in kebab
         *                                  case, over 32 characters or given twice, its label blank, over 64 characters or
         *                                  holding a control character or a brace, more than 16 conditions, bounds below 0,
         *                                  above 999999999 or with the lowest above the highest, a coded condition on the
         *                                  default list without its codes, default codes not of the form {@code 429,500-599}
         *                                  or outside the bounds, and default codes on a condition that takes none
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
            titleProblems(titles, problems);
            phraseProblems(phrases, twice, problems);
            if (!problems.isEmpty()) throw new IllegalArgumentException("adapter '" + type + "': " + String.join("; ", problems));
            return new Description(type, api, Objects.requireNonNull(forms), receive, send, titles.isEmpty() ? null : titles.getFirst(),
                    Collections.unmodifiableMap(new LinkedHashMap<>(phrases)));
        }

        private static void titleProblems(List<String> titles, List<String> problems) {
            if (titles.size() > 1) problems.add("the title is given twice");
            if (titles.isEmpty()) return;
            String title = titles.getFirst();
            if (title.strip().isEmpty()) problems.add("the title is blank");
            if (title.length() > MAX_TITLE) problems.add("the title is over " + MAX_TITLE + " characters");
            if (title.chars().anyMatch(Character::isISOControl)) problems.add("the title holds a control character");
            if (title.indexOf('{') >= 0 || title.indexOf('}') >= 0) problems.add("the title holds a brace");
        }

        private static void phraseProblems(Map<String, String> phrases, Set<String> twice, List<String> problems) {
            if (phrases.size() > MAX_PHRASES) problems.add("more than " + MAX_PHRASES + " phrases");
            phrases.forEach((code, template) -> {
                if (!CODE.matcher(code).matches() || code.length() > MAX_CODE) {
                    problems.add("the phrase code '" + code + "' is not lower-case letters and digits in words joined by single dashes, "
                            + "starting with a letter, of at most " + MAX_CODE + " characters");
                }
                if (twice.contains(code)) problems.add("the phrase '" + code + "' is declared twice");
                String of = "the template of phrase '" + code + "'";
                if (template.strip().isEmpty()) problems.add(of + " is blank");
                if (template.length() > MAX_TEMPLATE) problems.add(of + " is over " + MAX_TEMPLATE + " characters");
                Set<String> names = new HashSet<>();
                Matcher m = PLACEHOLDER.matcher(template);
                while (m.find()) names.add(m.group(1));
                if (names.size() > MAX_PLACEHOLDERS) problems.add(of + " has more than " + MAX_PLACEHOLDERS + " placeholders");
                String rest = m.replaceAll("");
                if (rest.indexOf('{') >= 0 || rest.indexOf('}') >= 0) problems.add(of + " holds a brace that is no placeholder");
            });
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
            conditionProblems(side.retryConditions(), problems);
        }

        private static void conditionProblems(List<RetryCondition> conditions, List<String> problems) {
            if (conditions.size() > MAX_CONDITIONS) problems.add("more than " + MAX_CONDITIONS + " retry conditions");
            Set<String> names = new HashSet<>();
            for (RetryCondition c : conditions) {
                String of = "the retry condition '" + c.name() + "'";
                if (!CODE.matcher(c.name()).matches() || c.name().length() > MAX_CONDITION) {
                    problems.add(of + " is not lower-case letters and digits in words joined by single dashes, starting with a letter, of at most "
                            + MAX_CONDITION + " characters");
                }
                if (!names.add(c.name())) problems.add(of + " is given twice");
                String label = c.english();
                if (label.strip().isEmpty()) problems.add("the label of " + of + " is blank");
                if (label.length() > MAX_LABEL) problems.add("the label of " + of + " is over " + MAX_LABEL + " characters");
                if (label.chars().anyMatch(Character::isISOControl)) problems.add("the label of " + of + " holds a control character");
                if (label.indexOf('{') >= 0 || label.indexOf('}') >= 0) problems.add("the label of " + of + " holds a brace");
                if (c.coded() && (c.min() < 0 || c.max() > MAX_RETRY_CODE || c.min() > c.max())) {
                    problems.add(of + " takes codes from " + c.min() + " to " + c.max() + ": the bounds are from 0 to " + MAX_RETRY_CODE
                            + ", the lowest not above the highest");
                }
                Optional<String> codes = c.defaultCodes();
                if (codes.isPresent() && !c.coded()) problems.add(of + " takes no codes, but its default names some");
                if (c.coded() && c.isDefault() && codes.isEmpty()) problems.add(of + " is on the default list without its codes");
                if (c.coded() && codes.isPresent() && !codesWithin(codes.get(), c.min(), c.max())) {
                    problems.add(of + ": the default codes '" + codes.get() + "' are not codes and ranges joined by commas, such as 429,500-599, "
                            + "each from " + c.min() + " to " + c.max() + ", the lower end of a range not above its upper");
                }
            }
        }

        /** Whether {@code codes} is codes and ranges joined by commas, each from {@code min} to {@code max}, a range's ends in order. */
        private static boolean codesWithin(String codes, long min, long max) {
            if (codes.length() > MAX_CODES || !CODES.matcher(codes).matches()) return false;
            for (String part : codes.split(",")) {
                int dash = part.indexOf('-');
                long lo = Long.parseLong(dash < 0 ? part : part.substring(0, dash));
                long hi = dash < 0 ? lo : Long.parseLong(part.substring(dash + 1));
                if (lo > hi || lo < min || hi > max) return false;
            }
            return true;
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

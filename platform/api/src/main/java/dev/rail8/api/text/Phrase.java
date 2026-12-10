package dev.rail8.api.text;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the platform or a component says in its own voice, in parts a screen can translate: a namespace and a code that
 * pick the fixed text, an English template with named placeholders such as {@code {field}}, the placeholders' flat values,
 * and the {@link Ref}s among them, which a screen shows by their human names. {@link #english()} fills the template with
 * the raw keys and values: it is the text the logs, the command line and the recorded failure show.
 *
 * <pre>{@code
 * throw new NackException(Phrase.of("too-large", "the partner takes at most {max} bytes per {field}",
 *         "max", 1024L, "field", Ref.setting("url")), false);
 * }</pre>
 *
 * <p>An argument is a {@link Ref}, a {@code String}, a number (a {@code Byte}, {@code Short}, {@code Integer} or
 * {@code Long}, or a finite {@code Double} or {@code Float}), a {@code Boolean} or a {@link #quote}. A placeholder
 * is a brace around a name of a letter followed by letters and digits; any other brace is text. A code and the names of its
 * placeholders never change once shipped.
 *
 * <p>Making a phrase never throws. A phrase is <em>malformed</em> when a placeholder has no argument, an argument has no
 * placeholder, it has more than 16 arguments, an argument is of another type, a number that is not finite, or null, or the code or the template is
 * missing; such a phrase is no phrase ({@link #malformed()}): it keeps its English text, as far as its arguments fill it,
 * a throwable made with it carries no phrase, and the node logs one warning per code.
 *
 * <p>A phrase holds what it was given whole. {@link #scrubbed} gives the copy to store or send: scrubbed first, then cut
 * to its limits, each cut marked with {@code …}.
 *
 * <p>Immutable, with value equality.
 *
 * @since 0.5
 */
public final class Phrase {

    /** The namespace of a component's phrase, which a screen translates with that component's texts. */
    public static final String COMPONENT = "component";
    /** The namespace of the platform's own refusals and failures. */
    public static final String PLATFORM = "platform";
    /** The namespace of the settings check's texts. */
    public static final String CHECK = "check";

    static final int MAX_ARGUMENTS = 16;
    static final int MAX_TEXT = 2048;
    static final int MAX_KEY = 256;
    static final int MAX_LIST = 256;
    static final int MAX_TEMPLATE = 512;
    static final int MAX_BYTES = 8 * 1024;
    /** A text is never cut shorter than this while the whole is fitted into {@link #MAX_BYTES}. */
    private static final int LEAST_TEXT = 16;
    private static final int MAX_WARNED = 1024;
    private static final String CUT = "…";

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-zA-Z][a-zA-Z0-9]*)}");
    private static final StackWalker WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final System.Logger LOG = System.getLogger(Phrase.class.getName());
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    /**
     * Words from outside the platform, an argument of a phrase: what a partner answered, what custom code said. A screen
     * shows them as they are, marked as the other side's own words, and never translates them.
     *
     * @param text the words
     * @since 0.5
     */
    public record Quote(String text) {
        /** A quote; null is no text. */
        public Quote {
            Objects.requireNonNull(text, "text");
        }
    }

    private final String namespace;
    private final String code;
    private final String template;
    private final Map<String, Object> values;
    private final Map<String, Ref> refs;
    private final Phrase cause;
    private final boolean malformed;
    private final String english;

    private Phrase(String namespace, String code, String template, Map<String, Object> values, Map<String, Ref> refs,
                   Phrase cause, boolean malformed, String english) {
        this.namespace = namespace;
        this.code = code;
        this.template = template;
        this.values = values;
        this.refs = refs;
        this.cause = cause;
        this.malformed = malformed;
        this.english = english;
    }

    /**
     * A component's phrase: {@code code} in kebab case, the English {@code template}, and the arguments as pairs of a
     * placeholder's name and its argument. Never throws; see the class for a malformed phrase.
     */
    public static Phrase of(String code, String template, Object... nameArgPairs) {
        return make(COMPONENT, code, template, nameArgPairs);
    }

    /**
     * A phrase of the platform's own: namespace {@code check} when its caller is a class of {@code dev.rail8.api.settings},
     * {@code platform} when it is a class of the package {@code dev.rail8.api} itself, of {@code dev.rail8.core} or of
     * {@code dev.rail8.runtime}, each loaded by the
     * platform's own class loader, and {@code component} for any other caller. Never throws.
     */
    public static Phrase platform(String code, String template, Object... nameArgPairs) {
        String namespace;
        try {
            namespace = namespaceOf(WALKER.getCallerClass());
        } catch (RuntimeException e) {
            namespace = COMPONENT;
        }
        return make(namespace, code, template, nameArgPairs);
    }

    /** An argument: words from outside the platform, shown as they are. Null is the empty text. */
    public static Quote quote(String outsideText) {
        return new Quote(outsideText == null ? "" : outsideText);
    }

    static String namespaceOf(Class<?> caller) {
        if (caller == null || caller.getClassLoader() != Phrase.class.getClassLoader()) return COMPONENT;
        String p = caller.getPackageName();
        if (p.equals("dev.rail8.api.settings")) return CHECK;
        if (p.equals("dev.rail8.api") || within(p, "dev.rail8.core") || within(p, "dev.rail8.runtime")) return PLATFORM;
        return COMPONENT;
    }

    private static boolean within(String pkg, String root) {
        return pkg.equals(root) || pkg.startsWith(root + ".");
    }

    private static Phrase make(String namespace, String code, String template, Object[] pairs) {
        try {
            return build(namespace, code, template, pairs);
        } catch (RuntimeException e) {
            return broken(namespace, code, template, Map.of(), "it could not be made: " + e.getClass().getSimpleName());
        }
    }

    private static Phrase build(String namespace, String code, String template, Object[] pairs) {
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, Ref> refs = new LinkedHashMap<>();
        String wrong = null;
        if (code == null || code.isEmpty()) wrong = "it has no code";
        else if (template == null) wrong = "it has no template";
        if (pairs == null) pairs = new Object[0];
        if (pairs.length % 2 != 0) wrong = "an argument has no name";
        else if (pairs.length > 2 * MAX_ARGUMENTS) wrong = "it has more than " + MAX_ARGUMENTS + " arguments";
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            if (!(pairs[i] instanceof String name) || !PLACEHOLDER.matcher("{" + name + "}").matches()) {
                wrong = "an argument's name is no placeholder's name";
                continue;
            }
            if (values.containsKey(name)) {
                wrong = "the argument " + name + " is given twice";
                continue;
            }
            switch (pairs[i + 1]) {
                case Ref r when r.wellFormed() -> {
                    refs.put(name, r);
                    values.put(name, valueOf(r));
                }
                case String s -> values.put(name, s);
                case Byte n -> values.put(name, n);
                case Short n -> values.put(name, n);
                case Integer n -> values.put(name, n);
                case Long n -> values.put(name, n);
                case Double n when Double.isFinite(n) -> values.put(name, n);
                case Float n when Float.isFinite(n) -> values.put(name, n);
                case Boolean b -> values.put(name, b);
                case Quote q -> values.put(name, q);
                case null, default -> wrong = "the argument " + name + " is of no argument's type";
            }
        }
        if (wrong == null && template != null) {
            Set<String> placeholders = placeholders(template);
            if (!placeholders.equals(values.keySet())) wrong = "its placeholders " + placeholders + " are not its arguments " + values.keySet();
        }
        if (wrong != null) return broken(namespace, code, template, values, wrong);
        return new Phrase(namespace, code, template, Collections.unmodifiableMap(values), Collections.unmodifiableMap(refs), null, false,
                fill(template, values));
    }

    private static Phrase broken(String namespace, String code, String template, Map<String, Object> values, String why) {
        String text = template != null ? fill(template, values) : code != null ? code : "";
        warn(code, why);
        return new Phrase(namespace, code == null ? "" : code, template == null ? "" : template, Map.of(), Map.of(), null, true, text);
    }

    private static void warn(String code, String why) {
        String key = String.valueOf(code);
        if (WARNED.size() >= MAX_WARNED || !WARNED.add(key)) return;
        try {
            LOG.log(System.Logger.Level.WARNING, "the phrase {0} is malformed, so it is kept as its English text alone: {1}", key, why);
        } catch (RuntimeException ignored) {
            // a logger that fails takes nothing from the failure being reported
        }
    }

    private static Object valueOf(Ref r) {
        return Ref.LISTS.contains(r.kind()) ? r.keys() : r.keys().get(0);
    }

    private static Set<String> placeholders(String template) {
        Set<String> names = new LinkedHashSet<>();
        Matcher m = PLACEHOLDER.matcher(template);
        while (m.find()) names.add(m.group(1));
        return names;
    }

    /** {@code template} with each placeholder that has a value replaced by it; one without stays as it is. */
    private static String fill(String template, Map<String, Object> values) {
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder(template.length() + 32);
        while (m.find()) {
            Object v = values.get(m.group(1));
            m.appendReplacement(out, Matcher.quoteReplacement(v == null ? m.group() : text(v)));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String text(Object value) {
        return switch (value) {
            case Quote q -> q.text();
            case List<?> l -> String.join(", ", l.stream().map(String::valueOf).toList());
            default -> String.valueOf(value);
        };
    }

    /**
     * This phrase with {@code cause}, the phrase of what it failed of. A phrase has one cause: the cause's own cause is
     * dropped. A null or malformed cause leaves this phrase as it is; a malformed phrase takes none. Never throws.
     */
    public Phrase because(Phrase cause) {
        if (malformed || cause == null || cause.malformed) return this;
        return new Phrase(namespace, code, template, values, refs, cause.withoutCause(), false, english);
    }

    private Phrase withoutCause() {
        return cause == null ? this : new Phrase(namespace, code, template, values, refs, null, false, english);
    }

    /** {@code component}, {@code platform} or {@code check}. */
    public String namespace() {
        return namespace;
    }

    /** The code that picks the fixed text within the namespace. */
    public String code() {
        return code;
    }

    /** The English template. */
    public String template() {
        return template;
    }

    /**
     * Each placeholder's value, in the order the arguments were given: a text, a number, a Boolean or a {@link Quote}; for a
     * {@link Ref}, its key, or its list of keys. Empty for a malformed phrase.
     */
    public Map<String, Object> values() {
        return values;
    }

    /** The placeholders that are {@link Ref}s, in the order the arguments were given. Empty for a malformed phrase. */
    public Map<String, Ref> refs() {
        return refs;
    }

    /** The phrase of what this one failed of; it has no cause of its own. */
    public Optional<Phrase> cause() {
        return Optional.ofNullable(cause);
    }

    /** Whether the arguments did not fit the template: then the phrase is its English text alone, and no phrase to store or send. */
    public boolean malformed() {
        return malformed;
    }

    /** The template filled with the raw keys and values; a list of keys is joined with {@code ", "}. */
    public String english() {
        return english;
    }

    /**
     * The copy to store or send: {@code scrub} replaces secrets in the template, every text and quote, and the cause's;
     * then texts and quotes are cut to 2048 characters, keys to 256, lists to 256 entries and the template to 512; then,
     * while the whole is over 8 KiB of JSON, the longest text or quote is halved, down to 16 characters, and at last the
     * cause is dropped. The copy's {@link #english()}, and its cause's, is this phrase's English text scrubbed and never
     * cut, so a throwable made with the copy says what the original said. A phrase that still does not fit, as its refs
     * alone are too long, is malformed with that English text; one whose {@code scrub} throws is malformed and its English
     * text is its code. A malformed phrase stays malformed, its English text scrubbed. Never throws.
     */
    public Phrase scrubbed(UnaryOperator<String> scrub) {
        try {
            if (malformed) return new Phrase(namespace, code, template, Map.of(), Map.of(), null, true, scrub.apply(english));
            Phrase cut = cutCopy(scrub);
            while (size(cut.toJson()) > MAX_BYTES) {
                Phrase shorter = cut.halveLongestText();
                if (shorter == null) {
                    if (cut.cause == null) return new Phrase(namespace, code, "", Map.of(), Map.of(), null, true, cut.english);
                    shorter = cut.withoutCause();
                }
                cut = shorter;
            }
            return cut;
        } catch (RuntimeException e) {
            return new Phrase(namespace, code, "", Map.of(), Map.of(), null, true, code);
        }
    }

    private Phrase cutCopy(UnaryOperator<String> scrub) {
        Map<String, Object> v = new LinkedHashMap<>();
        Map<String, Ref> r = new LinkedHashMap<>();
        values.forEach((name, value) -> {
            Ref ref = refs.get(name);
            if (ref != null) {
                Ref c = cutRef(ref);
                r.put(name, c);
                v.put(name, valueOf(c));
            } else {
                v.put(name, switch (value) {
                    case String s -> cut(scrub.apply(s), MAX_TEXT);
                    case Quote q -> new Quote(cut(scrub.apply(q.text()), MAX_TEXT));
                    default -> value;
                });
            }
        });
        String t = cut(scrub.apply(template), MAX_TEMPLATE);
        Phrase c = cause == null ? null : cause.cutCopy(scrub);
        return new Phrase(namespace, code, t, Collections.unmodifiableMap(v), Collections.unmodifiableMap(r), c, false, scrub.apply(english));
    }

    private static Ref cutRef(Ref ref) {
        List<String> keys = new ArrayList<>();
        for (String k : ref.keys()) {
            if (keys.size() == MAX_LIST - 1 && ref.keys().size() > MAX_LIST) {
                keys.add(CUT);
                break;
            }
            keys.add(cut(k, MAX_KEY));
        }
        return new Ref(ref.kind(), keys, ref.field().map(f -> cut(f, MAX_KEY)));
    }

    /** This phrase with its longest text or quote, or its cause's, halved; null when none is longer than {@link #LEAST_TEXT}. */
    private Phrase halveLongestText() {
        int longest = longestText();
        int inCause = cause == null ? 0 : cause.longestText();
        if (Math.max(longest, inCause) <= LEAST_TEXT) return null;
        if (inCause > longest) return new Phrase(namespace, code, template, values, refs, cause.halveLongestText(), false, english);
        Map<String, Object> v = new LinkedHashMap<>(values);
        for (Map.Entry<String, Object> e : v.entrySet()) {
            if (refs.containsKey(e.getKey()) || length(e.getValue()) != longest) continue;
            int half = Math.max(LEAST_TEXT, longest / 2);
            e.setValue(e.getValue() instanceof Quote q ? new Quote(cut(q.text(), half)) : cut((String) e.getValue(), half));
            break;
        }
        return new Phrase(namespace, code, template, Collections.unmodifiableMap(v), refs, cause, false, english);
    }

    private int longestText() {
        int most = 0;
        for (Map.Entry<String, Object> e : values.entrySet()) if (!refs.containsKey(e.getKey())) most = Math.max(most, length(e.getValue()));
        return most;
    }

    private static int length(Object value) {
        return switch (value) {
            case String s -> s.length();
            case Quote q -> q.text().length();
            default -> 0;
        };
    }

    /** {@code text} cut to {@code max} characters with the last one {@code …}, never between the halves of a pair. */
    static String cut(String text, int max) {
        if (text.length() <= max) return text;
        int end = max - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + CUT;
    }

    /**
     * The phrase as JSON: {@code namespace}, {@code code}, {@code template}, {@code values} ({@link Quote} as
     * {@code {"quote": text}}, a list of keys as an array), {@code refs} (each {@code kind}, {@code key} or, for a list,
     * {@code keys}, and {@code field} for a choice) and {@code cause} when there is one. Empty for a malformed phrase.
     */
    public Map<String, Object> toJson() {
        if (malformed) return Map.of();
        Map<String, Object> v = new LinkedHashMap<>();
        values.forEach((name, value) -> v.put(name, value instanceof Quote q ? Map.of("quote", q.text()) : value));
        Map<String, Object> r = new LinkedHashMap<>();
        refs.forEach((name, ref) -> r.put(name, refJson(ref)));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("namespace", namespace);
        m.put("code", code);
        m.put("template", template);
        m.put("values", Collections.unmodifiableMap(v));
        m.put("refs", Collections.unmodifiableMap(r));
        if (cause != null) m.put("cause", cause.toJson());
        return Collections.unmodifiableMap(m);
    }

    private static Map<String, Object> refJson(Ref ref) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", ref.kind());
        if (Ref.LISTS.contains(ref.kind())) m.put("keys", ref.keys());
        else m.put("key", ref.keys().get(0));
        ref.field().ifPresent(f -> m.put("field", f));
        return Collections.unmodifiableMap(m);
    }

    /** The bytes of {@code json} (maps, lists, texts, numbers and Booleans) written compactly as JSON in UTF-8. */
    static long size(Object json) {
        return switch (json) {
            case Map<?, ?> m -> {
                long n = 2 + Math.max(0, m.size() - 1);
                for (Map.Entry<?, ?> e : m.entrySet()) n += size(String.valueOf(e.getKey())) + 1 + size(e.getValue());
                yield n;
            }
            case List<?> l -> {
                long n = 2 + Math.max(0, l.size() - 1);
                for (Object o : l) n += size(o);
                yield n;
            }
            case String s -> {
                long n = 2 + s.getBytes(StandardCharsets.UTF_8).length;
                for (int i = 0; i < s.length(); i++) {
                    char c = s.charAt(i);
                    if (c == '"' || c == '\\') n += 1;
                    else if (c < 0x20) n += 5;
                }
                yield n;
            }
            case null -> 4;
            default -> String.valueOf(json).length();
        };
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Phrase p && malformed == p.malformed && namespace.equals(p.namespace) && code.equals(p.code)
                && template.equals(p.template) && values.equals(p.values) && refs.equals(p.refs) && Objects.equals(cause, p.cause)
                && english.equals(p.english);
    }

    @Override
    public int hashCode() {
        return Objects.hash(namespace, code, template, values, refs, cause, malformed);
    }

    /** {@link #english()}. */
    @Override
    public String toString() {
        return english;
    }
}

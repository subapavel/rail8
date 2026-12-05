package dev.rail8.core.record;

import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import org.jspecify.annotations.Nullable;

/**
 * The phrase a failure is recorded with, beside its English text: {@code {namespace, scheme?, code, template, values, refs,
 * cause?}}, where {@code scheme} is the adapter a component's phrase was stamped with ({@link Stamps}); a component's phrase
 * that is the cause of a platform phrase carries the scheme of the failure it came from. The phrase is cut
 * to its limits first, at most 8 KiB of JSON; the failure's English text stays whole. A step's failure was scrubbed of the
 * flow's secrets before it reached the recorder, so the phrase is not scrubbed again here.
 *
 * @since 0.5
 */
public final class Phrases {

    private Phrases() {
    }

    /**
     * The phrase {@code failure} is recorded with; empty when it has none, its phrase cannot be read or it is malformed.
     * Never throws.
     */
    public static Map<String, Object> recorded(@Nullable Throwable failure) {
        if (!(failure instanceof Phrased phrased)) return Map.of();
        try {
            Phrase phrase = phrased.phrase();
            if (phrase == null) return Map.of();
            Map<String, Object> json = phrase.scrubbed(UnaryOperator.identity()).toJson();
            if (json.isEmpty()) return Map.of();
            return stamped(json, Stamps.scheme(failure), failure.getCause());
        } catch (RuntimeException unreadable) {   // a component's phrase() that throws leaves the failure without a phrase
            return Map.of();
        }
    }

    /**
     * {@code json} with {@code scheme} after its namespace when it is a component's phrase. A cause that is a component's
     * phrase under a phrase that is not one gets the scheme its own failure, {@code cause}, was stamped with.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> stamped(Map<String, Object> json, @Nullable String scheme, @Nullable Throwable cause) {
        boolean component = Phrase.COMPONENT.equals(json.get("namespace"));
        Map<String, Object> out = new LinkedHashMap<>();
        json.forEach((name, value) -> {
            if (name.equals("cause") && !component && value instanceof Map<?, ?> inner) {
                value = stamped((Map<String, Object>) inner, Stamps.scheme(cause), null);
            }
            out.put(name, value);
            if (name.equals("namespace") && component && scheme != null) out.put("scheme", scheme);
        });
        return Collections.unmodifiableMap(out);
    }

    /** {@code json} with every map and list in it unmodifiable, in its order. */
    public static Map<String, Object> frozen(Map<String, ?> json) {
        if (json.isEmpty()) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>();
        json.forEach((name, value) -> out.put(name, frozenValue(value)));
        return Collections.unmodifiableMap(out);
    }

    @SuppressWarnings("unchecked")
    private static Object frozenValue(Object value) {
        return switch (value) {
            case Map<?, ?> m -> frozen((Map<String, ?>) m);
            case List<?> l -> {
                List<Object> out = new ArrayList<>(l.size());
                for (Object o : l) out.add(frozenValue(o));
                yield Collections.unmodifiableList(out);
            }
            default -> value;
        };
    }
}

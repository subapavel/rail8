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
 * cause?}}, where {@code scheme} is the adapter a component's phrase was stamped with ({@link Stamps}). The phrase is cut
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
            String scheme = Phrase.COMPONENT.equals(json.get("namespace")) ? Stamps.scheme(failure) : null;
            if (scheme == null) return json;
            Map<String, Object> stamped = new LinkedHashMap<>();
            json.forEach((name, value) -> {
                stamped.put(name, value);
                if (name.equals("namespace")) stamped.put("scheme", scheme);
            });
            return Collections.unmodifiableMap(stamped);
        } catch (RuntimeException unreadable) {   // a component's phrase() that throws leaves the failure without a phrase
            return Map.of();
        }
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

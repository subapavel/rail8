package dev.rail8.api;

import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;

/**
 * Business correlation keys operators search by (invoiceId, orderNo, …). Filled by extractKey,
 * declared per flow, indexed in the monitoring store. Never reaches producers.
 *
 * <p>A key's value is at most {@value #MAX_VALUE_LENGTH} code points. Every way of making keys checks it, so a step that
 * sets a longer value fails its message at that step with the platform's sentence {@code key-long}, a fault of
 * {@link Fault.Kind#INVALID}; the value is never cut.
 *
 * @since 0.1
 */
public record Keys(Map<String, String> asMap) {

    /**
     * The most code points a key's value has.
     *
     * @since 0.5
     */
    public static final int MAX_VALUE_LENGTH = 256;

    /** @throws RuntimeException a value longer than {@value #MAX_VALUE_LENGTH} code points: a {@link Fault} and {@link Phrased}, {@code key-long} */
    public Keys {
        asMap = Map.copyOf(asMap);
        for (Map.Entry<String, String> key : asMap.entrySet()) {
            String value = key.getValue();
            if (value.length() <= MAX_VALUE_LENGTH) continue;   // never more code points than chars
            long length = value.codePointCount(0, value.length());
            if (length > MAX_VALUE_LENGTH) throw new KeyTooLongException(key.getKey(), length);
        }
    }

    public static Keys empty() { return new Keys(Map.of()); }

    public String get(String name) { return asMap.get(name); }
    public Keys with(String name, String value) { var m = new HashMap<>(asMap); m.put(name, value); return new Keys(m); }

    /** A key's value over {@value #MAX_VALUE_LENGTH} code points: {@code key-long} with the key and the value's length. */
    private static final class KeyTooLongException extends RuntimeException implements Fault, Phrased {

        private final @Nullable Phrase phrase;

        KeyTooLongException(String key, long length) {
            this(Phrase.platform("key-long", "{key} would be {length} characters long; a key's value is at most 256", "key", key, "length", length));
        }

        private KeyTooLongException(Phrase phrase) {
            super(phrase.english());
            this.phrase = phrase.malformed() ? null : phrase;
        }

        @Override
        public @Nullable Phrase phrase() { return phrase; }

        /** {@link Fault.Kind#INVALID}: the message holds a value longer than a key takes. */
        @Override
        public Kind kind() { return Kind.INVALID; }
    }
}

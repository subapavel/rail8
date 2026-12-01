package dev.rail8.runtime.config;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;

/**
 * The RFC 8785 canonical JSON of the values a body, a binding and a token hold: strings, whole numbers within ±2^53, booleans,
 * null, lists and maps, a map's keys sorted by their UTF-16 code units. A whole number is written in decimal, as RFC 8785 writes
 * a double that holds it exactly; a number with a fraction or beyond ±2^53 is refused, so the canonical form is exact. A string
 * or a key with an unpaired surrogate is refused too: it has no UTF-8 form.
 */
final class Jcs {

    /** The largest whole number a double holds exactly: 2^53. */
    static final long MAX_EXACT = 1L << 53;

    private Jcs() {}

    /** The canonical JSON of {@code value}. @throws IllegalArgumentException for a value of another type or number */
    static String write(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value);
        return out.toString();
    }

    /** The UTF-8 bytes of the canonical JSON of {@code value}. */
    static byte[] bytes(Object value) {
        return write(value).getBytes(StandardCharsets.UTF_8);
    }

    /** The SHA-256 of the canonical JSON of {@code value}. */
    static byte[] sha256(Object value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes(value));
        } catch (NoSuchAlgorithmException every) {
            throw new IllegalStateException("every Java platform has SHA-256", every);
        }
    }

    /** Whether {@code value} is a number this form refuses: a fraction, or beyond ±2^53. */
    static boolean inexact(Object value) {
        return value instanceof Number n && whole(n).isEmpty();
    }

    /**
     * The whole number {@code n} is, the one exact conversion: an integer type as it is, a {@link BigDecimal} or a
     * {@link BigInteger} tested as itself, a double or a float only when it is finite and whole. Empty for a fraction, a value
     * beyond ±2^53 and any other type of number.
     */
    static OptionalLong whole(Number n) {
        long value;
        switch (n) {
            case Integer i -> value = i;
            case Short s -> value = s;
            case Byte b -> value = b;
            case Long l -> value = l;
            case BigInteger b -> {
                if (b.bitLength() > Long.SIZE - 1) return OptionalLong.empty();
                value = b.longValue();
            }
            case BigDecimal d -> {
                if (d.signum() == 0) return OptionalLong.of(0);
                if (d.precision() - d.scale() > 16) return OptionalLong.empty();   // more digits before the point than 2^53 has
                try {
                    value = d.longValueExact();
                } catch (ArithmeticException fraction) {
                    return OptionalLong.empty();
                }
            }
            case Double d -> {
                if (!Double.isFinite(d) || d != Math.rint(d) || Math.abs(d) > MAX_EXACT) return OptionalLong.empty();
                value = (long) d.doubleValue();
            }
            case Float f -> {
                if (!Float.isFinite(f) || f != Math.rint(f) || Math.abs(f) > MAX_EXACT) return OptionalLong.empty();
                value = (long) f.floatValue();
            }
            default -> {
                return OptionalLong.empty();
            }
        }
        return value > MAX_EXACT || value < -MAX_EXACT ? OptionalLong.empty() : OptionalLong.of(value);
    }

    /** Whether {@code s} is well-formed UTF-16: every high surrogate followed by a low one, and no low one alone. */
    static boolean wellFormed(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    private static void write(StringBuilder out, Object value) {
        switch (value) {
            case null -> out.append("null");
            case Boolean b -> out.append(b);
            case String s -> string(out, s);
            case Number n -> out.append(whole(n).orElseThrow(() -> new IllegalArgumentException("a number is a whole number within ±2^53")));
            case JsonObject o -> map(out, o.getMap());
            case Map<?, ?> m -> map(out, m);
            case JsonArray a -> list(out, a.getList());
            case Collection<?> c -> list(out, c);
            default -> throw new IllegalArgumentException("a value of type " + value.getClass().getSimpleName() + " has no canonical JSON");
        }
    }

    private static void map(StringBuilder out, Map<?, ?> map) {
        List<String> keys = new ArrayList<>();
        for (Object k : map.keySet()) keys.add((String) k);
        keys.sort(String::compareTo);
        out.append('{');
        boolean first = true;
        for (String k : keys) {
            if (!first) out.append(',');
            first = false;
            string(out, k);
            out.append(':');
            write(out, map.get(k));
        }
        out.append('}');
    }

    private static void list(StringBuilder out, Collection<?> list) {
        out.append('[');
        boolean first = true;
        for (Object v : list) {
            if (!first) out.append(',');
            first = false;
            write(out, v);
        }
        out.append(']');
    }

    /** {@code s} as an RFC 8785 string: quoted, {@code "} and {@code \} escaped, a control character as its short or \\u form. */
    private static void string(StringBuilder out, String s) {
        if (!wellFormed(s)) throw new IllegalArgumentException("a text holds an unpaired surrogate");
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        out.append('"');
    }
}

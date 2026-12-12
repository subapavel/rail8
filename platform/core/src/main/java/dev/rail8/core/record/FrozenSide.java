package dev.rail8.core.record;

import dev.rail8.api.Envelope;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Copies JSON metadata at the observation boundary with one depth, field and encoded-byte budget for both maps. */
final class FrozenSide {
    private final Set<Object> onPath = Collections.newSetFromMap(new IdentityHashMap<>());
    private int fields = 128;
    private int bytes = 16_384;
    private boolean incomplete;

    static VisitSink.Side of(Envelope e, String role, RecordingPolicy policy, long bodyLimit) {
        var copy = new FrozenSide();
        String media = e.header(Envelope.H_CONTENT_TYPE).orElse("application/octet-stream");
        boolean validMedia = media.length() <= 4096 && copy.fits(media) && media.equals(LineBuffer.clean(media));
        if (!validMedia) {
            copy.incomplete = true;
            media = "application/octet-stream";
        }
        Map<String, Object> headers = copy.map(e.headers().asMap(), 0);
        Map<String, Object> props = copy.map(e.props().asMap(), 0);
        String state = "eligible";
        if (!policy.keepsBody()) state = "policy";
        else if (!validMedia || e.body().size() > Math.min(8L << 20, bodyLimit)) state = "limit";
        return new VisitSink.Side(role, e.id(), headers, props, media, e.body().size(), copy.incomplete, state,
                "eligible".equals(state) ? Optional.of(e.body()) : Optional.empty());
    }

    private Map<String, Object> map(Map<?, ?> object, int depth) {
        Map<String, Object> result = new LinkedHashMap<>();
        onPath.add(object);
        for (var entry : object.entrySet()) {
            if (!field()) break;
            if (!(entry.getKey() instanceof String name) || !fits(name)) {
                incomplete = true;
                continue;
            }
            result.put(clean(name), value(entry.getValue(), depth + 1));
        }
        onPath.remove(object);
        return Collections.unmodifiableMap(result);
    }

    private Object value(Object item, int depth) {
        if (depth <= 8 && !onPath.contains(item)) {
            if (item instanceof Map<?, ?> object) return map(object, depth);
            if (item instanceof List<?> list) {
                var result = new ArrayList<>();
                onPath.add(list);
                for (Object child : list) {
                    if (!field()) break;
                    result.add(value(child, depth + 1));
                }
                onPath.remove(list);
                return Collections.unmodifiableList(result);
            }
            if (item == null || item instanceof Boolean) return item;
            if (item instanceof String s && fits(s)) return clean(s);
            if (item instanceof Integer || item instanceof Long || item instanceof Short || item instanceof Byte
                    || item instanceof Double d && Double.isFinite(d) || item instanceof Float f && Float.isFinite(f)
                    || item instanceof BigInteger n && n.bitLength() <= 8192
                    || item instanceof BigDecimal d && d.unscaledValue().bitLength() <= 8192) {
                if (fits(item.toString())) return item;
            }
        }
        incomplete = true;
        return null;
    }

    private boolean field() {
        if (fields == 0 || bytes < 12) {
            incomplete = true;
            return false;
        }
        fields--;
        bytes -= 12; // separators, containers and the longest JSON literal
        return true;
    }

    private String clean(String text) {
        String cleaned = LineBuffer.clean(text);
        if (!cleaned.equals(text)) incomplete = true;
        return cleaned;
    }

    private boolean fits(String s) {
        int cost = 2;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            cost += c < 32 || Character.isSurrogate(c) ? 6 : c == '"' || c == '\\' ? 2 : c < 128 ? 1 : c < 2048 ? 2 : 3;
            if (cost > 4096 || cost > bytes) return false;
        }
        bytes -= cost;
        return true;
    }
}

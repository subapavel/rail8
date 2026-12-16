package dev.rail8.xslt.xsl;

import java.net.URI;
import java.net.URISyntaxException;

/** References resolved against a base, as RFC 3986 resolves them. */
final class Uris {

    private Uris() { }

    /** {@code ref} resolved against {@code base}; {@code ref} as it is when either is no URI or the base is absent. */
    static String resolve(String ref, String base) {
        if (base == null) return ref;
        try {
            URI r = new URI(ref.trim());
            if (r.isAbsolute()) return r.normalize().toString();
            URI b = new URI(base);
            if (b.isOpaque()) return ref;
            String s = b.resolve(r).normalize().toString();
            // "file:/x" and "file:///x" name one file: keep the base's spelling
            if (base.startsWith("file:///") && s.startsWith("file:/") && !s.startsWith("file:///")) s = "file:///" + s.substring(6);
            return s;
        } catch (URISyntaxException | IllegalArgumentException e) {
            return ref;
        }
    }
}

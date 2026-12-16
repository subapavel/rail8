package dev.rail8.xslt.ser;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** The name of an element or attribute as the serializer writes it: prefix, namespace, local part, and the lexical name. */
final class Name {

    final String prefix;
    final String uri;
    final String local;
    final String lexical;
    final byte[] bytes;
    final boolean ascii;
    private String lower;

    Name(String prefix, String uri, String local) {
        this.prefix = prefix;
        this.uri = uri;
        this.local = local;
        this.lexical = prefix.isEmpty() ? local : prefix + ":" + local;
        this.bytes = lexical.getBytes(StandardCharsets.UTF_8);
        this.ascii = bytes.length == lexical.length();
    }

    /** The local part in lower case, as the HTML tables compare it. */
    String lower() {
        String l = lower;
        if (l == null) lower = l = local.toLowerCase(Locale.ROOT);
        return l;
    }

    /** The lexical name in lower case. */
    String lexicalLower() { return prefix.isEmpty() ? lower() : lexical.toLowerCase(Locale.ROOT); }

    boolean is(String uri, String local) { return this.local.equals(local) && this.uri.equals(uri); }
}

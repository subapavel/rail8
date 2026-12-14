package dev.rail8.xslt.xdm;

/**
 * An expanded name: a namespace URI ({@code ""} for none) and a local part, with the prefix it was written with ({@code ""}
 * for none). Two names are equal when their URIs and local parts are; the prefix only says how the name was written.
 */
public final class QName {

    private final String uri;
    private final String local;
    private final String prefix;

    public QName(String uri, String local, String prefix) {
        this.uri = uri;
        this.local = local;
        this.prefix = prefix;
    }

    /** A name in {@code uri} written without a prefix. */
    public static QName of(String uri, String local) { return new QName(uri, local, ""); }

    public String uri() { return uri; }

    public String local() { return local; }

    public String prefix() { return prefix; }

    /** The name as written: {@code prefix:local}, or the local part alone. */
    public String lexical() { return prefix.isEmpty() ? local : prefix + ":" + local; }

    /** The name as an EQName: {@code Q{uri}local}. */
    public String eqName() { return "Q{" + uri + "}" + local; }

    @Override
    public boolean equals(Object o) {
        return o instanceof QName q && local.equals(q.local) && uri.equals(q.uri);
    }

    @Override
    public int hashCode() { return uri.hashCode() * 31 + local.hashCode(); }

    @Override
    public String toString() { return eqName(); }
}

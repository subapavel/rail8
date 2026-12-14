package dev.rail8.xslt.xdm;

import java.util.function.UnaryOperator;

/** An {@code xs:QName} or {@code xs:NOTATION}: an expanded name and the prefix it was written with. */
public final class QNameValue extends AtomicValue {

    private final QName name;
    private final BuiltInType type;

    private QNameValue(QName name, BuiltInType type) {
        this.name = name;
        this.type = type;
    }

    /** An {@code xs:QName}. */
    public static QNameValue of(QName name) { return new QNameValue(name, BuiltInType.QNAME); }

    /**
     * The value written {@code lexical}, around whitespace, its prefix resolved by {@code namespaces} (the default
     * namespace applies to an unprefixed name): FORG0001 when it is no QName, FONS0004 when its prefix is unbound.
     */
    static QNameValue read(BuiltInType type, String lexical, UnaryOperator<String> namespaces) {
        String s = XmlChars.trim(lexical);
        if (!XmlChars.isQName(s)) throw invalid(type, lexical);
        int colon = s.indexOf(':');
        String prefix = colon < 0 ? "" : s.substring(0, colon);
        String uri = namespaces.apply(prefix);
        if (uri == null) {
            if (!prefix.isEmpty()) throw XdmError.of("FONS0004", "no namespace is bound to the prefix " + prefix);
            uri = "";
        }
        return new QNameValue(new QName(uri, s.substring(colon + 1), prefix), type);
    }

    public QName name() { return name; }

    @Override
    public BuiltInType type() { return type; }

    @Override
    public String stringValue() { return name.lexical(); }

    @Override
    public boolean sameKey(AtomicValue other) {
        return other instanceof QNameValue q && type.primitive() == q.type.primitive() && name.equals(q.name);
    }

    @Override
    public int keyHash() { return name.hashCode(); }
}

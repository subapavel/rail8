package dev.rail8.xslt.xdm;

import java.util.regex.Pattern;

/**
 * A value of {@code xs:string} or a type derived from it, of {@code xs:untypedAtomic}, or of {@code xs:anyURI}: the
 * three share the string value space for comparison and as map keys.
 */
public final class StringValue extends AtomicValue {

    private static final Pattern LANGUAGE = Pattern.compile("[a-zA-Z]{1,8}(-[a-zA-Z0-9]{1,8})*");

    /** The empty string. */
    public static final StringValue EMPTY = new StringValue("", BuiltInType.STRING);

    private final String value;
    private final BuiltInType type;

    private StringValue(String value, BuiltInType type) {
        this.value = value;
        this.type = type;
    }

    /** An {@code xs:string}. */
    public static StringValue of(String value) { return value.isEmpty() ? EMPTY : new StringValue(value, BuiltInType.STRING); }

    /** An {@code xs:untypedAtomic}. */
    public static StringValue untyped(String value) { return new StringValue(value, BuiltInType.UNTYPED_ATOMIC); }

    /** An {@code xs:anyURI}, its whitespace collapsed. */
    public static StringValue uri(String value) { return new StringValue(XmlChars.collapse(value), BuiltInType.ANY_URI); }

    /** The value of {@code type} written {@code lexical}, whitespace handled as the type's facet says; FORG0001 if invalid. */
    static StringValue parse(BuiltInType type, String lexical) {
        String s = switch (type) {
            case STRING, UNTYPED_ATOMIC -> lexical;
            case NORMALIZED_STRING -> XmlChars.replace(lexical);
            default -> XmlChars.collapse(lexical);
        };
        boolean valid = switch (type) {
            case LANGUAGE -> LANGUAGE.matcher(s).matches();
            case NMTOKEN -> XmlChars.isNmtoken(s);
            case NAME -> XmlChars.isName(s);
            case NCNAME, ID, IDREF, ENTITY -> XmlChars.isNCName(s);
            default -> true;
        };
        if (!valid) throw invalid(type, lexical);
        return type == BuiltInType.STRING && s.isEmpty() ? EMPTY : new StringValue(s, type);
    }

    public String value() { return value; }

    @Override
    public BuiltInType type() { return type; }

    @Override
    public String stringValue() { return value; }

    @Override
    public boolean sameKey(AtomicValue other) { return other instanceof StringValue s && value.equals(s.value); }

    @Override
    public int keyHash() { return value.hashCode(); }
}

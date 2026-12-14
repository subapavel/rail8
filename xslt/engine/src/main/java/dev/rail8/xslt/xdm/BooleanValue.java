package dev.rail8.xslt.xdm;

/** An {@code xs:boolean}: one of two values. */
public final class BooleanValue extends AtomicValue {

    public static final BooleanValue TRUE = new BooleanValue(true);
    public static final BooleanValue FALSE = new BooleanValue(false);

    private final boolean value;

    private BooleanValue(boolean value) { this.value = value; }

    public static BooleanValue of(boolean value) { return value ? TRUE : FALSE; }

    /** {@code true}, {@code false}, {@code 1} or {@code 0}, around whitespace; FORG0001 otherwise. */
    static BooleanValue parse(String lexical) {
        return switch (XmlChars.trim(lexical)) {
            case "true", "1" -> TRUE;
            case "false", "0" -> FALSE;
            default -> throw invalid(BuiltInType.BOOLEAN, lexical);
        };
    }

    public boolean value() { return value; }

    @Override
    public BuiltInType type() { return BuiltInType.BOOLEAN; }

    @Override
    public String stringValue() { return value ? "true" : "false"; }

    @Override
    public boolean sameKey(AtomicValue other) { return other == this; }

    @Override
    public int keyHash() { return Boolean.hashCode(value); }
}

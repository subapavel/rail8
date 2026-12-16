package dev.rail8.xslt.xdm;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;

/**
 * Every type XSD 1.1 builds in, and the union {@code xs:numeric} that XPath 3.1 adds: each with its base type, its
 * variety and, for a type derived from a primitive, the facets the derivation adds (whitespace, an integer range, a
 * lexical rule). An atomic value carries one of the atomic ones as its type annotation.
 */
public enum BuiltInType {
    ANY_TYPE("anyType", null, Variety.COMPLEX),
    UNTYPED("untyped", ANY_TYPE, Variety.COMPLEX),
    ANY_SIMPLE_TYPE("anySimpleType", ANY_TYPE, Variety.ANY_SIMPLE),
    ANY_ATOMIC_TYPE("anyAtomicType", ANY_SIMPLE_TYPE, Variety.ATOMIC),

    UNTYPED_ATOMIC("untypedAtomic", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    STRING("string", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    NORMALIZED_STRING("normalizedString", STRING, Variety.ATOMIC),
    TOKEN("token", NORMALIZED_STRING, Variety.ATOMIC),
    LANGUAGE("language", TOKEN, Variety.ATOMIC),
    NMTOKEN("NMTOKEN", TOKEN, Variety.ATOMIC),
    NAME("Name", TOKEN, Variety.ATOMIC),
    NCNAME("NCName", NAME, Variety.ATOMIC),
    ID("ID", NCNAME, Variety.ATOMIC),
    IDREF("IDREF", NCNAME, Variety.ATOMIC),
    ENTITY("ENTITY", NCNAME, Variety.ATOMIC),
    ANY_URI("anyURI", ANY_ATOMIC_TYPE, Variety.ATOMIC),

    BOOLEAN("boolean", ANY_ATOMIC_TYPE, Variety.ATOMIC),

    DECIMAL("decimal", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    INTEGER("integer", DECIMAL, Variety.ATOMIC),
    NON_POSITIVE_INTEGER("nonPositiveInteger", INTEGER, Variety.ATOMIC),
    NEGATIVE_INTEGER("negativeInteger", NON_POSITIVE_INTEGER, Variety.ATOMIC),
    LONG("long", INTEGER, Variety.ATOMIC),
    INT("int", LONG, Variety.ATOMIC),
    SHORT("short", INT, Variety.ATOMIC),
    BYTE("byte", SHORT, Variety.ATOMIC),
    NON_NEGATIVE_INTEGER("nonNegativeInteger", INTEGER, Variety.ATOMIC),
    UNSIGNED_LONG("unsignedLong", NON_NEGATIVE_INTEGER, Variety.ATOMIC),
    UNSIGNED_INT("unsignedInt", UNSIGNED_LONG, Variety.ATOMIC),
    UNSIGNED_SHORT("unsignedShort", UNSIGNED_INT, Variety.ATOMIC),
    UNSIGNED_BYTE("unsignedByte", UNSIGNED_SHORT, Variety.ATOMIC),
    POSITIVE_INTEGER("positiveInteger", NON_NEGATIVE_INTEGER, Variety.ATOMIC),
    FLOAT("float", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    DOUBLE("double", ANY_ATOMIC_TYPE, Variety.ATOMIC),

    DURATION("duration", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    DAY_TIME_DURATION("dayTimeDuration", DURATION, Variety.ATOMIC),
    YEAR_MONTH_DURATION("yearMonthDuration", DURATION, Variety.ATOMIC),
    DATE_TIME("dateTime", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    DATE_TIME_STAMP("dateTimeStamp", DATE_TIME, Variety.ATOMIC),
    DATE("date", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    TIME("time", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    G_YEAR_MONTH("gYearMonth", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    G_YEAR("gYear", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    G_MONTH_DAY("gMonthDay", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    G_DAY("gDay", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    G_MONTH("gMonth", ANY_ATOMIC_TYPE, Variety.ATOMIC),

    HEX_BINARY("hexBinary", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    BASE64_BINARY("base64Binary", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    QNAME("QName", ANY_ATOMIC_TYPE, Variety.ATOMIC),
    NOTATION("NOTATION", ANY_ATOMIC_TYPE, Variety.ATOMIC),

    NMTOKENS("NMTOKENS", ANY_SIMPLE_TYPE, Variety.LIST),
    IDREFS("IDREFS", ANY_SIMPLE_TYPE, Variety.LIST),
    ENTITIES("ENTITIES", ANY_SIMPLE_TYPE, Variety.LIST),
    NUMERIC("numeric", ANY_SIMPLE_TYPE, Variety.UNION),
    ERROR("error", ANY_SIMPLE_TYPE, Variety.UNION);

    /** What kind of type it is. {@code ANY_SIMPLE} is {@code xs:anySimpleType}'s alone. */
    public enum Variety { COMPLEX, ANY_SIMPLE, ATOMIC, LIST, UNION }

    private static final Map<String, BuiltInType> BY_NAME = new HashMap<>();
    private static final BigInteger UNSIGNED_LONG_MAX = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

    static {
        for (BuiltInType t : values()) {
            BY_NAME.put(t.local, t);
            if (t.variety == Variety.ATOMIC) {
                BuiltInType p = t;
                while (p != ANY_ATOMIC_TYPE && p.base != ANY_ATOMIC_TYPE) p = p.base;
                t.primitive = p;
            }
        }
    }

    private final String local;
    private final BuiltInType base;
    private final Variety variety;
    private final QName name;
    private final String shown;
    private BuiltInType primitive;

    BuiltInType(String local, BuiltInType base, Variety variety) {
        this.local = local;
        this.base = base;
        this.variety = variety;
        this.name = new QName(Namespaces.XS, local, "xs");
        this.shown = "xs:" + local;
    }

    /** The type named {@code local} in the XML Schema namespace, or null. */
    public static BuiltInType named(String local) { return BY_NAME.get(local); }

    /** The type named {@code name}, or null when it names no built-in type. */
    public static BuiltInType named(QName name) { return Namespaces.XS.equals(name.uri()) ? BY_NAME.get(name.local()) : null; }

    public QName qname() { return name; }

    public String local() { return local; }

    /** The type it derives from; null for {@code xs:anyType}. */
    public BuiltInType base() { return base; }

    public Variety variety() { return variety; }

    public boolean isAtomic() { return variety == Variety.ATOMIC; }

    /** Whether an item type may name it: an atomic type, or a union of atomic types ({@code xs:numeric}, {@code xs:error}). */
    public boolean isGeneralizedAtomic() { return variety == Variety.ATOMIC || variety == Variety.UNION; }

    /**
     * The primitive type it derives from; {@code xs:untypedAtomic} and {@code xs:anyAtomicType} are their own, and the
     * integer types are {@code xs:decimal}'s. Null for a type that is not atomic.
     */
    public BuiltInType primitive() { return primitive; }

    /**
     * Whether it is {@code other} or derives from it, or is a member of {@code other} when that is a union. A union derives
     * from {@code other} when each of its members does: {@code xs:numeric} from {@code xs:anyAtomicType}, and
     * {@code xs:error}, which has none, from every type.
     */
    public boolean derivesFrom(BuiltInType other) {
        if (other == NUMERIC && (this == NUMERIC || isNumeric())) return true;
        for (BuiltInType t = this; t != null; t = t.base) if (t == other) return true;
        if (this == NUMERIC) return DOUBLE.derivesFrom(other) && FLOAT.derivesFrom(other) && DECIMAL.derivesFrom(other);
        return this == ERROR;
    }

    /** Whether it is {@code xs:double}, {@code xs:float}, {@code xs:decimal} or derives from one of them. */
    public boolean isNumeric() {
        BuiltInType p = primitive();
        return p == DOUBLE || p == FLOAT || p == DECIMAL;
    }

    /** Whether a cast or a constructor may target it: XPST0080 names the atomic or simple ones that may not. */
    public boolean isCastTarget() {
        return this != ANY_ATOMIC_TYPE && this != ANY_SIMPLE_TYPE && this != NOTATION && variety != Variety.COMPLEX;
    }

    /** For a list type, the type of its items; null otherwise. */
    public BuiltInType itemType() {
        return switch (this) {
            case NMTOKENS -> NMTOKEN;
            case IDREFS -> IDREF;
            case ENTITIES -> ENTITY;
            default -> null;
        };
    }

    /** For an integer type, its least value; null when it has none. */
    public BigInteger min() {
        return switch (this) {
            case POSITIVE_INTEGER -> BigInteger.ONE;
            case LONG -> BigInteger.valueOf(Long.MIN_VALUE);
            case INT -> BigInteger.valueOf(Integer.MIN_VALUE);
            case SHORT -> BigInteger.valueOf(Short.MIN_VALUE);
            case BYTE -> BigInteger.valueOf(Byte.MIN_VALUE);
            case NON_NEGATIVE_INTEGER, UNSIGNED_LONG, UNSIGNED_INT, UNSIGNED_SHORT, UNSIGNED_BYTE -> BigInteger.ZERO;
            default -> null;
        };
    }

    /** For an integer type, its greatest value; null when it has none. */
    public BigInteger max() {
        return switch (this) {
            case NON_POSITIVE_INTEGER -> BigInteger.ZERO;
            case NEGATIVE_INTEGER -> BigInteger.ONE.negate();
            case LONG -> BigInteger.valueOf(Long.MAX_VALUE);
            case INT -> BigInteger.valueOf(Integer.MAX_VALUE);
            case SHORT -> BigInteger.valueOf(Short.MAX_VALUE);
            case BYTE -> BigInteger.valueOf(Byte.MAX_VALUE);
            case UNSIGNED_LONG -> UNSIGNED_LONG_MAX;
            case UNSIGNED_INT -> BigInteger.valueOf(0xFFFF_FFFFL);
            case UNSIGNED_SHORT -> BigInteger.valueOf(0xFFFF);
            case UNSIGNED_BYTE -> BigInteger.valueOf(0xFF);
            default -> null;
        };
    }

    @Override
    public String toString() { return shown; }
}

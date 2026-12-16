package dev.rail8.xslt.types;

import dev.rail8.xslt.regex.Regex;
import dev.rail8.xslt.schema.XsdVersion;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.BuiltInType.Variety;
import java.util.List;

/**
 * A simple type of XML Schema: a built-in one, or one a schema derives by restriction, list or union. Immutable and
 * shared by every thread. It holds its variety, its base type, the item type of a list and the member types of a union,
 * and its facets in effect: those of its base, overlaid with the ones its own restriction writes. {@code xs:anyType} is
 * one too, as the complex base of {@code xs:anySimpleType}, so that every derivation chain ends in it.
 *
 * <p>Built by {@link SimpleTypes}, which also checks a literal against it.
 */
public final class SimpleType {

    // the kinds of constraining facets, also the bits of the masks below
    static final int LENGTH = 0;
    static final int MIN_LENGTH = 1;
    static final int MAX_LENGTH = 2;
    static final int PATTERN = 3;
    static final int ENUMERATION = 4;
    static final int WHITE_SPACE = 5;
    static final int MAX_INCLUSIVE = 6;
    static final int MAX_EXCLUSIVE = 7;
    static final int MIN_EXCLUSIVE = 8;
    static final int MIN_INCLUSIVE = 9;
    static final int TOTAL_DIGITS = 10;
    static final int FRACTION_DIGITS = 11;
    static final int ASSERTION = 12;
    static final int EXPLICIT_TIMEZONE = 13;

    /** The facets' element names in the XML Schema namespace, by kind. */
    static final String[] FACET_NAMES = {"length", "minLength", "maxLength", "pattern", "enumeration", "whiteSpace",
        "maxInclusive", "maxExclusive", "minExclusive", "minInclusive", "totalDigits", "fractionDigits", "assertion",
        "explicitTimezone"};

    static final int PRESERVE = 0;
    static final int REPLACE = 1;
    static final int COLLAPSE = 2;

    static final int OPTIONAL = 0;
    static final int REQUIRED = 1;
    static final int PROHIBITED = 2;

    /** The facets checked on a value after it is read: every kind but pattern, whiteSpace and assertion. */
    static final int VALUE_CHECKS = ~(1 << PATTERN | 1 << WHITE_SPACE | 1 << ASSERTION);

    static final Regex[][] NO_PATTERNS = {};
    static final Facet[] NO_FACETS = {};
    static final SimpleType[] NO_TYPES = {};

    final Variety variety;
    final SimpleType base;
    /** The built-in type it is; null for a type a schema derives. */
    final BuiltInType builtIn;
    /**
     * An atomic type's nearest built-in ancestor, itself when built in, whose lexical rules read its literals; null for
     * {@code xs:anyAtomicType} and for any other variety.
     */
    final BuiltInType kind;
    final SimpleType item;
    final SimpleType[] members;
    final XsdVersion version;
    /** The facets its own restriction writes, in the order written. */
    final List<Facet> written;

    /** The kinds of facets in effect, and those of them that are fixed. */
    final int present;
    final int fixed;
    final int whiteSpace;
    final long length;
    final long minLength;
    final long maxLength;
    final int totalDigits;
    final int fractionDigits;
    final AtomicValue maxInclusive;
    final AtomicValue maxExclusive;
    final AtomicValue minExclusive;
    final AtomicValue minInclusive;
    final int timezone;
    /** Every step's patterns: a literal matches one pattern of each step. */
    final Regex[][] patterns;
    /** The values of the enumeration in effect; null when none is. */
    final Enumeration enumeration;
    /** The assertions of every step, not evaluated here. */
    final Facet[] assertions;
    /**
     * The kinds of facets a value is checked against after it is read: those of {@link #VALUE_CHECKS} that a restriction
     * or list wrote, not those a built-in atomic type's lexical rules already enforce. Zero when a value needs none.
     */
    final int checks;

    SimpleType(Draft d) {
        variety = d.variety;
        base = d.base;
        builtIn = d.builtIn;
        kind = d.kind;
        item = d.item;
        members = d.members;
        version = d.version;
        written = List.copyOf(d.written);
        present = d.present;
        fixed = d.fixed;
        whiteSpace = d.whiteSpace;
        length = d.length;
        minLength = d.minLength;
        maxLength = d.maxLength;
        totalDigits = d.totalDigits;
        fractionDigits = d.fractionDigits;
        maxInclusive = d.maxInclusive;
        maxExclusive = d.maxExclusive;
        minExclusive = d.minExclusive;
        minInclusive = d.minInclusive;
        timezone = d.timezone;
        patterns = d.patterns;
        enumeration = d.enumeration;
        assertions = d.assertions;
        checks = d.checks;
    }

    /** {@code ATOMIC}, {@code LIST} or {@code UNION}; {@code ANY_SIMPLE} for {@code xs:anySimpleType}; {@code COMPLEX} for {@code xs:anyType}. */
    public Variety variety() { return variety; }

    /** The type it restricts: {@code xs:anySimpleType} for a list or union built from items or members; null for {@code xs:anyType}. */
    public SimpleType base() { return base; }

    /** The built-in type it is, or null for a type a schema derives. */
    public BuiltInType builtIn() { return builtIn; }

    /** An atomic type's primitive type; null for {@code xs:anyAtomicType} and for the other varieties. */
    public BuiltInType primitive() { return kind == null ? null : kind.primitive(); }

    /** A list's item type; null for the other varieties. */
    public SimpleType item() { return item; }

    /** A union's member types, in order; empty for the other varieties. */
    public List<SimpleType> members() { return List.of(members); }

    /** The version of XML Schema it was built under, whose lexical rules and facets it follows. */
    public XsdVersion version() { return version; }

    /** The facets its own restriction step writes; empty for a built-in type, a list or a union built from parts. */
    public List<Facet> facets() { return written; }

    /** The assertions of its facets in effect, its ancestors' first, which the caller evaluates. */
    public List<Facet> assertions() { return List.of(assertions); }

    boolean has(int facet) { return (present & 1 << facet) != 0; }

    boolean isFixed(int facet) { return (fixed & 1 << facet) != 0; }

    @Override
    public String toString() {
        return builtIn != null ? builtIn.toString() : "a " + variety.name().toLowerCase(java.util.Locale.ROOT) + " type";
    }

    /** The parts of a type while it is built. */
    static final class Draft {
        Variety variety;
        SimpleType base;
        BuiltInType builtIn;
        BuiltInType kind;
        SimpleType item;
        SimpleType[] members = NO_TYPES;
        XsdVersion version;
        List<Facet> written = List.of();
        int present;
        int fixed;
        int checks;
        int whiteSpace = PRESERVE;
        long length = -1;
        long minLength = -1;
        long maxLength = -1;
        int totalDigits = -1;
        int fractionDigits = -1;
        AtomicValue maxInclusive;
        AtomicValue maxExclusive;
        AtomicValue minExclusive;
        AtomicValue minInclusive;
        int timezone = OPTIONAL;
        Regex[][] patterns = NO_PATTERNS;
        Enumeration enumeration;
        Facet[] assertions = NO_FACETS;

        Draft(Variety variety, SimpleType base, XsdVersion version) {
            this.variety = variety;
            this.base = base;
            this.version = version;
        }

        /** A draft of a restriction of {@code b}: its variety, parts and facets in effect, none written yet. */
        static Draft restricting(SimpleType b, XsdVersion version) {
            Draft d = new Draft(b.variety, b, version);
            d.kind = b.kind;
            d.item = b.item;
            d.members = b.members;
            d.present = b.present;
            d.fixed = b.fixed;
            d.checks = b.checks;
            d.whiteSpace = b.whiteSpace;
            d.length = b.length;
            d.minLength = b.minLength;
            d.maxLength = b.maxLength;
            d.totalDigits = b.totalDigits;
            d.fractionDigits = b.fractionDigits;
            d.maxInclusive = b.maxInclusive;
            d.maxExclusive = b.maxExclusive;
            d.minExclusive = b.minExclusive;
            d.minInclusive = b.minInclusive;
            d.timezone = b.timezone;
            d.patterns = b.patterns;
            d.enumeration = b.enumeration;
            d.assertions = b.assertions;
            return d;
        }

        boolean has(int facet) { return (present & 1 << facet) != 0; }

        void set(int facet, boolean isFixed) {
            present |= 1 << facet;
            checks |= 1 << facet & VALUE_CHECKS;
            if (isFixed) fixed |= 1 << facet;
            else fixed &= ~(1 << facet);
        }
    }
}

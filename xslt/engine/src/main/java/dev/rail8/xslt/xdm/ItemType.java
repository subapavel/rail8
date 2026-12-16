package dev.rail8.xslt.xdm;

import java.util.Iterator;
import java.util.List;

/**
 * An item type of XPath 3.1: {@code item()}, a generalized atomic type, a kind test, or a function, map or array test.
 * It decides whether an item matches it and whether it is a subtype of another item type (XPath 3.1 §2.5.6). Kind tests
 * match nodes only.
 */
public sealed interface ItemType {

    /** Whether {@code item} matches this type. */
    boolean matches(Item item);

    /** Whether every item this type matches, {@code other} matches too. */
    boolean subtypeOf(ItemType other);

    /** {@code item()}. */
    record AnyItem() implements ItemType {
        public static final AnyItem INSTANCE = new AnyItem();

        @Override public boolean matches(Item item) { return true; }

        @Override public boolean subtypeOf(ItemType other) { return other instanceof AnyItem; }

        @Override public String toString() { return "item()"; }
    }

    /** A generalized atomic type: an atomic type, or a union of atomic types such as {@code xs:numeric}. */
    record Atomic(BuiltInType type) implements ItemType {
        public Atomic {
            if (!type.isGeneralizedAtomic()) throw new IllegalArgumentException("not a generalized atomic type: " + type);
        }

        @Override public boolean matches(Item item) { return item instanceof AtomicValue v && v.type().derivesFrom(type); }

        @Override
        public boolean subtypeOf(ItemType other) {
            return other instanceof AnyItem || other instanceof Atomic a && type.derivesFrom(a.type);
        }

        @Override public String toString() { return type.toString(); }
    }

    /** A kind test: it matches nodes, of one kind or of any. */
    sealed interface KindTest extends ItemType, NodeTest
            permits AnyNode, DocumentTest, ElementTest, AttributeTest, SchemaElementTest, SchemaAttributeTest,
            PITest, CommentTest, TextTest, NamespaceNodeTest {

        @Override
        default boolean matches(Item item) { return item instanceof NodeItem n && n.matches(this); }

        @Override
        default boolean subtypeOf(ItemType other) {
            return other instanceof AnyItem || other instanceof AnyNode || kindSubtype(other);
        }

        /** Whether this kind test is a subtype of {@code other} by their kinds, names and types. */
        default boolean kindSubtype(ItemType other) { return getClass() == other.getClass() && equals(other); }
    }

    /** {@code node()}. */
    record AnyNode() implements KindTest {
        public static final AnyNode INSTANCE = new AnyNode();

        @Override public String toString() { return "node()"; }
    }

    /** {@code document-node()}, or with an element or schema-element test for its element; {@code element} null for none. */
    record DocumentTest(KindTest element) implements KindTest {
        public DocumentTest {
            if (element != null && !(element instanceof ElementTest || element instanceof SchemaElementTest)) {
                throw new IllegalArgumentException("a document test holds an element test");
            }
        }

        @Override
        public boolean kindSubtype(ItemType other) {
            return other instanceof DocumentTest d && (d.element == null || element != null && element.subtypeOf(d.element));
        }

        @Override public String toString() { return "document-node(" + (element == null ? "" : element) + ")"; }
    }

    /**
     * {@code element(name, type)}: {@code name} null for any; {@code type} null when the test names none, which is
     * {@code xs:anyType} with nilled elements allowed; {@code nillable} whether a nilled element matches.
     */
    record ElementTest(QName name, BuiltInType type, boolean nillable) implements KindTest {
        @Override
        public boolean kindSubtype(ItemType other) {
            if (other instanceof SchemaElementTest) return false;
            if (!(other instanceof ElementTest e)) return false;
            BuiltInType mine = type == null ? BuiltInType.ANY_TYPE : type;
            boolean myNil = type == null || nillable;
            boolean theirNil = e.type == null || e.nillable;
            return (e.name == null || e.name.equals(name)) && (e.type == null || mine.derivesFrom(e.type)) && (!myNil || theirNil);
        }

        @Override
        public String toString() {
            String n = name == null ? "*" : name.lexical();
            return "element(" + (type == null && name == null ? "" : n) + (type == null ? "" : ", " + type + (nillable ? "?" : "")) + ")";
        }
    }

    /** {@code attribute(name, type)}: {@code name} null for any; {@code type} null when the test names none. */
    record AttributeTest(QName name, BuiltInType type) implements KindTest {
        @Override
        public boolean kindSubtype(ItemType other) {
            if (!(other instanceof AttributeTest a)) return false;
            BuiltInType mine = type == null ? BuiltInType.ANY_SIMPLE_TYPE : type;
            return (a.name == null || a.name.equals(name)) && (a.type == null || mine.derivesFrom(a.type));
        }

        @Override
        public String toString() {
            String n = name == null ? "*" : name.lexical();
            return "attribute(" + (type == null && name == null ? "" : n) + (type == null ? "" : ", " + type) + ")";
        }
    }

    /** {@code schema-element(name)}. */
    record SchemaElementTest(QName name) implements KindTest {
        @Override
        public boolean kindSubtype(ItemType other) {
            return other instanceof SchemaElementTest s && s.name.equals(name) || other instanceof ElementTest e && e.name == null && e.type == null;
        }

        @Override public String toString() { return "schema-element(" + name.lexical() + ")"; }
    }

    /** {@code schema-attribute(name)}. */
    record SchemaAttributeTest(QName name) implements KindTest {
        @Override
        public boolean kindSubtype(ItemType other) {
            return other instanceof SchemaAttributeTest s && s.name.equals(name) || other instanceof AttributeTest a && a.name == null && a.type == null;
        }

        @Override public String toString() { return "schema-attribute(" + name.lexical() + ")"; }
    }

    /** {@code processing-instruction(target)}: {@code target} null for any. */
    record PITest(String target) implements KindTest {
        @Override
        public boolean kindSubtype(ItemType other) {
            return other instanceof PITest p && (p.target == null || p.target.equals(target));
        }

        @Override public String toString() { return "processing-instruction(" + (target == null ? "" : target) + ")"; }
    }

    /** {@code comment()}. */
    record CommentTest() implements KindTest {
        @Override public String toString() { return "comment()"; }
    }

    /** {@code text()}. */
    record TextTest() implements KindTest {
        @Override public String toString() { return "text()"; }
    }

    /** {@code namespace-node()}. */
    record NamespaceNodeTest() implements KindTest {
        @Override public String toString() { return "namespace-node()"; }
    }

    /** {@code function(*)}: any function item, maps and arrays among them. */
    record AnyFunctionTest() implements ItemType {
        public static final AnyFunctionTest INSTANCE = new AnyFunctionTest();

        @Override public boolean matches(Item item) { return item instanceof FunctionItem; }

        @Override
        public boolean subtypeOf(ItemType other) { return other instanceof AnyItem || other instanceof AnyFunctionTest; }

        @Override public String toString() { return "function(*)"; }
    }

    /** {@code function(params) as result}. */
    record FunctionTest(List<SequenceType> params, SequenceType result) implements ItemType {
        public FunctionTest {
            params = List.copyOf(params);
        }

        @Override
        public boolean matches(Item item) {
            return switch (item) {
                case MapItem m -> params.size() == 1 && params.getFirst().subtypeOf(ONE_ATOMIC)
                        && result.occurrence().allowsZero() && allValues(m, result);
                case ArrayItem a -> params.size() == 1 && params.getFirst().subtypeOf(ONE_INTEGER) && allMembers(a, result);
                case FunctionItem f -> f.arity() == params.size() && f.signature().subtypeOf(this);
                default -> false;
            };
        }

        @Override
        public boolean subtypeOf(ItemType other) {
            if (other instanceof AnyItem || other instanceof AnyFunctionTest) return true;
            if (!(other instanceof FunctionTest f) || f.params.size() != params.size()) return false;
            for (int i = 0; i < params.size(); i++) if (!f.params.get(i).subtypeOf(params.get(i))) return false;
            return result.subtypeOf(f.result);
        }

        @Override
        public String toString() {
            StringBuilder b = new StringBuilder("function(");
            for (int i = 0; i < params.size(); i++) b.append(i == 0 ? "" : ", ").append(params.get(i));
            return b.append(") as ").append(result).toString();
        }
    }

    /** {@code map(*)}. */
    record AnyMapTest() implements ItemType {
        public static final AnyMapTest INSTANCE = new AnyMapTest();

        @Override public boolean matches(Item item) { return item instanceof MapItem; }

        @Override
        public boolean subtypeOf(ItemType other) {
            return other instanceof AnyItem || other instanceof AnyFunctionTest || other instanceof AnyMapTest
                    || other instanceof MapTest m && m.key.type() == BuiltInType.ANY_ATOMIC_TYPE && SequenceType.ANY.subtypeOf(m.value)
                    || other instanceof FunctionTest f && new MapTest(new Atomic(BuiltInType.ANY_ATOMIC_TYPE), SequenceType.ANY).subtypeOf(f);
        }

        @Override public String toString() { return "map(*)"; }
    }

    /** {@code map(key, value)}. */
    record MapTest(Atomic key, SequenceType value) implements ItemType {
        @Override
        public boolean matches(Item item) {
            if (!(item instanceof MapItem m)) return false;
            for (SequenceIterator keys = m.keys(); ; ) {
                Item k = keys.next();
                if (k == null) return true;
                if (!key.matches(k) || !value.matches(m.get((AtomicValue) k))) return false;
            }
        }

        @Override
        public boolean subtypeOf(ItemType other) {
            return switch (other) {
                case AnyItem _ -> true;
                case AnyFunctionTest _ -> true;
                case AnyMapTest _ -> true;
                case MapTest m -> key.subtypeOf(m.key) && value.subtypeOf(m.value);
                case FunctionTest f -> f.params().size() == 1 && f.params().getFirst().subtypeOf(ONE_ATOMIC)
                        && optional(value).subtypeOf(f.result());
                default -> false;
            };
        }

        @Override public String toString() { return "map(" + key + ", " + value + ")"; }
    }

    /** {@code array(*)}. */
    record AnyArrayTest() implements ItemType {
        public static final AnyArrayTest INSTANCE = new AnyArrayTest();

        @Override public boolean matches(Item item) { return item instanceof ArrayItem; }

        @Override
        public boolean subtypeOf(ItemType other) {
            return other instanceof AnyItem || other instanceof AnyFunctionTest || other instanceof AnyArrayTest
                    || other instanceof ArrayTest a && SequenceType.ANY.subtypeOf(a.member)
                    || other instanceof FunctionTest f && new ArrayTest(SequenceType.ANY).subtypeOf(f);
        }

        @Override public String toString() { return "array(*)"; }
    }

    /** {@code array(member)}. */
    record ArrayTest(SequenceType member) implements ItemType {
        @Override
        public boolean matches(Item item) { return item instanceof ArrayItem a && allMembers(a, member); }

        @Override
        public boolean subtypeOf(ItemType other) {
            return switch (other) {
                case AnyItem _ -> true;
                case AnyFunctionTest _ -> true;
                case AnyArrayTest _ -> true;
                case ArrayTest a -> member.subtypeOf(a.member);
                case FunctionTest f -> f.params().size() == 1 && f.params().getFirst().subtypeOf(ONE_INTEGER) && member.subtypeOf(f.result());
                default -> false;
            };
        }

        @Override public String toString() { return "array(" + member + ")"; }
    }

    /** {@code xs:anyAtomicType}, exactly one. */
    SequenceType ONE_ATOMIC = new SequenceType(new Atomic(BuiltInType.ANY_ATOMIC_TYPE), Occurrence.ONE);

    /** {@code xs:integer}, exactly one. */
    SequenceType ONE_INTEGER = new SequenceType(new Atomic(BuiltInType.INTEGER), Occurrence.ONE);

    /** {@code type} with the empty sequence allowed: what looking up a key that may be absent gives. */
    private static SequenceType optional(SequenceType type) {
        if (type.item() == null || type.occurrence().allowsZero()) return type;
        return new SequenceType(type.item(), type.occurrence().allowsMany() ? Occurrence.ZERO_OR_MORE : Occurrence.ZERO_OR_ONE);
    }

    private static boolean allValues(MapItem m, SequenceType type) {
        for (SequenceIterator keys = m.keys(); ; ) {
            Item k = keys.next();
            if (k == null) return true;
            if (!type.matches(m.get((AtomicValue) k))) return false;
        }
    }

    private static boolean allMembers(ArrayItem a, SequenceType type) {
        for (Iterator<Sequence> it = a.members(); it.hasNext(); ) if (!type.matches(it.next())) return false;
        return true;
    }
}

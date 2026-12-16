package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.Occurrence;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.SequenceType;

import java.util.List;
import java.util.function.UnaryOperator;

/** The constructor functions of the built-in atomic types, {@code xs:integer#1} and its kin, as function items. */
final class Constructors {

    private Constructors() { }

    /** The constructor function {@code name}, or the empty sequence when it names no type a cast may target. */
    static Sequence function(QName name, UnaryOperator<String> namespaces) {
        BuiltInType t = BuiltInType.named(name);
        if (t == null || !t.isCastTarget()) return Items.EMPTY;
        return new Constructor(t, namespaces);
    }

    /** {@code xs:T#1}: casts its argument, atomized, to T, with the namespaces of where it was named for QNames. */
    static final class Constructor extends Fn {
        private final BuiltInType type;
        private final UnaryOperator<String> namespaces;

        Constructor(BuiltInType type, UnaryOperator<String> namespaces) {
            this.type = type;
            this.namespaces = namespaces;
        }

        @Override QName name() { return type.qname(); }

        @Override public int arity() { return 1; }

        @Override
        public ItemType.FunctionTest signature() {
            ItemType result = type.isAtomic() ? new ItemType.Atomic(type) : new ItemType.Atomic(BuiltInType.ANY_ATOMIC_TYPE);
            SequenceType param = new SequenceType(new ItemType.Atomic(BuiltInType.ANY_ATOMIC_TYPE), Occurrence.ZERO_OR_ONE);
            // xs:error, a union without members, has no value: its constructor returns the empty sequence or fails
            if (type == BuiltInType.ERROR) return new ItemType.FunctionTest(List.of(param), SequenceType.EMPTY);
            return new ItemType.FunctionTest(List.of(param), new SequenceType(result, type.isAtomic() ? Occurrence.ZERO_OR_ONE : Occurrence.ZERO_OR_MORE));
        }

        @Override
        Sequence once(Ctx c, Sequence[] args, int at) {
            SequenceIterator it = Values.atomize(args[0].iterate(), at);
            AtomicValue v = (AtomicValue) it.next();
            if (v == null) return Items.EMPTY;
            if (it.next() != null) throw Errors.type("XPTY0004", "a constructor function takes at most one value", at);
            return Casts.castAny(v, type, namespaces, at);
        }
    }
}

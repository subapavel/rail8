package dev.rail8.xslt.xdm;

/**
 * A function item: one that can be called with {@link #arity()} arguments. Maps and arrays are function items; the
 * functions the compiler makes (inline functions, named references, partial applications) are closures over its code.
 */
public non-sealed interface FunctionItem extends Item {

    /** The number of arguments it takes. */
    int arity();

    /** Its type: the parameter types and the result type of its signature. */
    ItemType.FunctionTest signature();
}

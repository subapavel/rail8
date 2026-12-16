package dev.rail8.xslt.types;

/** The namespaces in scope where a literal is written, for the prefixes of an {@code xs:QName} or {@code xs:NOTATION}. */
@FunctionalInterface
public interface NamespaceLookup {

    /** The namespace bound to {@code prefix}, {@code ""} being the default namespace; null when it is unbound. */
    String uri(String prefix);
}

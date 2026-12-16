package dev.rail8.xslt.types;

import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xpath.Ast;

/**
 * One constraining facet as a schema writes it in a restriction.
 *
 * @param kind the facet's element name, in the XML Schema namespace for the facets of XML Schema
 * @param lexical its {@code value} attribute as written; for an assertion, its {@code test}
 * @param fixed its {@code fixed} attribute
 * @param ns the namespaces in scope at the facet, for an enumeration's or bound's QName; may be null for other facets
 * @param assertion an assertion's test, parsed; null for other facets
 * @param where an index the caller maps back to the facet's place; a problem with this facet carries it
 */
public record Facet(QName kind, String lexical, boolean fixed, NamespaceLookup ns, Ast assertion, int where) { }

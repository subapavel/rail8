package dev.rail8.steps.xslt;

import java.util.function.UnaryOperator;
import net.sf.saxon.Configuration;
import net.sf.saxon.event.PipelineConfiguration;
import net.sf.saxon.expr.Expression;
import net.sf.saxon.expr.StaticContext;
import net.sf.saxon.expr.StringLiteral;
import net.sf.saxon.expr.XPathContext;
import net.sf.saxon.functions.ScalarSystemFunction;
import net.sf.saxon.functions.registry.XPath31FunctionSet;
import net.sf.saxon.om.AttributeInfo;
import net.sf.saxon.om.AttributeMap;
import net.sf.saxon.om.Item;
import net.sf.saxon.om.NamespaceMap;
import net.sf.saxon.om.NamespaceUri;
import net.sf.saxon.om.NodeInfo;
import net.sf.saxon.om.NodeName;
import net.sf.saxon.s9api.Location;
import net.sf.saxon.style.Compilation;
import net.sf.saxon.style.DataElement;
import net.sf.saxon.style.ExpressionContext;
import net.sf.saxon.style.StyleElement;
import net.sf.saxon.style.StyleNodeFactory;
import net.sf.saxon.style.XSLForEachGroup;
import net.sf.saxon.style.XSLMergeKey;
import net.sf.saxon.style.XSLSort;
import net.sf.saxon.trans.XPathException;
import net.sf.saxon.tree.linked.ElementImpl;
import net.sf.saxon.tree.linked.NodeImpl;
import net.sf.saxon.type.SchemaType;
import net.sf.saxon.value.AtomicValue;
import net.sf.saxon.value.StringValue;

/**
 * The maker of the elements of a stylesheet's tree, which checks each XSLT element as the compiler will read it: after
 * {@code use-when} has discarded its branches and its shadow attributes have been evaluated. A value off its list is
 * refused in the module that holds it and left out of the element, so the processor never acts on it.
 * <ul>
 *   <li>Every {@code xsl:output}, named or not: its {@code method} and {@code encoding} are checked against their lists.</li>
 *   <li>Each collation a {@code default-collation} or {@code xsl:default-collation} attribute names is checked as
 *       written, before the processor resolves it against a base.</li>
 *   <li>A collation written on {@code xsl:sort}, {@code xsl:merge-key}, {@code xsl:for-each-group} or {@code xsl:key}
 *       is checked as written, before the processor resolves it against a base. One that {@code xsl:sort} or
 *       {@code xsl:merge-key} computes is checked as computed, when the message runs, before the processor resolves it;
 *       so is one that {@code xsl:for-each-group} computes, which the processor is kept from folding ({@link #unfolded}).</li>
 * </ul>
 */
final class ListedStyleNodes extends StyleNodeFactory {

    ListedStyleNodes(Configuration config, Compilation compilation) {
        super(config, compilation);
    }

    @Override
    public ElementImpl makeElementNode(NodeInfo parent, NodeName elemName, SchemaType elemType, boolean isNilled, AttributeMap attlist,
                                       NamespaceMap namespaces, PipelineConfiguration pipe, Location location, int sequence) {
        AttributeMap checked = attlist;
        if (!(parent instanceof DataElement)) {
            boolean xslt = elemName.getNamespaceUri().equals(NamespaceUri.XSLT);
            String module = location.getSystemId();
            for (AttributeInfo attribute : attlist) {
                Refusals.Kind refused = xslt ? refused(elemName.getLocalPart(), attribute) : refusedOnLiteral(attribute);
                if (refused != null) {
                    Refusals.record(module, refused.sentence);
                    checked = checked.remove(attribute.getNodeName());
                }
            }
        }
        return super.makeElementNode(parent, elemName, elemType, isNilled, checked, namespaces, pipe, location, sequence);
    }

    /** The kind of refusal of {@code attribute} of the XSLT element {@code element}; {@code null} when it is not refused. */
    private static Refusals.Kind refused(String element, AttributeInfo attribute) {
        NodeName name = attribute.getNodeName();
        String value = attribute.getValue();
        if (!name.getNamespaceUri().isEmpty()) return null;
        if (name.getLocalPart().equals("default-collation")) return defaultCollation(value);
        if (element.equals("output")) {
            if (name.getLocalPart().equals("method") && !Allowed.METHODS.contains(value.strip())) return Refusals.Kind.METHOD;
            if (name.getLocalPart().equals("encoding") && Allowed.encoding(value) == null) return Refusals.Kind.ENCODING;
            return null;
        }
        boolean collation = name.getLocalPart().equals("collation")
                && (element.equals("key") || element.equals("for-each-group") && value.indexOf('{') < 0);
        return collation && !Allowed.collation(value.strip()) ? Refusals.Kind.COLLATION : null;
    }

    /** The kind of refusal of {@code attribute} of an element outside the XSLT namespace; {@code null} when it is not refused. */
    private static Refusals.Kind refusedOnLiteral(AttributeInfo attribute) {
        NodeName name = attribute.getNodeName();
        return name.getNamespaceUri().equals(NamespaceUri.XSLT) && name.getLocalPart().equals("default-collation")
                ? defaultCollation(attribute.getValue()) : null;
    }

    /** {@link Refusals.Kind#COLLATION} unless every collation the list {@code value} names, as written, is on the list. */
    private static Refusals.Kind defaultCollation(String value) {
        for (String token : value.strip().split("\\s+")) {
            if (!token.isEmpty() && !Allowed.collation(token)) return Refusals.Kind.COLLATION;
        }
        return null;
    }

    @Override
    protected StyleElement makeXSLElement(int f, NodeImpl parent) {
        StyleElement made = super.makeXSLElement(f, parent);
        if (made != null && made.getClass() == XSLSort.class) return new ListedSort();
        if (made != null && made.getClass() == XSLMergeKey.class) return new ListedMergeKey();
        return made;
    }

    /** {@code collation} when it is on the list; refused otherwise. */
    static void listed(String collation) throws XPathException {
        if (!Allowed.collation(collation)) throw Refusals.refuse(Refusals.Kind.COLLATION);
    }

    /**
     * The collation {@code name} gives, as written or as computed: a written one is checked now, in the module
     * {@code element} is in; a computed one is answered by a call that checks it when it is evaluated.
     */
    static Expression collation(Expression name, StyleElement element) {
        if (name == null) return null;
        if (name instanceof StringLiteral written) {
            if (!Allowed.collation(written.stringify().strip())) Refusals.record(element.getSystemId(), Refusals.Kind.COLLATION.sentence);
            return name;
        }
        ListedCollationName check = new ListedCollationName();
        check.setDetails(XPath31FunctionSet.getInstance().getFunctionDetails("string", 1));
        check.setArity(1);
        check.setRetainedStaticContext(element.makeRetainedStaticContext());
        return check.makeFunctionCall(new Expression[] {name});
    }

    /** {@code xsl:sort} whose collation is checked before the processor resolves it. */
    static final class ListedSort extends XSLSort {
        @Override
        protected void prepareAttributes() {
            super.prepareAttributes();
            collationName = collation(collationName, this);
        }
    }

    /** {@code xsl:merge-key} whose collation is checked before the processor resolves it. */
    static final class ListedMergeKey extends XSLMergeKey {
        @Override
        protected void prepareAttributes() {
            super.prepareAttributes();
            collationName = collation(collationName, this);
        }
    }

    /**
     * {@code parsed} as a part of the collation of {@code xsl:for-each-group}, which the processor folds and resolves
     * against a base itself when it is constant: wrapped in a call the processor never evaluates before the message, so
     * that the collation is computed then and checked as computed before it is resolved; {@code parsed} itself for
     * every other attribute.
     */
    static Expression unfolded(Expression parsed, StaticContext context) {
        if (!(context instanceof ExpressionContext attribute) || !(attribute.getStyleElement() instanceof XSLForEachGroup)
                || attribute.getAttributeName() == null || !attribute.getAttributeName().getNamespaceUri().isEmpty()
                || !attribute.getAttributeName().getLocalPart().equals("collation")) {
            return parsed;
        }
        return Unfolded.call(parsed, context, UnaryOperator.identity());
    }

    /** The string value of a computed collation, refused when it is not on the list. */
    static final class ListedCollationName extends ScalarSystemFunction {
        @Override
        public AtomicValue evaluate(Item arg, XPathContext context) throws XPathException {
            String collation = arg.getStringValue();
            listed(collation.strip());
            return new StringValue(collation);
        }
    }
}

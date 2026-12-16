package dev.rail8.xslt.xdm;

import dev.rail8.xslt.tree.Names;
import dev.rail8.xslt.tree.Tree;

import java.nio.charset.StandardCharsets;

/**
 * A node: a tree and a handle in it. A handle is a node index of the tree, {@code Tree.ATTRIBUTE | i} for attribute
 * {@code i}, or {@code Tree.NAMESPACE | i} for a namespace node of element {@code owner}, made from namespace declaration
 * {@code i} of that element or of an ancestor ({@link #XML_BINDING} for the binding of {@code xml} every element has).
 * Two nodes are the same node when their tree, handle and owner are the same. Nodes of an untyped tree read as
 * {@code xs:untyped} and {@code xs:untypedAtomic}.
 */
public final class NodeItem implements Item {

    /** The kinds of node, as XDM names them. */
    public static final int DOCUMENT = 0, ELEMENT = 1, TEXT = 2, COMMENT = 3, PI = 4, ATTRIBUTE = 5, NAMESPACE = 6;

    /** The declaration index of the namespace node that binds {@code xml}. */
    public static final int XML_BINDING = 0x3FFFFFFF;

    private final Tree tree;
    private final int handle;
    private final int owner;

    private NodeItem(Tree tree, int handle, int owner) {
        this.tree = tree;
        this.handle = handle;
        this.owner = owner;
    }

    /** Node {@code n} of {@code tree}, a node index or an attribute handle. */
    public static NodeItem of(Tree tree, int handle) { return new NodeItem(tree, handle, -1); }

    /** The namespace node of element {@code element} made from declaration {@code declaration}. */
    public static NodeItem namespace(Tree tree, int element, int declaration) {
        return new NodeItem(tree, Tree.NAMESPACE | declaration, element);
    }

    public Tree tree() { return tree; }

    public int handle() { return handle; }

    /** The node index of a tree node; for an attribute or a namespace node, the element it belongs to. */
    public int index() {
        if ((handle & Tree.NAMESPACE) != 0) return owner;
        if ((handle & Tree.ATTRIBUTE) != 0) return tree.attrOwner[handle & 0x3FFFFFFF];
        return handle;
    }

    /** One of {@link #DOCUMENT}, {@link #ELEMENT}, {@link #TEXT}, {@link #COMMENT}, {@link #PI}, {@link #ATTRIBUTE}, {@link #NAMESPACE}. */
    public int kind() {
        if ((handle & Tree.NAMESPACE) != 0) return NAMESPACE;
        if ((handle & Tree.ATTRIBUTE) != 0) return ATTRIBUTE;
        return tree.kindOf(handle);
    }

    /** The node's expanded name; null for a document, text or comment node, and for a namespace node without prefix. */
    public QName name() {
        switch (kind()) {
            case ELEMENT -> {
                int w = tree.name[handle];
                return new QName(tree.uri(w), tree.local(w), tree.prefixOf(handle));
            }
            case ATTRIBUTE -> {
                int w = tree.attrName[handle & 0x3FFFFFFF];
                return new QName(tree.uri(w), tree.local(w), tree.prefixOf(handle));
            }
            case PI -> {
                return new QName("", tree.local(tree.name[handle]), "");
            }
            case NAMESPACE -> {
                String p = namespacePrefix();
                return p.isEmpty() ? null : new QName("", p, "");
            }
            default -> {
                return null;
            }
        }
    }

    /** The local part of the node's name; "" when it has none. */
    public String localName() {
        return switch (kind()) {
            case ELEMENT, PI -> tree.local(tree.name[handle]);
            case ATTRIBUTE -> tree.local(tree.attrName[handle & 0x3FFFFFFF]);
            case NAMESPACE -> namespacePrefix();
            default -> "";
        };
    }

    /** The namespace URI of the node's name; "" when it has none. */
    public String namespaceUri() {
        return switch (kind()) {
            case ELEMENT -> tree.uri(tree.name[handle]);
            case ATTRIBUTE -> tree.uri(tree.attrName[handle & 0x3FFFFFFF]);
            default -> "";
        };
    }

    /** The prefix a namespace node binds; "" for the default namespace. */
    public String namespacePrefix() {
        int d = handle & 0x3FFFFFFF;
        return d == XML_BINDING ? "xml" : tree.prefixString(tree.nsPrefix[d]);
    }

    /** The URI a namespace node binds. */
    public String namespaceBinding() {
        int d = handle & 0x3FFFFFFF;
        return d == XML_BINDING ? Names.XML_URI : tree.docNames.uri(tree.nsUri[d]);
    }

    /** The parent: null for a document node, and for a node without one. */
    public NodeItem parent() {
        if ((handle & Tree.NAMESPACE) != 0) return owner < 0 ? null : of(tree, owner);
        if ((handle & Tree.ATTRIBUTE) != 0) {
            int o = tree.attrOwner[handle & 0x3FFFFFFF];
            return o < 0 ? null : of(tree, o);
        }
        int p = tree.parent[handle];
        return p < 0 || handle == 0 ? null : of(tree, p);
    }

    /** The root of the node's tree: the node itself for a parentless attribute or namespace node. */
    public NodeItem root() { return index() < 0 ? this : of(tree, 0); }

    /** The string value (XDM §5.13). */
    public String stringValue() {
        return switch (kind()) {
            case ATTRIBUTE, TEXT, COMMENT, PI -> tree.value(handle);
            case NAMESPACE -> namespaceBinding();
            default -> descendantText(tree, handle);
        };
    }

    /** The typed value: {@code xs:untypedAtomic} of the string value, or {@code xs:string} for a comment, PI or namespace node. */
    public AtomicValue typedValue() {
        int k = kind();
        return k == COMMENT || k == PI || k == NAMESPACE ? StringValue.of(stringValue()) : StringValue.untyped(stringValue());
    }

    /** The text of the descendants of document or element {@code n}, in document order. */
    static String descendantText(Tree t, int n) {
        int end = t.end[n];
        int first = -1;
        int count = 0;
        long bytes = 0;
        for (int i = n + 1; i < end; i++) {
            if ((t.kind[i] & 7) == Tree.TEXT) {
                if (first < 0) first = i;
                count++;
                bytes += t.name[i];
            }
        }
        if (count == 0) return "";
        if (count == 1) return new String(t.text, t.data[first], t.name[first], StandardCharsets.UTF_8);
        byte[] out = new byte[Math.toIntExact(bytes)];
        int o = 0;
        for (int i = first; i < end; i++) {
            if ((t.kind[i] & 7) == Tree.TEXT) {
                System.arraycopy(t.text, t.data[i], out, o, t.name[i]);
                o += t.name[i];
            }
        }
        return new String(out, StandardCharsets.UTF_8);
    }

    /** Whether this node matches kind test {@code test}, on an untyped tree. */
    public boolean matches(ItemType.KindTest test) {
        int k = kind();
        return switch (test) {
            case ItemType.AnyNode _ -> true;
            case ItemType.TextTest _ -> k == TEXT;
            case ItemType.CommentTest _ -> k == COMMENT;
            case ItemType.NamespaceNodeTest _ -> k == NAMESPACE;
            case ItemType.PITest p -> k == PI && (p.target() == null || p.target().equals(localName()));
            case ItemType.DocumentTest d -> k == DOCUMENT && (d.element() == null || onlyElement(d.element()));
            case ItemType.ElementTest e -> k == ELEMENT && nameIs(e.name()) && untypedMatches(e.type(), BuiltInType.UNTYPED);
            case ItemType.AttributeTest a -> k == ATTRIBUTE && nameIs(a.name()) && untypedMatches(a.type(), BuiltInType.UNTYPED_ATOMIC);
            case ItemType.SchemaElementTest _, ItemType.SchemaAttributeTest _ -> false;
        };
    }

    private boolean nameIs(QName name) {
        return name == null || name.local().equals(localName()) && name.uri().equals(namespaceUri());
    }

    private static boolean untypedMatches(BuiltInType wanted, BuiltInType annotation) {
        return wanted == null || annotation.derivesFrom(wanted);
    }

    /** Whether a document node has exactly one element child, matching {@code test}, and no text child. */
    private boolean onlyElement(ItemType.KindTest test) {
        NodeItem element = null;
        for (int c = 1; c < tree.end[0]; c = tree.end[c]) {
            int k = tree.kindOf(c);
            if (k == ELEMENT) {
                if (element != null) return false;
                element = of(tree, c);
            } else if (k == TEXT) {
                return false;
            }
        }
        return element != null && element.matches(test);
    }

    /** Negative, zero or positive as this node is before, the same as, or after {@code other} in document order. */
    public int compareOrder(NodeItem other) {
        if (tree != other.tree) return Long.compare(tree.id, other.tree.id);
        int a = index();
        int b = other.index();
        if (a != b) return Integer.compare(a, b);
        return Long.compare(rank(), other.rank());
    }

    /** Orders the node among those of one element: the element, its namespace nodes, then its attributes. */
    private long rank() {
        if ((handle & Tree.NAMESPACE) != 0) return 1L + (handle & 0x3FFFFFFF);
        if ((handle & Tree.ATTRIBUTE) != 0) return (1L << 31) + (handle & 0x3FFFFFFF);
        return 0;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof NodeItem n && n.tree == tree && n.handle == handle && n.owner == owner;
    }

    @Override
    public int hashCode() { return (System.identityHashCode(tree) * 31 + handle) * 31 + owner; }

    @Override
    public String toString() { return "node(" + kind() + " " + handle + ")"; }
}

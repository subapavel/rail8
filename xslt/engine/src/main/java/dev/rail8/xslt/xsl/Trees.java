package dev.rail8.xslt.xsl;

import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;

import java.util.LinkedHashMap;
import java.util.Map;

/** What instructions read of a tree's nodes directly: in-scope namespaces, attributes, children. */
final class Trees {

    private Trees() { }

    /** The namespaces in scope at element {@code e}, by prefix, {@code ""} for the default; the xml prefix left out. */
    static Map<String, String> inScope(NodeItem e) {
        Tree t = e.tree();
        // a tree with no declarations binds only the element's own namespace, which no name has here
        if (t.namespaces == 0 && t.uriCode(t.name[e.handle()]) == 0) return Map.of();
        Map<String, String> m = new LinkedHashMap<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int n = e.handle(); n >= 0; n = n == 0 ? -1 : t.parent[n]) {
            if (t.kindOf(n) != Tree.ELEMENT) break;
            int first = t.firstNamespace(n);
            if (first < 0) continue;
            for (int i = first; i < t.namespaces && t.nsOwner[i] == n; i++) {
                String p = t.prefixString(t.nsPrefix[i]);
                if (!seen.add(p)) continue;
                int u = t.nsUri[i];
                if (u != 0) m.put(p, t.docNames.uri(u));
            }
        }
        // the element's own name and its attributes' names are bound even where no declaration says so
        QName name = e.name();
        if (!name.uri().isEmpty() && !m.containsKey(name.prefix())) m.put(name.prefix(), name.uri());
        m.remove("xml");
        return m;
    }

    /**
     * Writes a copy of element {@code e} and its descendants without the namespaces their names do not use: a copied
     * element inherits none from its copied parent.
     */
    static void copyWithoutNamespaces(NodeItem e, Emit out, int at) {
        Tree t = e.tree();
        int h = e.handle();
        out.startElement(e.name(), at);
        out.inheritNamespaces(false);
        for (int a = t.data[h]; a >= 0 && a < t.attributes && t.attrOwner[a] == h; a++) {
            NodeItem attr = NodeItem.of(t, Tree.ATTRIBUTE | a);
            out.attribute(attr.name(), attr.stringValue(), at);
        }
        for (int k = h + 1; k < t.end[h]; k = t.end[k]) {
            NodeItem child = NodeItem.of(t, k);
            if (t.kindOf(k) == Tree.ELEMENT) copyWithoutNamespaces(child, out, at);
            else out.item(child, at);
        }
        out.endElement(null);
    }
}

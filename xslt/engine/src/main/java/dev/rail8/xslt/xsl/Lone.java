package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xml.TreeWriter;
import dev.rail8.xslt.xml.XmlRuntime;
import dev.rail8.xslt.xml.XmlScanner;

import java.nio.charset.StandardCharsets;

/** Parentless nodes: each the only node of a tree of its own. */
final class Lone {

    private Lone() { }

    private static TreeWriter writer(Ctx c) {
        XmlRuntime rt = c.env.xml();
        return TreeWriter.fresh(rt, rt.names().snapshot(), 8, c.run.xmlMeter());
    }

    private static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    static NodeItem text(Ctx c, String s) {
        TreeWriter w = writer(c);
        byte[] b = utf8(s);
        if (b.length == 0) w.emptyText();
        else w.text(b, 0, b.length, (b.length == s.length() ? XmlScanner.F_ASCII : 0) | (Emit.whitespace(s) ? XmlScanner.F_WS : 0), false);
        return NodeItem.of(w.finish(null), 0);
    }

    /** A parentless text node whose text the serializer writes without escaping. */
    static NodeItem unescaped(Ctx c, String s) {
        TreeWriter w = writer(c);
        byte[] b = utf8(s);
        if (b.length == 0) w.emptyText();
        else w.text(b, 0, b.length, (b.length == s.length() ? XmlScanner.F_ASCII : 0) | (Emit.whitespace(s) ? XmlScanner.F_WS : 0),
                new int[] {0, b.length});
        return NodeItem.of(w.finish(null), 0);
    }

    static NodeItem comment(Ctx c, String s) {
        TreeWriter w = writer(c);
        byte[] b = utf8(s);
        w.comment(b, 0, b.length, b.length == s.length() ? XmlScanner.F_ASCII : 0);
        return NodeItem.of(w.finish(null), 0);
    }

    static NodeItem pi(Ctx c, String target, String data) {
        TreeWriter w = writer(c);
        byte[] n = utf8(target);
        byte[] b = utf8(data);
        w.pi(w.name(new byte[0], 0, 0, n, 0, n.length), b, 0, b.length);
        return NodeItem.of(w.finish(null), 0);
    }

    static NodeItem attribute(Ctx c, QName name, String value) {
        TreeWriter w = writer(c);
        byte[] u = utf8(name.uri());
        byte[] l = utf8(name.local());
        String prefix = name.uri().isEmpty() ? "" : name.prefix().isEmpty() ? "ns_0" : name.prefix();
        byte[] p = utf8(prefix);
        byte[] v = utf8(value);
        w.loneAttribute(w.name(u, 0, u.length, l, 0, l.length), w.prefix(p, 0, p.length), v, 0, v.length,
                v.length == value.length() ? Tree.A_ASCII : 0);
        return NodeItem.of(w.finish(null), Tree.ATTRIBUTE);
    }

    static NodeItem namespace(Ctx c, String prefix, String uri) {
        TreeWriter w = writer(c);
        byte[] p = utf8(prefix);
        byte[] u = utf8(uri);
        w.loneNamespace(w.prefix(p, 0, p.length), w.uri(u, 0, u.length));
        return NodeItem.namespace(w.finish(null), -1, 0);
    }
}

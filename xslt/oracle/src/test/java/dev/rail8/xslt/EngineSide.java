package dev.rail8.xslt;

import dev.rail8.xslt.oracle.Canon;
import dev.rail8.xslt.oracle.Outcome;
import dev.rail8.xslt.oracle.Side;
import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.run.Unavailable;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.FunctionItem;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The engine as a side: an expression compiled and run through the public contract for its effective boolean value and
 * its first string values, and through the engine's package-private hook for its whole value, which the oracle writes in
 * canonical form; a stylesheet compiled with the modules beside it and run on the input, its principal result serialized
 * as its output declares. The clock is fixed at the oracle's instant, in UTC. A function or instruction the engine does
 * not implement yet makes the case one it {@link Outcome.Cannot cannot} run.
 */
public final class EngineSide implements Side {

    private final Engine engine = new Engine(new Host(InstantSource.fixed(Canon.NOW), ZoneOffset.UTC, Diagnostics.discard()),
            Limits.defaults());

    @Override public String name() { return "rail8"; }

    @Override
    public Outcome xpath(String text, Map<String, String> namespaces, byte[] context) {
        Program p;
        try {
            p = engine.compile(Source.xpath(text, namespaces, Files.none(), Options.defaults()));
        } catch (XmlError e) {
            return new Outcome.Raised(code(e));
        } catch (Unavailable e) {
            return new Outcome.Cannot(String.valueOf(e.getMessage()));
        }
        Input input = Input.of(() -> new ByteArrayInputStream(context), context.length, context.length);
        try {
            String value = part(() -> {
                StringBuilder b = new StringBuilder();
                Sequence v = p.value(input, Bindings.none(), Map.of());
                Run run = p.start();
                sequence(b, v, input.tree(engine.xml(), run));
                return b.toString();
            });
            String truth = part(() -> String.valueOf(p.run(input, Want.truth(), Bindings.none())));
            String strings = part(() -> Canon.strings(p.run(input, Want.strings(Canon.STRINGS), Bindings.none())));
            return Canon.outcome(value, truth, strings);
        } catch (Unavailable e) {
            return new Outcome.Cannot(String.valueOf(e.getMessage()));
        }
    }

    @Override
    public Outcome xslt(Path principal, byte[] input) {
        Program p;
        try {
            p = engine.compile(Source.stylesheet(spelling(principal), beside(principal), Files.none(), Options.defaults()));
        } catch (XmlError e) {
            return new Outcome.Raised(code(e));
        } catch (UnsupportedOperationException e) {
            return new Outcome.Cannot(String.valueOf(e.getMessage()));
        }
        Input in = Input.of(() -> new ByteArrayInputStream(input), input.length, input.length);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            p.run(in, Want.serialized(out, Long.MAX_VALUE), Bindings.none());
        } catch (XmlError e) {
            return new Outcome.Raised(code(e));
        } catch (UnsupportedOperationException e) {
            return new Outcome.Cannot(String.valueOf(e.getMessage()));
        }
        return new Outcome.Value(out.toString(StandardCharsets.UTF_8));
    }

    /** A file's spelling: its absolute {@code file:} URI. */
    private static String spelling(Path file) { return file.toAbsolutePath().normalize().toUri().toString(); }

    /** The files of the directory of {@code principal} and those under it, read when the engine opens them. */
    private static Files beside(Path principal) {
        Set<String> names = new HashSet<>();
        try (var walk = java.nio.file.Files.walk(principal.toAbsolutePath().getParent())) {
            walk.filter(java.nio.file.Files::isRegularFile).forEach(f -> names.add(spelling(f)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Set<String> all = Set.copyOf(names);
        return new Files() {
            @Override public Set<String> names() { return all; }

            @Override
            public Optional<InputStream> open(String spelling) {
                if (!all.contains(spelling)) return Optional.empty();
                try {
                    return Optional.of(java.nio.file.Files.newInputStream(Path.of(URI.create(spelling))));
                } catch (IOException e) {
                    return Optional.empty();
                }
            }
        };
    }

    /** A part of the outcome: its text, or the code of the error it raised. */
    static String part(Supplier<String> p) {
        try {
            return p.get();
        } catch (XmlError e) {
            return Canon.raised(code(e));
        } catch (Unavailable e) {
            throw e;
        } catch (RuntimeException e) {
            // a failure inside the engine, with no error of its contract: a divergence from any answer
            return "failed with " + e.getClass().getName();
        }
    }

    private static String code(XmlError e) {
        return Canon.code(e.code().getNamespaceURI(), e.code().getLocalPart());
    }

    /** The canonical form of {@code v}, nodes of the context document {@code doc} placed in it. */
    private static void sequence(StringBuilder b, Sequence v, Tree doc) {
        b.append('(');
        SequenceIterator it = v.iterate();
        boolean first = true;
        for (Item i; (i = it.next()) != null; ) {
            if (!first) b.append(", ");
            first = false;
            item(b, i, doc);
        }
        b.append(')');
    }

    private static void item(StringBuilder b, Item i, Tree doc) {
        switch (i) {
            case AtomicValue a -> Canon.atomic(b, a.type().qname().uri(), a.type().qname().local(), a.stringValue());
            case NodeItem n -> node(b, n, doc);
            case MapItem m -> {
                List<String> entries = new ArrayList<>();
                m.forEach((k, val) -> {
                    StringBuilder e = new StringBuilder();
                    item(e, k, doc);
                    e.append(": ");
                    sequence(e, val, doc);
                    entries.add(e.toString());
                });
                Canon.map(b, entries);
            }
            case ArrayItem a -> {
                b.append('[');
                boolean first = true;
                for (Iterator<Sequence> it = a.members(); it.hasNext(); ) {
                    if (!first) b.append(", ");
                    first = false;
                    sequence(b, it.next(), doc);
                }
                b.append(']');
            }
            case FunctionItem f -> Canon.function(b, f.arity());
        }
    }

    private static void node(StringBuilder b, NodeItem n, Tree doc) {
        Tree tree = n.tree();
        List<String> steps = new ArrayList<>();
        for (NodeItem at = n; at.parent() != null; at = at.parent()) {
            switch (at.kind()) {
                case NodeItem.ATTRIBUTE -> steps.addFirst("@" + Canon.name(at.namespaceUri(), at.localName()));
                case NodeItem.NAMESPACE -> steps.addFirst("namespace::" + at.namespacePrefix());
                default -> {
                    int parent = at.parent().index();
                    int position = 0;
                    for (int c = parent + 1; c < tree.end[parent]; c = tree.end[c]) {
                        position++;
                        if (c == at.index()) break;
                    }
                    steps.addFirst(Integer.toString(position));
                }
            }
        }
        String kind = switch (n.kind()) {
            case NodeItem.DOCUMENT -> "document";
            case NodeItem.ELEMENT -> "element";
            case NodeItem.ATTRIBUTE -> "attribute";
            case NodeItem.TEXT -> "text";
            case NodeItem.COMMENT -> "comment";
            case NodeItem.PI -> "processing-instruction";
            default -> "namespace";
        };
        String name = switch (n.kind()) {
            case NodeItem.ELEMENT, NodeItem.ATTRIBUTE -> Canon.name(n.namespaceUri(), n.localName());
            case NodeItem.PI, NodeItem.NAMESPACE -> n.localName();
            default -> "";
        };
        Canon.node(b, kind, name, tree == doc, tree.kindOf(0) == Tree.DOCUMENT, steps);
    }
}

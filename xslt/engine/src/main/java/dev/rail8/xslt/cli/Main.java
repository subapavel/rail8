package dev.rail8.xslt.cli;

import dev.rail8.xslt.Bindings;
import dev.rail8.xslt.Diagnostics;
import dev.rail8.xslt.Engine;
import dev.rail8.xslt.Files;
import dev.rail8.xslt.Host;
import dev.rail8.xslt.Input;
import dev.rail8.xslt.Limits;
import dev.rail8.xslt.Options;
import dev.rail8.xslt.Program;
import dev.rail8.xslt.Source;
import dev.rail8.xslt.Want;
import dev.rail8.xslt.Where;
import dev.rail8.xslt.XmlError;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.InstantSource;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.xml.namespace.QName;

/**
 * The engine on the command line: a stylesheet run over an XML document, its principal result serialized as its
 * {@code xsl:output} says, or an XPath expression evaluated on a document, the string value of each item on a line of
 * its own.
 *
 * <pre>
 * Main [--param name=expression]... [--static name=expression]... [--template name] [--mode name] stylesheet.xsl [input.xml]
 * Main --xpath expression [input.xml]
 * </pre>
 *
 * <p>The input is the named file, {@code -} for standard input, or absent when none is named. The stylesheet's modules
 * are the files of its directory and those under it. {@code xsl:message}, warnings and
 * errors go to standard error. The exit status is 0 on success, 1 on an error of the stylesheet, expression or input,
 * and 2 on a wrong command line.
 */
public final class Main {

    private static final String USAGE = """
            usage: Main [--param name=expression]... [--static name=expression]... [--template name] [--mode name] \
            stylesheet.xsl [input.xml]
                   Main --xpath expression [input.xml]
            The input is a file, - for standard input, or absent.""";

    private Main() { }

    /** Runs the command line {@code args} and exits with its status. */
    public static void main(String[] args) {
        PrintStream err = System.err;
        OutputStream out = new BufferedOutputStream(System.out);
        int status = run(args, System.in, out, err);
        try {
            out.flush();
        } catch (IOException e) {
            err.println(e.getMessage());
            status = 1;
        }
        System.exit(status);
    }

    /** Runs the command line {@code args}, reading {@code -} from {@code in}; returns the exit status. */
    public static int run(String[] args, InputStream in, OutputStream out, PrintStream err) {
        Map<String, String> params = new LinkedHashMap<>();
        Map<String, String> statics = new LinkedHashMap<>();
        String template = null;
        String mode = null;
        String xpath = null;
        List<String> rest = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (!a.startsWith("--")) {
                rest.add(a);
                continue;
            }
            if (i + 1 == args.length) return usage(err, a + " needs a value");
            String v = args[++i];
            switch (a) {
                case "--param", "--static" -> {
                    int eq = v.indexOf('=');
                    if (eq <= 0) return usage(err, a + " takes name=value");
                    (a.equals("--param") ? params : statics).put(v.substring(0, eq), v.substring(eq + 1));
                }
                case "--template" -> template = v;
                case "--mode" -> mode = v;
                case "--xpath" -> xpath = v;
                default -> { return usage(err, "unknown option " + a); }
            }
        }
        if (xpath != null ? rest.size() > 1 : rest.isEmpty() || rest.size() > 2) return usage(err, "wrong number of files");
        if (xpath != null && (!params.isEmpty() || !statics.isEmpty() || template != null || mode != null)) {
            return usage(err, "--xpath takes no other option");
        }
        Engine engine = new Engine(new Host(InstantSource.system(), ZoneId.systemDefault(), diagnostics(err)),
                Limits.defaults());
        try {
            if (xpath != null) {
                Program p = engine.compile(Source.xpath(xpath, Map.of(), Files.none(), Options.defaults()));
                List<String> values = p.run(input(rest.isEmpty() ? null : rest.getFirst(), in),
                        Want.strings(Integer.MAX_VALUE - 1), Bindings.none());
                PrintStream lines = new PrintStream(out, false, StandardCharsets.UTF_8);
                values.forEach(lines::println);
                lines.flush();
                return 0;
            }
            Path stylesheet = Path.of(rest.getFirst()).toAbsolutePath().normalize();
            Program p = engine.compile(Source.stylesheet(spelling(stylesheet), beside(stylesheet), Files.none(),
                    Options.defaults().staticParams(statics)));
            Bindings.Builder b = Bindings.builder();
            params.forEach(b::param);
            if (template != null) b.initialTemplate(template);
            if (mode != null) b.initialMode(mode);
            p.run(input(rest.size() == 2 ? rest.get(1) : null, in), Want.serialized(out, Long.MAX_VALUE), b.build());
            return 0;
        } catch (XmlError e) {
            err.println(e.getMessage());
            return 1;
        } catch (UnsupportedOperationException e) {
            err.println("not supported yet: " + e.getMessage());
            return 1;
        } catch (UncheckedIOException e) {
            err.println(e.getCause().getMessage());
            return 1;
        }
    }

    private static int usage(PrintStream err, String problem) {
        err.println(problem);
        err.println(USAGE);
        return 2;
    }

    /** The input named {@code name}: a file, standard input for {@code -}, or absent for none. */
    private static Input input(String name, InputStream in) {
        if (name == null) return Input.absent();
        byte[] bytes;
        try {
            bytes = name.equals("-") ? in.readAllBytes() : java.nio.file.Files.readAllBytes(Path.of(name));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return Input.of(() -> new ByteArrayInputStream(bytes), bytes.length, bytes.length);
    }

    /** Messages, warnings and refusals, each a line on {@code err}. */
    private static Diagnostics diagnostics(PrintStream err) {
        return new Diagnostics() {
            @Override public void message(Where where, String text, boolean terminate) { err.println(text); }

            @Override public void warning(Where where, QName code, String text) {
                err.println("warning " + code + " at " + where + ": " + text);
            }

            @Override public void refused(Where where, String kind) { err.println("refused " + kind + " at " + where); }
        };
    }

    /** A file's spelling: its absolute {@code file:} URI. */
    private static String spelling(Path file) { return file.toUri().toString(); }

    /**
     * The files of the directory of {@code principal} and those under it, read when the engine opens them; a directory
     * that cannot be read is passed over.
     */
    private static Files beside(Path principal) {
        Set<String> names = new HashSet<>();
        try {
            java.nio.file.Files.walkFileTree(principal.getParent(), new java.nio.file.SimpleFileVisitor<>() {
                @Override
                public java.nio.file.FileVisitResult visitFile(Path f, java.nio.file.attribute.BasicFileAttributes a) {
                    if (a.isRegularFile()) names.add(spelling(f));
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFileFailed(Path f, IOException e) {
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult postVisitDirectory(Path d, IOException e) {
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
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
}

package dev.rail8.xslt.oracle;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The stylesheets and expressions of the repository, as cases for the oracle. Of the files git tracks, it reads:
 * <ul>
 *   <li>every {@code .xsl} and {@code .xslt} file, a stylesheet;</li>
 *   <li>in YAML files, every XPath expression a flow or a test holds: the value of a key {@code xpath}, of a
 *       {@code setProp} step's {@code value}, and of the {@code when} of a router's ways, each where the mapping's
 *       {@code language} is absent or {@code xpath};</li>
 *   <li>in Java files, the text blocks that are a whole stylesheet, the string literals given whole to the
 *       {@code predicate}, {@code value} or {@code values} of an object named for XPath, and the string literals of an
 *       array named for conditions.</li>
 * </ul>
 * Each runs on the XML files of the nearest {@code fixtures} folder above it, or, when there is none, on the oracle's
 * own documents: the fuzzer's and a small invoice. Its own test files ({@link #OWN}) are left out.
 */
final class Corpus {

    private Corpus() { }

    /** The oracle's own test resources: cases of its tests, not of the repository. */
    static final String OWN = "xslt/oracle/src/test/";

    static final byte[] INVOICE = """
            <Invoice><Id>4711</Id><Currency>CZK</Currency><Lines><Line><Sku>A-1</Sku><Qty>2</Qty><Price>10.50</Price></Line>\
            <Line><Sku>B-2</Sku><Qty>1</Qty><Price>3</Price></Line></Lines></Invoice>"""
            .getBytes(StandardCharsets.UTF_8);

    private static final Pattern TEXT_BLOCK = Pattern.compile("\"\"\"[ \\t]*\\n(.*?)\"\"\"(\\s*\\.\\s*formatted)?", Pattern.DOTALL);
    private static final Pattern STYLESHEET = Pattern.compile("^(<\\?xml[^>]*\\?>\\s*)?<xsl:(stylesheet|transform)\\b");
    private static final Pattern CALL = Pattern.compile(
            "\\b\\w*[xX][pP]ath\\s*\\.\\s*(?:predicate|values?)\\(\\s*(\"(?:[^\"\\\\\\n]|\\\\.)*\")\\s*[,)]");
    private static final Pattern CONDITIONS = Pattern.compile("\\bString\\[\\]\\s+\\w*CONDITIONS\\w*\\s*=\\s*\\{(.*?)\\};", Pattern.DOTALL);
    private static final Pattern LITERAL = Pattern.compile("\"((?:[^\"\\\\\\n]|\\\\.)*)\"");

    /** The cases of the files git tracks under {@code root}; Java text blocks are written as files under {@code work}. */
    static List<Case> of(Path root, Path work) {
        return of(root, tracked(root), work);
    }

    /** The cases of {@code files}, paths relative to {@code root} with {@code /} between names. */
    static List<Case> of(Path root, List<String> files, Path work) {
        List<Case> cases = new ArrayList<>();
        for (String f : files) {
            if (f.startsWith(OWN)) continue;
            Path file = root.resolve(f);
            String lower = f.toLowerCase(java.util.Locale.ROOT);
            if (lower.endsWith(".xsl") || lower.endsWith(".xslt")) {
                for (Map.Entry<String, byte[]> in : inputs(root, files, f).entrySet()) {
                    cases.add(Case.xslt(f + " on " + in.getKey(), file, in.getValue()));
                }
            } else if (lower.endsWith(".yaml") || lower.endsWith(".yml")) {
                expressions(read(file), f, root, files, cases);
            } else if (lower.endsWith(".java")) {
                java(read(file), f, root, files, work, cases);
            }
        }
        return cases;
    }

    /** The expressions of a YAML file's documents; a file that is not YAML holds none. */
    private static void expressions(String text, String f, Path root, List<String> files, List<Case> cases) {
        Map<String, String> found = new LinkedHashMap<>();
        try {
            LoaderOptions options = new LoaderOptions();
            int doc = 0;
            for (Node n : new Yaml(options).composeAll(new StringReader(text))) {
                walk(n, doc++ == 0 ? "" : "---" + doc, found);
            }
        } catch (RuntimeException e) {
            return;
        }
        Map<String, byte[]> inputs = found.isEmpty() ? Map.of() : inputs(root, files, f);
        found.forEach((where, expression) -> inputs.forEach((name, bytes) ->
                cases.add(Case.xpath(f + "#" + where + " on " + name, expression, Map.of(), bytes))));
    }

    private static void walk(Node n, String path, Map<String, String> found) {
        switch (n) {
            case MappingNode m -> {
                Map<String, Node> keys = new LinkedHashMap<>();
                for (NodeTuple t : m.getValue()) {
                    if (t.getKeyNode() instanceof ScalarNode k) keys.put(k.getValue(), t.getValueNode());
                }
                String language = scalar(keys.get("language"));
                boolean xpath = language == null || language.equals("xpath");
                String type = scalar(keys.get("type"));
                if (xpath && scalar(keys.get("xpath")) != null) found.put(path + ".xpath", scalar(keys.get("xpath")));
                if (xpath && "setProp".equals(type) && scalar(keys.get("value")) != null) {
                    found.put(path + ".value", scalar(keys.get("value")));
                }
                if (xpath && "route".equals(type) && keys.get("routes") instanceof SequenceNode routes) {
                    for (int i = 0; i < routes.getValue().size(); i++) {
                        if (routes.getValue().get(i) instanceof MappingNode way) {
                            for (NodeTuple t : way.getValue()) {
                                if (t.getKeyNode() instanceof ScalarNode k && k.getValue().equals("when") && scalar(t.getValueNode()) != null) {
                                    found.put(path + ".routes[" + i + "].when", scalar(t.getValueNode()));
                                }
                            }
                        }
                    }
                }
                keys.forEach((k, v) -> walk(v, path + "." + k, found));
            }
            case SequenceNode s -> {
                for (int i = 0; i < s.getValue().size(); i++) walk(s.getValue().get(i), path + "[" + i + "]", found);
            }
            default -> { }
        }
    }

    private static String scalar(Node n) { return n instanceof ScalarNode s ? s.getValue() : null; }

    private static void java(String text, String f, Path root, List<String> files, Path work, List<Case> cases) {
        List<String> expressions = new ArrayList<>();
        Matcher call = CALL.matcher(text);
        while (call.find()) expressions.add(unquote(call.group(1)));
        Matcher conditions = CONDITIONS.matcher(text);
        while (conditions.find()) {
            Matcher l = LITERAL.matcher(conditions.group(1));
            while (l.find()) expressions.add(unescape(l.group(1)));
        }
        List<String> stylesheets = new ArrayList<>();
        Matcher block = TEXT_BLOCK.matcher(text);
        while (block.find()) {
            if (block.group(2) != null) continue;
            String body = unescape(block.group(1).stripIndent());
            if (STYLESHEET.matcher(body.strip()).find()) stylesheets.add(body);
        }
        if (expressions.isEmpty() && stylesheets.isEmpty()) return;
        Map<String, byte[]> inputs = inputs(root, files, f);
        for (int i = 0; i < expressions.size(); i++) {
            String expression = expressions.get(i);
            String where = f + "#" + (i + 1);
            inputs.forEach((name, bytes) -> cases.add(Case.xpath(where + " on " + name, expression, Map.of(), bytes)));
        }
        for (int i = 0; i < stylesheets.size(); i++) {
            Path file = work.resolve(f).resolveSibling(Path.of(f).getFileName() + "." + (i + 1) + ".xsl");
            try {
                Files.createDirectories(file.getParent());
                Files.writeString(file, stylesheets.get(i), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            String where = f + "#stylesheet" + (i + 1);
            inputs.forEach((name, bytes) -> cases.add(Case.xslt(where + " on " + name, file, bytes)));
        }
    }

    private static String unquote(String literal) { return unescape(literal.substring(1, literal.length() - 1)); }

    private static final Pattern UNICODE = Pattern.compile("(?<!\\\\)((?:\\\\\\\\)*)\\\\u+([0-9a-fA-F]{4})");

    /** The text of a Java string literal's body: its Unicode escapes, then its other escapes, read as javac reads them. */
    static String unescape(String body) {
        Matcher m = UNICODE.matcher(body);
        StringBuilder b = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(b, Matcher.quoteReplacement(m.group(1) + (char) Integer.parseInt(m.group(2), 16)));
        }
        return m.appendTail(b).toString().translateEscapes();
    }

    /**
     * The documents a case from {@code f} runs on, by name: the XML files of the nearest folder {@code fixtures} beside
     * the folders above it, or the oracle's own two.
     */
    static Map<String, byte[]> inputs(Path root, List<String> files, String f) {
        String dir = f.contains("/") ? f.substring(0, f.lastIndexOf('/')) : "";
        while (true) {
            String fixtures = (dir.isEmpty() ? "" : dir + "/") + "fixtures/";
            Map<String, byte[]> found = new LinkedHashMap<>();
            for (String g : files) {
                if (g.startsWith(fixtures) && g.toLowerCase(java.util.Locale.ROOT).endsWith(".xml")) {
                    try {
                        found.put(g, Files.readAllBytes(root.resolve(g)));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            }
            if (!found.isEmpty()) return found;
            if (dir.isEmpty()) break;
            dir = dir.contains("/") ? dir.substring(0, dir.lastIndexOf('/')) : "";
        }
        Map<String, byte[]> own = new LinkedHashMap<>();
        own.put("the fuzzer's document", Gen.DOCUMENT);
        own.put("an invoice", INVOICE);
        return own;
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The files git tracks under {@code root}, relative to it. */
    static List<String> tracked(Path root) {
        try {
            Process p = new ProcessBuilder("git", "-C", root.toString(), "ls-files", "-z").redirectErrorStream(false).start();
            byte[] out = p.getInputStream().readAllBytes();
            if (p.waitFor() != 0) throw new IllegalStateException("git ls-files failed in " + root);
            List<String> files = new ArrayList<>();
            for (String s : new String(out, StandardCharsets.UTF_8).split("\0")) if (!s.isEmpty()) files.add(s);
            return files;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}

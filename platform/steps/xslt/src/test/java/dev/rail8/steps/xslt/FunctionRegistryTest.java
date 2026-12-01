package dev.rail8.steps.xslt;

import net.sf.saxon.Version;
import net.sf.saxon.functions.MathFunctionSet;
import net.sf.saxon.functions.registry.BuiltInFunctionSet;
import net.sf.saxon.functions.registry.ExsltCommonFunctionSet;
import net.sf.saxon.functions.registry.UseWhen30FunctionSet;
import net.sf.saxon.functions.registry.VendorFunctionSetHE;
import net.sf.saxon.functions.registry.XPath20FunctionSet;
import net.sf.saxon.functions.registry.XPath30FunctionSet;
import net.sf.saxon.functions.registry.XPath31FunctionSet;
import net.sf.saxon.functions.registry.XSLT30FunctionSet;
import net.sf.saxon.ma.arrays.ArrayFunctionSet;
import net.sf.saxon.ma.map.MapFunctionSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every function of every function set of the pinned processor that the module's list does not name fails to compile,
 * as a call and as {@code name#arity}, in a stylesheet, in a static expression and in an expression. The lists were
 * written against Saxon-HE 12.4: on another version this test fails, and the version change needs an inventory check.
 */
class FunctionRegistryTest {

    static final String PINNED = "12.4";

    /** Every function set Saxon-HE 12.4 has, by its class. */
    static final List<BuiltInFunctionSet> SETS = List.of(XPath20FunctionSet.getInstance(), XPath30FunctionSet.getInstance(),
            XPath31FunctionSet.getInstance(), XSLT30FunctionSet.getInstance(), UseWhen30FunctionSet.getInstance(31),
            MathFunctionSet.getInstance(), MapFunctionSet.getInstance(31), ArrayFunctionSet.getInstance(31),
            VendorFunctionSetHE.getInstance(), ExsltCommonFunctionSet.getInstance());

    @Test
    void theProcessorIsThePinnedVersion() {
        assertEquals(PINNED, Version.getProductVersion(),
                "the lists of the xslt module were checked against Saxon-HE " + PINNED + ": another version needs an inventory check of its"
                        + " function libraries, of the attributes of the allowed elements that name a resource and of every place where an"
                        + " allowed operation reads, loads or interprets a value that selects something, before this test is changed");
    }

    @Test
    void theRegistryWalkedIsEveryFunctionSetOfTheProcessor() throws IOException, URISyntaxException, ClassNotFoundException {
        Path jar = Path.of(BuiltInFunctionSet.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        TreeSet<String> found = new TreeSet<>();
        try (JarFile classes = new JarFile(jar.toFile())) {
            for (Enumeration<JarEntry> entries = classes.entries(); entries.hasMoreElements(); ) {
                String name = entries.nextElement().getName();
                if (!name.endsWith(".class") || name.contains("$")) continue;
                Class<?> type = Class.forName(name.substring(0, name.length() - 6).replace('/', '.'), false, getClass().getClassLoader());
                if (BuiltInFunctionSet.class.isAssignableFrom(type) && !Modifier.isAbstract(type.getModifiers())) found.add(type.getName());
            }
        }
        TreeSet<String> walked = new TreeSet<>();
        SETS.forEach(set -> walked.add(set.getClass().getName()));
        assertEquals(walked, found, "a function set of the processor that this test does not walk");
    }

    /** A function of a set: its namespace, local name and arity. */
    record Named(String namespace, String local, int arity) {
        String display() { return (namespace.equals(FunctionsNotThereTest.FN) ? local : "Q{" + namespace + "}" + local) + "#" + arity; }

        String call() { return "Q{" + namespace + "}" + local + "(" + String.join(", ", Collections.nCopies(arity, "()")) + ")"; }

        String reference() { return "Q{" + namespace + "}" + local + "#" + arity; }
    }

    /** Every function of every set, each arity from the least to the most it takes, the most capped at four. */
    static List<Named> registry() throws ReflectiveOperationException {
        Field table = BuiltInFunctionSet.class.getDeclaredField("functionTable");
        table.setAccessible(true);
        TreeSet<String> seen = new TreeSet<>();
        List<Named> all = new ArrayList<>();
        for (BuiltInFunctionSet set : SETS) {
            @SuppressWarnings("unchecked")
            Map<String, BuiltInFunctionSet.Entry> entries = (Map<String, BuiltInFunctionSet.Entry>) table.get(set);
            for (BuiltInFunctionSet.Entry e : entries.values()) {
                for (int arity = e.minArity; arity <= Math.min(e.maxArity, 4); arity++) {
                    Named named = new Named(set.getNamespace().toString(), e.name.getLocalPart(), arity);
                    if (seen.add(named.reference())) all.add(named);
                }
            }
        }
        return all;
    }

    @TempDir Path tmp;

    @Test
    void everyFunctionOfTheRegistryOffTheListFailsToCompileInEveryPlace() throws Exception {
        List<String> wrong = new ArrayList<>();
        int refused = 0;
        try (Flow f = new Flow(tmp)) {
            for (Named n : registry()) {
                for (String named : new String[] {n.call(), "(" + n.reference() + ")"}) {
                    if (!Allowed.function(Allowed.Kind.STYLESHEET, n.namespace(), n.local(), n.arity())) {
                        refused++;
                        check(f, "stylesheet " + named, n, () -> f.buildError("x.xsl", FunctionsNotThereTest.stylesheet("3.0",
                                "<xsl:template match='/'><xsl:sequence select=\"exists(" + named + ")\"/></xsl:template>")), wrong);
                    }
                    if (!Allowed.function(Allowed.Kind.STATIC, n.namespace(), n.local(), n.arity())) {
                        refused++;
                        check(f, "static " + named, n, () -> f.buildError("x.xsl", FunctionsNotThereTest.stylesheet("3.0",
                                "<xsl:template match='/' use-when=\"exists(" + named + ")\"/>")), wrong);
                    }
                    if (!Allowed.function(Allowed.Kind.EXPRESSION, n.namespace(), n.local(), n.arity())) {
                        refused++;
                        check(f, "expression " + named, n, () -> {
                            try {
                                f.xpath.predicate("exists(" + named + ")", f.resources());
                            } catch (IllegalArgumentException x) {
                                return x.getMessage();
                            }
                            throw new AssertionError("built");
                        }, wrong);
                    }
                }
            }
        }
        assertTrue(refused > 100, "the registry holds functions off the list: " + refused);
        assertTrue(wrong.isEmpty(), wrong.size() + " cases, first: " + String.join("\n", wrong.subList(0, Math.min(10, wrong.size()))));
    }

    private static void check(Flow f, String what, Named n, java.util.function.Supplier<String> error, List<String> wrong) {
        String m;
        try {
            m = error.get();
        } catch (AssertionError built) {
            wrong.add(what + " -> " + built.getMessage());
            return;
        }
        if (!m.contains("uses the function " + n.display() + ", which is not available")) wrong.add(what + " -> not Rail8's error naming it: " + m);
    }
}

package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.tree.Tree;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.NodeItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.XdmError;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A mode: its template rules, in decision tables by node kind and name, and what it does for an item no rule matches.
 * The rules of each table are in the order they win: higher import precedence, then higher priority, then the one
 * declared later; the first that matches is chosen.
 */
final class Mode {

    /** What a mode does with an item no rule matches. */
    enum NoMatch { TEXT_ONLY_COPY, SHALLOW_COPY, DEEP_COPY, SHALLOW_SKIP, DEEP_SKIP, FAIL }

    final QName name;
    NoMatch onNoMatch = NoMatch.TEXT_ONLY_COPY;
    boolean failOnMultiple;
    /** Whether every element and attribute it is applied to must be typed ({@code typed="yes"}, strict or lax). */
    boolean typed;
    final List<Rule> rules = new ArrayList<>();
    /** Whether an xsl:mode declares it. */
    boolean declared;
    /** The visibility its xsl:mode declarations give it, or null. */
    String visibility;
    /** The highest import precedence of its rules: those a using package adds in an override rank above it. */
    int top;

    /** The largest frame a pattern of this mode needs for its predicates. */
    int patternFrame;
    /** Whether a template of this mode reads the context size. */
    boolean usesLast;

    private Rule[] elements = new Rule[0];
    private Rule[] attributes = new Rule[0];
    private final Rule[][] byKind = new Rule[7][];
    private Rule[] items = new Rule[0];
    private final Map<Integer, Rule[]> elementNames = new HashMap<>();
    private final Map<Integer, Rule[]> attributeNames = new HashMap<>();
    private final Map<QName, Rule[]> elementQNames = new HashMap<>();
    private final Map<QName, Rule[]> attributeQNames = new HashMap<>();
    /** The local parts of the keys of {@link #elementQNames} and {@link #attributeQNames}. */
    private final Set<String> elementLocals = new HashSet<>();
    private final Set<String> attributeLocals = new HashSet<>();

    Mode(QName name) { this.name = name; }

    /** Sorts the rules into the decision tables; called once every rule is added. */
    void seal() {
        Comparator<Rule> wins = Comparator.comparingInt((Rule r) -> r.precedence).reversed()
                .thenComparing(Comparator.comparingDouble((Rule r) -> r.priority).reversed())
                .thenComparing(Comparator.comparingInt((Rule r) -> r.order).reversed());
        List<Rule> sorted = new ArrayList<>(rules);
        sorted.sort(wins);
        for (int i = 0; i < sorted.size(); i++) sorted.get(i).rank = i;
        Map<Integer, List<Rule>> en = new HashMap<>();
        Map<Integer, List<Rule>> an = new HashMap<>();
        Map<QName, List<Rule>> eq = new HashMap<>();
        Map<QName, List<Rule>> aq = new HashMap<>();
        List<Rule> anyElement = new ArrayList<>();
        List<Rule> anyAttribute = new ArrayList<>();
        List<List<Rule>> kinds = new ArrayList<>();
        for (int k = 0; k < 7; k++) kinds.add(new ArrayList<>());
        List<Rule> nonNodes = new ArrayList<>();
        for (Rule r : sorted) {
            int kind = r.pattern.kind();
            int code = r.pattern.nameCode();
            if (!r.pattern.nodesOnly()) {
                nonNodes.add(r);
                for (List<Rule> l : kinds) l.add(r);
                anyElement.add(r);
                anyAttribute.add(r);
                continue;
            }
            if (kind == NodeItem.ELEMENT && code >= 0) {
                en.computeIfAbsent(code, x -> new ArrayList<>()).add(r);
                eq.computeIfAbsent(r.name(), x -> new ArrayList<>()).add(r);
            } else if (kind == NodeItem.ATTRIBUTE && code >= 0) {
                an.computeIfAbsent(code, x -> new ArrayList<>()).add(r);
                aq.computeIfAbsent(r.name(), x -> new ArrayList<>()).add(r);
            } else if (kind == NodeItem.ELEMENT) {
                anyElement.add(r);
            } else if (kind == NodeItem.ATTRIBUTE) {
                anyAttribute.add(r);
            } else if (kind >= 0) {
                kinds.get(kind).add(r);
            } else {
                anyElement.add(r);
                anyAttribute.add(r);
                for (List<Rule> l : kinds) l.add(r);
            }
        }
        elements = anyElement.toArray(new Rule[0]);
        attributes = anyAttribute.toArray(new Rule[0]);
        for (int k = 0; k < 7; k++) byKind[k] = kinds.get(k).toArray(new Rule[0]);
        items = nonNodes.toArray(new Rule[0]);
        en.forEach((k, v) -> elementNames.put(k, v.toArray(new Rule[0])));
        an.forEach((k, v) -> attributeNames.put(k, v.toArray(new Rule[0])));
        eq.forEach((k, v) -> elementQNames.put(k, v.toArray(new Rule[0])));
        aq.forEach((k, v) -> attributeQNames.put(k, v.toArray(new Rule[0])));
        for (QName q : elementQNames.keySet()) elementLocals.add(q.local());
        for (QName q : attributeQNames.keySet()) attributeLocals.add(q.local());
        for (Rule r : rules) {
            patternFrame = Math.max(patternFrame, r.frameSize);
            if (r.template.usesLast) usesLast = true;
        }
    }

    /**
     * The rule that wins for {@code item}, or null for none; {@code below} limits the search to rules that rank after it
     * (for {@code xsl:next-match}), {@code minPrecedence}/{@code maxPrecedence} to a range of import precedence (for
     * {@code xsl:apply-imports}). {@code pc} is a context for the patterns' predicates.
     */
    Rule find(Ctx pc, Item item, int below, int minPrecedence, int maxPrecedence) {
        Rule[] specific = null;
        Rule[] general;
        if (item instanceof NodeItem n) {
            int kind = n.kind();
            switch (kind) {
                case NodeItem.ELEMENT -> {
                    specific = named(n, elementNames, elementQNames, elementLocals, false);
                    general = elements;
                }
                case NodeItem.ATTRIBUTE -> {
                    specific = named(n, attributeNames, attributeQNames, attributeLocals, true);
                    general = attributes;
                }
                default -> general = byKind[kind];
            }
        } else {
            general = items;
        }
        Rule best = first(pc, specific, item, below, minPrecedence, maxPrecedence, Integer.MAX_VALUE);
        Rule other = first(pc, general, item, below, minPrecedence, maxPrecedence, best == null ? Integer.MAX_VALUE : best.rank);
        if (other != null && (best == null || other.rank < best.rank)) best = other;
        if (best != null && failOnMultiple) conflict(pc, best, specific, general, item);
        return best;
    }

    private static Rule[] named(NodeItem n, Map<Integer, Rule[]> byCode, Map<QName, Rule[]> byName, Set<String> locals,
                                boolean attribute) {
        if (byCode.isEmpty()) return null;
        Tree t = n.tree();
        int h = n.handle();
        int word = attribute ? t.attrName[h & 0x3FFFFFFF] : t.name[h];
        int code = word & 0xFFFFFF;
        if (code < t.at.names()) return byCode.get(code);
        String local = t.local(word);
        return locals.contains(local) ? byName.get(QName.of(t.uri(word), local)) : null;
    }

    private static Rule first(Ctx pc, Rule[] rules, Item item, int below, int minPrecedence, int maxPrecedence, int stop) {
        if (rules == null) return null;
        for (Rule r : rules) {
            if (r.rank >= stop) return null;
            if (r.rank <= below) continue;
            if (r.precedence < minPrecedence || r.precedence > maxPrecedence) continue;
            if (matches(pc, r, item)) return r;
        }
        return null;
    }

    /**
     * Whether the rule's pattern matches {@code item}, which is the current item of its predicates. An error while
     * testing the pattern makes the item not match; only a variable that depends on itself is still reported.
     */
    private static boolean matches(Ctx pc, Rule r, Item item) {
        pc.current = item;
        try {
            return r.pattern.matches(pc, item);
        } catch (XdmError e) {
            if (e.code().local().equals("XTDE0640")) throw e;
            return false;
        }
    }

    /** XTDE0540 when another rule of the same precedence and priority as {@code best} matches too. */
    private static void conflict(Ctx pc, Rule best, Rule[] specific, Rule[] general, Item item) {
        for (Rule[] list : new Rule[][] {specific, general}) {
            if (list == null) continue;
            for (Rule r : list) {
                if (r == best || r.precedence != best.precedence || r.priority != best.priority) continue;
                if (r.template == best.template) continue;
                if (matches(pc, r, item)) {
                    throw XdmError.at("XTDE0540", "two template rules of the same precedence and priority match an item", best.template.at);
                }
            }
        }
    }

    /** A copy of the mode's rules list, for a mode of a package that overrides them. */
    List<Rule> rules() { return rules; }

    /** Every rule, for diagnostics. */
    @Override public String toString() { return "mode " + (name == null ? "#unnamed" : name.lexical()) + " " + Arrays.toString(rules.toArray()); }

    /** Whether {@code item} is a node of a kind the text-only-copy rules copy. */
    static boolean textual(Item item) {
        return item instanceof AtomicValue || item instanceof NodeItem n && (n.kind() == NodeItem.TEXT || n.kind() == NodeItem.ATTRIBUTE);
    }
}

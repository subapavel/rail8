package dev.rail8.xslt.xsl;

import dev.rail8.xslt.xdm.QName;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The {@code xsl:expose} declarations of a package, or the {@code xsl:accept} elements of one {@code xsl:use-package}:
 * which components each names and the visibility it gives them. A name matches a component explicitly (an EQName, or
 * a function's name and arity), by a partial wildcard ({@code p:*}, {@code *:local}, {@code Q{uri}*}) or by {@code *};
 * of the elements that match one way, the last in document order counts.
 */
final class Exposure {

    /** How well a name token matches a component: by its name, by a partial wildcard, or by {@code *}. */
    static final int EXPLICIT = 0;
    static final int PARTIAL = 1;
    static final int ANY = 2;

    /** The arity of a token that matches no component. */
    static final int NONE = -2;

    /**
     * One name token: a null part is a wildcard; {@code arity} is -1 unless the token is a function's name and arity,
     * and {@link #NONE} for a token that can match no component (a function's name without an arity, or an arity on
     * a name that is not a function's).
     */
    record Token(String uri, String local, int arity, String text) {
        int kind() { return uri != null && local != null ? EXPLICIT : uri == null && local == null ? ANY : PARTIAL; }

        boolean matches(QName name, int componentArity) {
            return (uri == null || uri.equals(name.uri())) && (local == null || local.equals(name.local()))
                    && (arity == -1 || arity == componentArity);
        }
    }

    /** One element: the component kind it is for, or null for all kinds; its tokens; the visibility it gives. */
    record Rule(XElem e, String kind, List<Token> tokens, String visibility) { }

    /** A rule matching a component, and how. */
    record Match(Rule rule, Token token) {
        String visibility() { return rule.visibility; }
    }

    private static final Set<String> KINDS = Set.of("template", "function", "attribute-set", "variable", "mode", "*");

    final List<Rule> rules = new ArrayList<>();

    /**
     * Reads one {@code xsl:expose} or {@code xsl:accept}: {@code visibilities} are the values its visibility may take,
     * {@code anyKind} the error when {@code component="*"} lists a name that is no wildcard.
     */
    void add(XElem e, Set<String> visibilities, String anyKind) {
        String kind = attr(e, "component");
        String names = e.attr("names");
        String vis = attr(e, "visibility");
        if (names == null) throw Build.error(e, "XTSE0010", "xsl:" + e.name.local() + " needs a names attribute");
        if (!KINDS.contains(kind)) throw Build.error(e, "XTSE0020", "component cannot be \"" + kind + "\"");
        if (!visibilities.contains(vis)) throw Build.error(e, "XTSE0020", "visibility cannot be \"" + vis + "\"");
        List<Token> tokens = new ArrayList<>();
        for (String t : names.trim().split("\\s+")) {
            if (t.isEmpty()) continue;
            Token k = token(e, t, kind);
            if (kind.equals("*") && k.kind() == EXPLICIT) throw Build.error(e, anyKind, "component=\"*\" lists the name " + t);
            tokens.add(k);
        }
        rules.add(new Rule(e, kind.equals("*") ? null : kind, tokens, vis));
    }

    private static String attr(XElem e, String name) {
        String v = e.attr(name);
        if (v == null) throw Build.error(e, "XTSE0010", "xsl:" + e.name.local() + " needs a " + name + " attribute");
        return v.trim();
    }

    private static Token token(XElem e, String t, String kind) {
        if (t.equals("*")) return new Token(null, null, -1, t);
        if (t.startsWith("*:")) {
            String local = t.substring(2);
            if (!Build.isNCName(local)) throw Build.error(e, "XTSE0020", "\"" + t + "\" is not a name test");
            return new Token(null, local, -1, t);
        }
        if (t.startsWith("Q{") && t.endsWith("}*") && t.indexOf('}') == t.length() - 2) {
            return new Token(t.substring(2, t.length() - 2).trim(), null, -1, t);
        }
        if (t.endsWith(":*")) {
            String p = t.substring(0, t.length() - 2);
            String uri = e.namespaces().get(p);
            if (!Build.isNCName(p) || uri == null) throw Build.error(e, "XTSE0020", "the prefix of \"" + t + "\" is not declared");
            return new Token(uri, null, -1, t);
        }
        int arity = -1;
        String name = t;
        int hash = t.lastIndexOf('#');
        if (hash > 0 && hash > t.lastIndexOf('}')) {
            String digits = t.substring(hash + 1);
            if (digits.isEmpty() || !digits.chars().allMatch(c -> c >= '0' && c <= '9')) {
                throw Build.error(e, "XTSE0020", "\"" + t + "\" is not a name test");
            }
            arity = kind.equals("function") ? Integer.parseInt(digits) : NONE;
            name = t.substring(0, hash);
        }
        QName q;
        if (name.startsWith("Q{")) {
            int close = name.indexOf('}');
            if (close < 0 || !Build.isNCName(name.substring(close + 1))) throw Build.error(e, "XTSE0020", "\"" + t + "\" is not a name test");
            q = QName.of(name.substring(2, close).trim(), name.substring(close + 1));
        } else {
            int colon = name.indexOf(':');
            String local = colon < 0 ? name : name.substring(colon + 1);
            if (!Build.isNCName(local) || colon >= 0 && !Build.isNCName(name.substring(0, colon))) {
                throw Build.error(e, "XTSE0020", "\"" + t + "\" is not a name test");
            }
            String uri = colon < 0 ? "" : e.namespaces().get(name.substring(0, colon));
            if (uri == null) throw Build.error(e, "XTSE0020", "the prefix of \"" + t + "\" is not declared");
            q = QName.of(uri, local);
        }
        return new Token(q.uri(), q.local(), kind.equals("function") && arity == -1 ? NONE : arity, t);
    }

    /**
     * The last rule matching component {@code kind} {@code name}#{@code arity} by a token of strength {@code how}, or null;
     * {@code ok} filters the rules (an {@code xsl:accept} whose visibility does not fit a wildcard match is skipped).
     */
    Match match(String kind, QName name, int arity, int how, java.util.function.Predicate<Match> ok) {
        Match best = null;
        for (Rule r : rules) {
            if (r.kind != null && !r.kind.equals(kind)) continue;
            for (Token t : r.tokens) {
                if (t.kind() != how || !t.matches(name, arity)) continue;
                Match m = new Match(r, t);
                if (ok.test(m)) best = m;
            }
        }
        return best;
    }
}

package dev.rail8.xslt.regex;

import java.util.ArrayList;
import java.util.List;

/**
 * The literal patterns of a program compiled, in their order, into a {@link Regexes} of their own under the same
 * limits: what each got at preparation, and what a {@code matches} call on each is charged.
 */
public final class LiteralMirror {

    private final List<Regex> patterns = new ArrayList<>();

    /** {@code patterns} compiled in this order under {@code limits}, as a program's literal patterns are. */
    public LiteralMirror(RegexLimits limits, List<String> patterns) throws RegexError {
        Regexes regexes = new Regexes(limits);
        for (String p : patterns) this.patterns.add(regexes.literal(p, "", Dialect.XPATH, Probe.FREE));
    }

    /** The bytes of pattern {@code i}'s automata. */
    public long automataBytes(int i) {
        Regex.Automata a = patterns.get(i).automata;
        return a == null ? 0 : a.bytes();
    }

    /** Whether pattern {@code i} got the automata that every call on it can take. */
    public boolean hasAutomata(int i) { return Rule.canHaveAutomata(patterns.get(i)); }

    /** The fuel a {@code matches} of {@code subject} on pattern {@code i} is charged, on a fresh run. */
    public long matchesFuel(int i, String subject) {
        Regex r = patterns.get(i);
        Probe.Counting meter = new Probe.Counting();
        RegexRun run = new RegexRun(r.limits, meter);
        r.matches(subject, run);
        return meter.fuel;
    }

    /**
     * Whether the {@code matches} of {@code subject} on pattern {@code i} was answered by the linear matcher, and
     * charged each call as the rule says, its count included.
     */
    public boolean linearMatcherCharged(int i, String subject) {
        Regex r = patterns.get(i);
        Probe.Counting meter = new Probe.Counting();
        RegexRun run = new RegexRun(r.limits, meter);
        Rule.calls(r, new Rule.Subject(subject, 0), run, meter, true);
        return run.pikeMatches > 0 && run.pikeCharged > 0;
    }
}

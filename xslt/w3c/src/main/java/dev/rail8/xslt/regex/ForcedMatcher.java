package dev.rail8.xslt.regex;

/** The W3C runner's way to the regex package's switch that forces one matcher on every run made after it is set. */
public final class ForcedMatcher {

    private ForcedMatcher() { }

    /** Forces {@code matcher} on every new run: {@code vm}, {@code linear}, {@code dfa}, or {@code auto} for none. */
    public static void force(String matcher) {
        RegexRun.forceEvery = switch (matcher) {
            case "auto" -> RegexRun.AUTO;
            case "vm" -> RegexRun.FORCE_VM;
            case "linear" -> RegexRun.FORCE_LINEAR;
            case "dfa" -> RegexRun.FORCE_DFA;
            default -> throw new IllegalArgumentException("no such matcher: " + matcher);
        };
    }
}

package dev.rail8.xslt.regex;

/**
 * Every bound of the package; all are finite.
 *
 * @param patternBytes the pattern's text as UTF-8
 * @param nesting the depth of groups and of class subtractions
 * @param programBytes one pattern's VM program with its character sets
 * @param dfaStates the states of one automaton
 * @param dfaBuildWork the item visits while one automaton is built
 * @param backtrackSteps the frames the VM may pop in one {@code matches} and one {@code Scan.next()}
 * @param stackBytes the VM's backtrack stack, per run
 * @param cacheEntries the computed patterns kept per program
 * @param cacheBytes their bytes, automata included
 * @param literalDfaBytes the automata tables of a program's literal patterns together
 */
public record RegexLimits(
        long patternBytes,
        int nesting,
        long programBytes,
        int dfaStates,
        long dfaBuildWork,
        long backtrackSteps,
        long stackBytes,
        int cacheEntries,
        long cacheBytes,
        long literalDfaBytes) {

    private static final RegexLimits DEFAULTS = new RegexLimits(65_536, 256, 4_194_304, 1_024, 1_048_576, 10_000_000,
            8_388_608, 1_024, 16_777_216, 16_777_216);

    /** Each bound is positive. */
    public RegexLimits {
        if (patternBytes <= 0 || nesting <= 0 || programBytes <= 0 || dfaStates <= 0 || dfaBuildWork <= 0
                || backtrackSteps <= 0 || stackBytes <= 0 || cacheEntries <= 0 || cacheBytes <= 0 || literalDfaBytes <= 0) {
            throw new IllegalArgumentException("every regex limit must be positive");
        }
    }

    /** The defaults: 64 KiB of pattern, nesting 256, 4 MiB of program, 1 024 states, 2^20 build visits, 10^7 steps,
     *  8 MiB of stack, 1 024 cached patterns in 16 MiB, 16 MiB of literal automata. */
    public static RegexLimits defaults() { return DEFAULTS; }

}

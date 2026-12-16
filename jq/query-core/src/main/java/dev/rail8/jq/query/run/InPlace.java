package dev.rail8.jq.query.run;

/**
 * A mix-in on an {@link Fn0}, {@link Fn1} or {@link Fn2} form, as {@link PathStep} is on a form that navigates: the
 * operation may write one of its operands in place, the one {@link #target} names. A form whose target is an argument
 * reads nothing of its input: its operands are its arguments. The analysis that licenses a write reads the target when
 * the program is compiled, never while it runs.
 */
public interface InPlace {
  /** The bit that says the static licence holds at a site: a container carrying the site's owner may be written. */
  int SOLE = 1;

  /** A bit kept for the detach of a held state; no site sets it. */
  int DETACH = 2;

  /** The operand written: -1 the input, and i >= 0 argument i. */
  default int target() {
    return -1;
  }
}

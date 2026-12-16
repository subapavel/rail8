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

  /**
   * The value form's result for the input {@code in} and the arguments {@code a} and {@code b} (null past the form's
   * arity), at a site whose loop run owns {@code o}, never null. Without {@link #SOLE} in {@code how}, the only thing it
   * may write is a built string that carries {@code o}, by appending past that string's own end. With {@link #SOLE}, a
   * container carrying {@code o} may be written in place, and anything else is copied once and the copy carries
   * {@code o}. Every error, tick and charge comes before the first write, and a length is written last, so a call that
   * ends abruptly leaves every value as it was.
   */
  Object inPlace(RunState s, Owner o, int how, Object in, Object a, Object b);
}

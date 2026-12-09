package dev.rail8.jq;

import static dev.rail8.jq.RunBudgets.NONE;
import static dev.rail8.jq.RunBudgets.assertBudget;
import static dev.rail8.jq.RunBudgets.assertCancelled;
import static dev.rail8.jq.RunBudgets.deadline;
import static dev.rail8.jq.RunBudgets.steps;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.JqTermination.Budget;
import dev.rail8.jq.RunBudgets.Results;
import dev.rail8.jq.value.JqNull;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * The ticks of {@code jn} and {@code yn}: each ticks once per 1 024 steps of a loop that grows with the order, so the
 * deadline and an interrupt reach a call of a large order. The tick counts are differences between two filters that
 * differ only in the order, each found as the fewest steps its run completes with. Every other math builtin ticks
 * nothing.
 */
class BesselTicksTest {
  /**
   * Four ticks before the call: a run completes with at least one step, so with nothing before it a call's first tick
   * would not show.
   */
  private static final String BEFORE = "[range(4)] | ";

  /** An order whose loops run for longer than any test does, on an argument below it: jn's backward recurrence. */
  private static final String LARGE_JN = "jn(2000000000; 1e9)";

  /** yn's forward recurrence for an order this large runs until its value overflows, past 500 000 000 steps. */
  private static final String LARGE_YN = "yn(2000000000; 1e9)";

  @Test
  void jnTicksOncePer1024StepsOfItsForwardRecurrence() {
    // On 2000, an order of n runs the forward recurrence n - 1 times.
    long none = fewestSteps(BEFORE + "jn(2; 2000)");
    assertThat(fewestSteps(BEFORE + "jn(1024; 2000)")).as("1 023 steps").isEqualTo(none);
    assertThat(fewestSteps(BEFORE + "jn(1025; 2000)")).as("1 024 steps").isEqualTo(none + 1);
    assertThat(fewestSteps(BEFORE + "jn(2049; 3000)")).as("2 048 steps").isEqualTo(none + 2);
  }

  @Test
  void jnTicksOncePer1024StepsOfItsContinuedFractionAndItsSum() {
    // An order above the argument runs the backward recurrence: the continued fraction, its sum and the downward loop
    // over the orders below. Both filters run the same downward loop; on 1 the fraction takes 1 term and its sum 2
    // steps, on 9999999 the fraction takes 1 455 terms and its sum 1 456 steps, one tick each.
    long shortFraction = fewestSteps(BEFORE + "jn(10000000; 1)");
    assertThat(fewestSteps(BEFORE + "jn(10000000; 9999999)")).as("1 455 and 1 456 steps").isEqualTo(shortFraction + 2);
  }

  @Test
  void ynTicksOncePer1024StepsOfItsRecurrence() {
    long none = fewestSteps(BEFORE + "yn(2; 2000)");
    assertThat(fewestSteps(BEFORE + "yn(1024; 2000)")).as("1 023 steps").isEqualTo(none);
    assertThat(fewestSteps(BEFORE + "yn(1025; 2000)")).as("1 024 steps").isEqualTo(none + 1);
  }

  @Test
  void theOtherBesselFunctionsTickNothing() {
    long none = fewestSteps(BEFORE + "2000");
    assertThat(fewestSteps(BEFORE + "2000 | j0")).as("j0").isEqualTo(none);
    assertThat(fewestSteps(BEFORE + "2000 | y1")).as("y1").isEqualTo(none);
    assertThat(fewestSteps(BEFORE + "2000 | tgamma")).as("tgamma").isEqualTo(none);
  }

  @Test
  void aLargeOrderEndsAtTheDeadline() {
    JqEngine engine = deadline(Duration.ofNanos(1));
    for (String filter : new String[] {LARGE_JN, LARGE_YN}) {
      assertBudget(
          () -> engine.compile(filter).run(JqNull.NULL, NONE, new Results(), engine.newWorkspace()), Budget.DEADLINE, filter + " with a 1 ns deadline");
    }
  }

  @Test
  void anInterruptCancelsALargeOrder() {
    JqEngine engine = JqEngine.builder().build();
    for (String filter : new String[] {LARGE_JN, LARGE_YN}) {
      JqFilter compiled = engine.compile(filter);
      Workspace workspace = engine.newWorkspace();
      try {
        // Nothing else in the run ticks enough to refuel, so the order's loop is the first to see the interrupt.
        Thread.currentThread().interrupt();
        assertCancelled(() -> compiled.run(JqNull.NULL, NONE, new Results(), workspace), filter + " on an interrupted thread");
      } finally {
        Thread.interrupted();
      }
    }
  }

  /** The fewest steps {@code filter} on null completes with. */
  private static long fewestSteps(String filter) {
    long low = 0;
    long high = 1;
    while (!completes(filter, high)) {
      low = high;
      high *= 2;
    }
    while (high - low > 1) {
      long mid = (low + high) >>> 1;
      if (completes(filter, mid)) {
        high = mid;
      } else {
        low = mid;
      }
    }
    return high;
  }

  /** Whether {@code filter} on null completes with {@code limit} steps. */
  private static boolean completes(String filter, long limit) {
    JqEngine engine = steps(limit);
    try {
      return engine.compile(filter).run(JqNull.NULL, NONE, new Results(), engine.newWorkspace());
    } catch (JqTermination t) {
      assertThat(t.budget()).as("the budget %s ends with", filter).isEqualTo(Budget.STEPS);
      return false;
    }
  }
}

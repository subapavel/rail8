package dev.rail8.jq;

import static dev.rail8.jq.RunBudgets.NONE;
import static dev.rail8.jq.RunBudgets.assertBudget;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.JqTermination.Budget;
import dev.rail8.jq.RunBudgets.Results;
import dev.rail8.jq.value.JqNull;
import java.util.function.LongFunction;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * An update that deletes from the levels it built itself charges exactly what it charged when its delete list was
 * always sorted: each filter on null finishes within its bytes built and its steps, and ends with that budget one
 * lower. The numbers were measured on the engine before the sort was skipped for a list in order. The filters delete
 * every even number from {@code [range(1000) | [., .+1]]} or {@code [range(1000) | {a: ., b: (.+1)}]}, through every
 * element (D2, D6) or through {@code .[0][0]} and each second element (D5).
 */
class OwnedDeleteChargesTest {
  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = ';',
      value = {
        "D2; [range(1000)|[.,.+1]] | .[][] |= if .%2==0 then empty else . end; 320320; 18052",
        "D5; [range(1000)|[.,.+1]] | (.[0][0], .[][1]) |= if .%2==0 then empty else . end; 224528; 13788",
        "D6; [range(1000)|{a:.,b:(.+1)}] | .[][] |= if .%2==0 then empty else . end; 336320; 18552"
      })
  void anOwnedDeleteChargesWhatTheSortedDeleteCharged(String name, String filter, long built, long steps) {
    finishesAtAndEndsBelow(name + " bytes built", filter, built, RunBudgets::bytesBuilt, Budget.BYTES_BUILT);
    finishesAtAndEndsBelow(name + " steps", filter, steps, RunBudgets::steps, Budget.STEPS);
  }

  private static void finishesAtAndEndsBelow(String what, String filter, long at, LongFunction<JqEngine> engine, Budget budget) {
    JqEngine enough = engine.apply(at);
    Results results = new Results();
    assertThat(enough.compile(filter).run(JqNull.NULL, NONE, results, enough.newWorkspace())).as("%s: the run at %d", what, at).isTrue();
    assertThat(results.values).as("%s: its results", what).hasSize(1);

    JqEngine under = engine.apply(at - 1);
    assertBudget(() -> under.compile(filter).run(JqNull.NULL, NONE, new Results(), under.newWorkspace()), budget, what + " at " + (at - 1));
  }
}

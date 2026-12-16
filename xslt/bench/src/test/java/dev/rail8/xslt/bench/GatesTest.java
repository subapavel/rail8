package dev.rail8.xslt.bench;

import dev.rail8.xslt.bench.Gates.Bench;
import dev.rail8.xslt.bench.Gates.Gate;
import dev.rail8.xslt.bench.Gates.Interval;
import dev.rail8.xslt.bench.Gates.Kind;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/** The arithmetic of {@link Gates} on fixed samples: the median, its interval, and each kind of verdict. */
class GatesTest {

    private static final Bench ENGINE = new Bench("tree", "P1", false);
    private static final Bench OTHER = new Bench("jdkSaxNoop", "P1", false);

    @Test
    void the_rank_of_the_interval_is_the_largest_whose_coverage_reaches_95_percent() {
        assertThat(Interval.below(9, 1)).isCloseTo(10.0 / 512, within(1e-15));
        assertThat(Interval.below(12, 2)).isCloseTo(79.0 / 4096, within(1e-15));
        assertThat(Interval.rank(6)).isEqualTo(1);
        assertThat(Interval.rank(8)).isEqualTo(1);
        assertThat(Interval.rank(9)).isEqualTo(2);
        assertThat(Interval.rank(11)).isEqualTo(2);
        assertThat(Interval.rank(12)).isEqualTo(3);
        assertThatThrownBy(() -> Interval.rank(5)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void the_forks_are_the_fewest_whose_interval_leaves_out_the_lowest_and_the_highest_sample() {
        assertThat(Interval.rank(Gates.FORKS)).isEqualTo(2);
        for (int n = 6; n < Gates.FORKS; n++) assertThat(Interval.rank(n)).as("%d forks", n).isEqualTo(1);
    }

    @Test
    void nine_samples_give_their_middle_and_the_second_from_each_end() {
        Interval i = Interval.of(new double[] {30, 10, 90, 50, 20, 80, 40, 70, 60});
        assertThat(i).isEqualTo(new Interval(50, 20, 80));
    }

    @Test
    void an_even_number_of_samples_gives_the_mean_of_the_middle_two() {
        Interval i = Interval.of(new double[] {6, 1, 5, 2, 4, 3});
        assertThat(i).isEqualTo(new Interval(3.5, 1, 6));
    }

    @Test
    void the_samples_given_are_left_in_their_order() {
        double[] s = {3, 1, 2, 9, 8, 7, 6, 5, 4};
        Interval.of(s);
        assertThat(s).containsExactly(3, 1, 2, 9, 8, 7, 6, 5, 4);
    }

    @Test
    void a_throughput_gate_holds_when_the_engines_lower_bound_reaches_the_other_median_times_its_factor() {
        Gate g = new Gate("G2", Kind.THROUGHPUT, ENGINE, OTHER, 1.5, false);
        Interval other = new Interval(2000, 1900, 2100);
        assertThat(Gates.judge(g, new Interval(3200, 3000, 3300), other).holds()).isTrue();
        assertThat(Gates.judge(g, new Interval(3200, 2999, 3300), other).holds()).isFalse();
        // one fork slowed to a tenth moves neither bound of nine
        double[] engine = {3100, 3150, 3200, 3250, 3300, 3350, 3400, 3450, 320};
        Gates.Verdict v = Gates.judge(g, Interval.of(engine), other);
        assertThat(v.holds()).isTrue();
        assertThat(v.line()).isEqualTo("| G2 | jdkSaxNoop P1 | 2000 (1900..2100) | 3250 (3100..3400) | 3000 | 1.63x | holds |");
    }

    @Test
    void a_goal_not_met_says_so() {
        Gate g = new Gate("goal", Kind.THROUGHPUT, ENGINE, OTHER, 2, true);
        Gates.Verdict v = Gates.judge(g, new Interval(3900, 3700, 4000), new Interval(2000, 1900, 2100));
        assertThat(v.holds()).isFalse();
        assertThat(v.line()).endsWith("| 4000 | 1.95x | **not met** |");
    }

    @Test
    void an_inside_gate_holds_when_the_engines_median_lies_in_the_other_interval() {
        Gate g = new Gate("G4", Kind.INSIDE, ENGINE, OTHER, 0, false);
        Interval other = new Interval(3600, 3500, 3700);
        assertThat(Gates.judge(g, new Interval(3500, 1, 1), other).holds()).isTrue();
        assertThat(Gates.judge(g, new Interval(3700, 1, 1), other).holds()).isTrue();
        assertThat(Gates.judge(g, new Interval(3499, 1, 1), other).holds()).isFalse();
        assertThat(Gates.judge(g, new Interval(3701, 1, 1), other).holds()).isFalse();
    }

    @Test
    void an_allocation_gate_holds_when_the_engines_upper_bound_is_at_most_its_bytes() {
        Gate g = new Gate("G3", Kind.ALLOCATION, new Bench("tree", "P1", true), null, 250_042, false);
        assertThat(Gates.judge(g, new Interval(213_000, 212_000, 250_042), null).holds()).isTrue();
        Gates.Verdict v = Gates.judge(g, new Interval(213_000, 212_000, 250_043), null);
        assertThat(v.holds()).isFalse();
        assertThat(v.line()).isEqualTo("| G3 | | | 213000 (212000..250043) | <= 250042 | | **fails** |");
    }
}

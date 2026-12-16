package dev.rail8.jq.oracle.gen;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.oracle.diff.CaseFormat;
import dev.rail8.jq.oracle.diff.DiffCorpus;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The committed {@code diff/gen/ownership-v1.cases|.rec}: written by {@code scripts/oracle-record.sh --generate
 * ownership-v1 0 1200} and frozen, so the Generator must still produce every byte of it. The bounds of its freeze that
 * need the recordings are checked here; those on the Generator alone are {@link OwnershipV1Test}'s.
 */
class OwnershipV1CorpusTest {

  private static final Pattern DROPPED = Pattern.compile("# dropped (\\d+) (rc3|timeout)");

  private static Path diff() {
    try {
      return Path.of(OwnershipV1CorpusTest.class.getResource("/diff").toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String committed() throws Exception {
    return Files.readString(diff().resolve("gen/ownership-v1.cases"));
  }

  /** The Dropped seeds of a case file's header, with their reasons. */
  private static Map<Long, String> dropped(String cases) {
    Map<Long, String> out = new TreeMap<>();
    for (String line : cases.split("\n")) {
      Matcher m = DROPPED.matcher(line);
      if (m.matches()) out.put(Long.parseLong(m.group(1)), m.group(2));
    }
    return out;
  }

  /** A recorded seed: what the Generator drew and what jq-ref did with it. */
  private record Seed(OwnershipV1.Generated g, int rc, byte[] stdout) {}

  private static List<Seed> recorded() {
    List<Seed> out = new ArrayList<>();
    for (DiffCorpus.Entry e : DiffCorpus.load(diff())) {
      if (!e.c().id().startsWith(OwnershipV1.FAMILY + "/")) continue;
      OwnershipV1.Generated g = OwnershipV1.generate(Long.parseLong(e.c().id().substring(OwnershipV1.FAMILY.length() + 1)));
      out.add(new Seed(g, e.recording().outcome().rc(), e.recording().outcome().stdout()));
    }
    return out;
  }

  private static long rcZero(List<Seed> seeds, Predicate<OwnershipV1.Generated> p) {
    return seeds.stream().filter(s -> s.rc() == 0 && p.test(s.g())).count();
  }

  @Test
  void generatedEqualsCommitted() throws Exception {
    String cases = committed();

    assertThat(ValuesV1CorpusTest.withoutDeviationLines(cases)).isEqualTo(OwnershipV1.file(OwnershipV1.FROM, OwnershipV1.TO, dropped(cases)));
  }

  /** D1, D2: no seed is dropped, so the whole range is recorded, above the minimum of 1000; every rc is 0 or 5. */
  @Test
  void everySeedIsRecorded() throws Exception {
    String cases = committed();
    assertThat(dropped(cases)).isEmpty();
    List<Long> seeds = new ArrayList<>();
    for (CaseFormat.Block b : CaseFormat.parse("ownership-v1.cases", OwnershipV1.FAMILY, cases.getBytes(UTF_8))) {
      seeds.add(Long.parseLong(b.id().substring(OwnershipV1.FAMILY.length() + 1)));
    }
    List<Long> range = new ArrayList<>();
    for (long s = OwnershipV1.FROM; s < OwnershipV1.TO; s++) range.add(s);
    assertThat(seeds).isEqualTo(range);

    List<DiffCorpus.Entry> entries = DiffCorpus.load(diff()).stream().filter(e -> e.c().id().startsWith(OwnershipV1.FAMILY + "/")).toList();
    assertThat(entries).hasSize(1200);
    for (DiffCorpus.Entry e : entries) {
      assertThat(e.recording()).as(e.c().id()).isNotNull();
      assertThat(e.recording().def()).as(e.c().id()).isEqualTo(e.c().def());
      assertThat(e.recording().outcome().rc()).as(e.c().id()).isIn(0, 5);
    }
  }

  /** D3, D4: 900 seeds, and 120 of each Form, end with rc 0. */
  @Test
  void nineHundredSeedsAndOneHundredTwentyOfEachFormEndWithRcZero() {
    List<Seed> seeds = recorded();
    assertThat(rcZero(seeds, g -> true)).isGreaterThanOrEqualTo(900);
    for (int form = 0; form < OwnershipV1.FORMS; form++) {
      int f = form;
      assertThat(rcZero(seeds, g -> g.form() == f)).as("form %d", form).isGreaterThanOrEqualTo(120);
    }
  }

  /** D5: each Hazard ends with rc 0 in at least 40 seeds. */
  @Test
  void eachHazardEndsWithRcZeroInFortySeeds() {
    List<Seed> seeds = recorded();
    for (OwnershipV1.Hazard h : OwnershipV1.Hazard.values()) {
      assertThat(rcZero(seeds, g -> g.hazards().contains(h))).as(h.name()).isGreaterThanOrEqualTo(40);
    }
  }

  /** D6: each write on each State ends with rc 0 in at least 30 seeds. */
  @Test
  void eachWriteOnEachStateEndsWithRcZeroInThirtySeeds() {
    List<Seed> seeds = recorded();
    for (OwnershipV1.Op op : OwnershipV1.Op.values()) {
      for (OwnershipV1.State s : OwnershipV1.State.values()) {
        String w = op + " " + s;
        assertThat(rcZero(seeds, g -> g.writes().contains(w))).as(w).isGreaterThanOrEqualTo(30);
      }
    }
  }

  /** D7: every recorded output is at most 8 KiB. */
  @Test
  void everyOutputIsSmall() {
    for (Seed s : recorded()) assertThat(s.stdout().length).as("seed %d", s.g().seed()).isLessThanOrEqualTo(8192);
  }
}

package dev.rail8.jq.oracle.gen;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.oracle.diff.CaseFormat;
import dev.rail8.jq.oracle.diff.DiffCorpus;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The committed {@code diff/gen/paths-v1.cases|.rec}: written by {@code scripts/oracle-record.sh --generate paths-v1 0
 * 1400} and frozen, so the Generator must still produce every byte of it. The bounds of its freeze that need the
 * recordings are checked here; those on the Generator alone are {@link PathsV1Test}'s.
 */
class PathsV1CorpusTest {

  private static final Pattern DROPPED = Pattern.compile("# dropped (\\d+) (rc3|timeout)");

  private static Path diff() {
    try {
      return Path.of(PathsV1CorpusTest.class.getResource("/diff").toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String committed() throws Exception {
    return Files.readString(diff().resolve("gen/paths-v1.cases"));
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
  private record Seed(PathsV1.Generated g, int rc, byte[] stdout) {}

  private static List<Seed> recorded() {
    List<Seed> out = new ArrayList<>();
    for (DiffCorpus.Entry e : DiffCorpus.load(diff())) {
      if (!e.c().id().startsWith(PathsV1.FAMILY + "/")) continue;
      PathsV1.Generated g = PathsV1.generate(Long.parseLong(e.c().id().substring(PathsV1.FAMILY.length() + 1)));
      out.add(new Seed(g, e.recording().outcome().rc(), e.recording().outcome().stdout()));
    }
    return out;
  }

  private static long rcZero(List<Seed> seeds, Predicate<PathsV1.Generated> p) {
    return seeds.stream().filter(s -> s.rc() == 0 && p.test(s.g())).count();
  }

  @Test
  void generatedEqualsCommitted() throws Exception {
    String cases = committed();

    assertThat(ValuesV1CorpusTest.withoutDeviationLines(cases)).isEqualTo(PathsV1.file(PathsV1.FROM, PathsV1.TO, dropped(cases)));
  }

  /** No seed is dropped: the whole range is recorded, above the minimum of 1000. */
  @Test
  void everySeedIsRecorded() throws Exception {
    String cases = committed();
    assertThat(dropped(cases)).isEmpty();
    List<Long> seeds = new ArrayList<>();
    for (CaseFormat.Block b : CaseFormat.parse("paths-v1.cases", PathsV1.FAMILY, cases.getBytes(UTF_8))) {
      seeds.add(Long.parseLong(b.id().substring(PathsV1.FAMILY.length() + 1)));
    }
    List<Long> range = new ArrayList<>();
    for (long s = PathsV1.FROM; s < PathsV1.TO; s++) range.add(s);
    assertThat(seeds).isEqualTo(range);

    List<DiffCorpus.Entry> entries = DiffCorpus.load(diff()).stream().filter(e -> e.c().id().startsWith(PathsV1.FAMILY + "/")).toList();
    assertThat(entries).hasSize(1400);
    for (DiffCorpus.Entry e : entries) {
      assertThat(e.recording()).as(e.c().id()).isNotNull();
      assertThat(e.recording().def()).as(e.c().id()).isEqualTo(e.c().def());
      assertThat(e.recording().outcome().rc()).as(e.c().id()).isIn(0, 5);
    }
  }

  @Test
  void halfTheSeedsAndSixtyOfEachFormEndWithRcZero() {
    List<Seed> seeds = recorded();
    assertThat(rcZero(seeds, g -> true)).isGreaterThanOrEqualTo(700);
    for (int form = 0; form < PathsV1.FORMS; form++) {
      int f = form;
      assertThat(rcZero(seeds, g -> g.form() == f)).as("form %d", form).isGreaterThanOrEqualTo(60);
    }
  }

  @Test
  void theHazardsEndWithRcZero() {
    List<Seed> seeds = recorded();
    assertThat(rcZero(seeds, g -> g.hazards().contains(PathsV1.Hazard.REPEATED))).isGreaterThanOrEqualTo(80);
    assertThat(rcZero(seeds, g -> g.hazards().contains(PathsV1.Hazard.ANCESTOR_FIRST))).isGreaterThanOrEqualTo(40);
    assertThat(rcZero(seeds, g -> g.hazards().contains(PathsV1.Hazard.DESCENDANT_FIRST))).isGreaterThanOrEqualTo(40);
    assertThat(rcZero(seeds, g -> g.hazards().contains(PathsV1.Hazard.OVERLAPPING_SLICES))).isGreaterThanOrEqualTo(40);
    assertThat(rcZero(seeds, g -> g.rhs().contains(PathsV1.Rhs.INPUT))).isGreaterThanOrEqualTo(50);
    assertThat(rcZero(seeds, g -> g.rhs().contains(PathsV1.Rhs.PART))).isGreaterThanOrEqualTo(80);
    assertThat(rcZero(seeds, g -> PathsV1Test.FRACTIONAL.matcher(g.filter()).find())).isGreaterThanOrEqualTo(150);
  }

  /** An update of Forms 1–4 that ends with rc 0 and prints something other than its document. */
  @Test
  void twoHundredUpdatesChangeTheirDocument() {
    long changed =
        recorded().stream().filter(s -> s.g().form() >= 1 && s.g().form() <= 4 && s.rc() == 0 && !Arrays.equals(s.stdout(), s.g().stdin())).count();
    assertThat(changed).isGreaterThanOrEqualTo(200);
  }
}

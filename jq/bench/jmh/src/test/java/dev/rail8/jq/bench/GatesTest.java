package dev.rail8.jq.bench;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The G2, G3, G4 and G5 scenarios' states run one operation within {@code Limits.embedded()} and write what jq writes; and
 * {@link Gates#G7_process_1k}'s exit-code check, against stand-in launchers named by {@code rail8.jq.launcher}: a shot whose
 * process fails must not be timed as a result. The real launcher runs in the spec gate's JMH step.
 */
class GatesTest {
  @TempDir Path dir;

  /** A shell script that exits 0 when it gets {@code -c .a <existing file>}, and 4 otherwise. */
  private static final String CHECKS_ARGS =
      "#!/bin/sh\n[ $# -eq 3 ] && [ \"$1\" = -c ] && [ \"$2\" = .a ] && [ -f \"$3\" ] && exit 0\nexit 4\n";

  private Path launcher(String name, String script) throws IOException {
    Path p = dir.resolve(name);
    Files.writeString(p, script, UTF_8);
    Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------"));
    return p;
  }

  /** Runs one G7.process shot with {@code rail8.jq.launcher} set to {@code launcher}, restoring the property after. */
  private static int shot(Path launcher) throws IOException, InterruptedException {
    String before = System.getProperty("rail8.jq.launcher");
    System.setProperty("rail8.jq.launcher", launcher.toString());
    Gates.ColdFile state;
    try {
      state = new Gates.ColdFile();
    } finally {
      if (before == null) {
        System.clearProperty("rail8.jq.launcher");
      } else {
        System.setProperty("rail8.jq.launcher", before);
      }
    }
    state.setUp();
    try {
      return new Gates().G7_process_1k(state);
    } finally {
      state.tearDown();
    }
  }

  /** G2 on orders 1k writes the nine orders over 100 that jq-ref writes for bench/G2.1k. */
  @Test
  void g2At1kWritesTheOrdersOver100() {
    String expected =
        "{\"id\":2,\"total\":158.51}\n{\"id\":4,\"total\":116.89}\n{\"id\":5,\"total\":196.08}\n"
            + "{\"id\":7,\"total\":154.46}\n{\"id\":9,\"total\":112.84}\n{\"id\":10,\"total\":192.03}\n"
            + "{\"id\":12,\"total\":150.41}\n{\"id\":14,\"total\":108.79}\n{\"id\":15,\"total\":187.98}\n";
    Gates.G2At1k s = new Gates.G2At1k();
    s.setUp();
    // setUp ran one operation; the count is cumulative.
    assertThat(s.operation()).isEqualTo(2L * expected.length());
  }

  /** G4 rebuilds its input: [0..9999] and one LF, as many bytes as the ints document of 10⁴ elements. */
  @Test
  void g4At1e4WritesItsInputBackWithinTheEmbeddedLimits() {
    Gates.G4At1e4 s = new Gates.G4At1e4();
    s.setUp();
    assertThat(s.operation()).isEqualTo(2L * Inputs.ints(Inputs.INTS_1E4).length);
  }

  /** G5 on orders 1k writes what jq-ref writes for bench/G5.1k: the document with each item's price times 1.2. */
  @Test
  void g5At1kWritesTheDocumentWithEachPriceUpdated() {
    String expected =
        "{\"orders\":[{\"id\":0,\"total\":0.13,\"k\":\"k0\"},{\"id\":1,\"total\":79.32,\"k\":\"k1\"},{\"id\":2,\"total\":158.51,\"k\""
            + ":\"k2\"},{\"id\":3,\"total\":37.7,\"k\":\"k3\"},{\"id\":4,\"total\":116.89,\"k\":\"k4\"},{\"id\":5,\"total\":196.08,\"k\":\"k"
            + "5\"},{\"id\":6,\"total\":75.27,\"k\":\"k6\"},{\"id\":7,\"total\":154.46,\"k\":\"k7\"},{\"id\":8,\"total\":33.65,\"k\":\"k8\"}"
            + ",{\"id\":9,\"total\":112.84,\"k\":\"k9\"},{\"id\":10,\"total\":192.03,\"k\":\"k10\"},{\"id\":11,\"total\":71.22,\"k\":\"k11"
            + "\"},{\"id\":12,\"total\":150.41,\"k\":\"k12\"},{\"id\":13,\"total\":29.6,\"k\":\"k13\"},{\"id\":14,\"total\":108.79,\"k\":\""
            + "k14\"},{\"id\":15,\"total\":187.98,\"k\":\"k15\"}],\"items\":[{\"sku\":\"s0\",\"price\":1.2},{\"sku\":\"s1\",\"price\":5677"
            + ".2},{\"sku\":\"s2\",\"price\":11353.199999999999},{\"sku\":\"s3\",\"price\":5030.4},{\"sku\":\"s4\",\"price\":10706.4}"
            + ",{\"sku\":\"s5\",\"price\":4383.599999999999},{\"sku\":\"s6\",\"price\":10059.6},{\"sku\":\"s7\",\"price\":3736.799999"
            + "9999997},{\"sku\":\"s8\",\"price\":9412.8},{\"sku\":\"s9\",\"price\":3090},{\"sku\":\"s10\",\"price\":8766},{\"sku\":\"s1"
            + "1\",\"price\":2443.2},{\"sku\":\"s12\",\"price\":8119.2},{\"sku\":\"s13\",\"price\":1796.3999999999999},{\"sku\":\"s14"
            + "\",\"price\":7472.4},{\"sku\":\"s15\",\"price\":1149.6}],\"a\":{\"b\":{\"c\":\"x\"}}}"
            + "\n";
    Gates.G5At1k s = new Gates.G5At1k();
    s.setUp();
    // setUp ran one operation; the count is cumulative.
    assertThat(s.operation()).isEqualTo(2L * expected.length());
  }

  /** G3 on recs 100k completes and writes as many bytes every operation. */
  @Test
  void g3At100kWritesTheSameGroupsEveryOperation() {
    Gates.G3At100k s = new Gates.G3At100k();
    s.setUp();
    long one = s.operation() / 2;
    assertThat(one).isPositive();
    assertThat(s.operation()).isEqualTo(3 * one);
  }

  @Test
  void aLauncherThatExitsZeroOnTheScenariosCommandLineGivesZero() throws IOException, InterruptedException {
    assertThat(shot(launcher("ok", CHECKS_ARGS))).isZero();
  }

  @Test
  void aLauncherThatExitsNonZeroFailsTheShot() throws IOException {
    Path failing = launcher("fails", "#!/bin/sh\nexit 3\n");
    assertThatThrownBy(() -> shot(failing))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(failing + " exited with 3");
  }
}

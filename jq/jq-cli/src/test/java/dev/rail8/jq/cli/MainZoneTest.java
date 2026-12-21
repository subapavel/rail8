package dev.rail8.jq.cli;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The zone the date builtins of a command-line run read: the IANA zone {@code TZ} names, with or without a leading
 * {@code :}; the system's zone when there is no {@code TZ}; UTC for a {@code TZ} that names no IANA zone. Each run is
 * {@code -c '0 | localtime'}, the broken-down local time of the epoch. The system's zone is set to New York for each
 * test, so it differs from both Tokyo and UTC.
 */
class MainZoneTest {

  private TimeZone systemZone;

  @BeforeEach
  void newYorkIsTheSystemsZone() {
    systemZone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
  }

  @AfterEach
  void restoreTheSystemsZone() {
    TimeZone.setDefault(systemZone);
  }

  /** The stdout of {@code -c '0 | localtime'} on {@code null} in the environment {@code env}; exit code 0, stderr empty. */
  private static String epochLocaltime(Map<String, String> env) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int rc =
        Main.run(
            new Invocation(
                List.of("-c", "0 | localtime"), env, Path.of("."), new ByteArrayInputStream("null\n".getBytes(UTF_8)), out, err));
    assertThat(rc).as("exit code").isZero();
    assertThat(err.toString(UTF_8)).as("stderr").isEmpty();
    return out.toString(UTF_8);
  }

  @Test
  void anIanaZoneInTzIsTheZone() {
    // jq-ref 1.8.2, recorded in diff/dates.rec under dates/localtime-tokyo: 0 under TZ=Asia/Tokyo.
    assertThat(epochLocaltime(Map.of("TZ", "Asia/Tokyo"))).isEqualTo("[1970,0,1,9,0,0,4,0]\n");
  }

  @Test
  void aLeadingColonBeforeTheZoneIsDropped() {
    // jq-ref 1.8.2, observed 2026-12-21: TZ=:Asia/Tokyo prints what TZ=Asia/Tokyo prints.
    assertThat(epochLocaltime(Map.of("TZ", ":Asia/Tokyo"))).isEqualTo("[1970,0,1,9,0,0,4,0]\n");
  }

  @Test
  void aTzThatNamesNoIanaZoneIsUtc() {
    // DEVIATIONS.md, deviation tz-not-iana (dates/deviation-tz-unknown): the engine runs it as UTC.
    assertThat(epochLocaltime(Map.of("TZ", "Nowhere/Land"))).isEqualTo("[1970,0,1,0,0,0,4,0]\n");
  }

  @Test
  void withoutTzTheSystemsZoneIsTheZone() {
    // jq-ref 1.8.2, observed 2026-12-21 with TZ=America/New_York: 19:00 on Wednesday 31 December 1969, day 364.
    assertThat(epochLocaltime(Map.of())).isEqualTo("[1969,11,31,19,0,0,3,364]\n");
  }
}

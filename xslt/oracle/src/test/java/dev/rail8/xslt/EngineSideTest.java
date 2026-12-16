package dev.rail8.xslt;

import dev.rail8.xslt.oracle.Outcome;
import dev.rail8.xslt.run.Unavailable;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Only a function the engine does not have yet makes a case it cannot run; any other failure inside it is an answer. */
class EngineSideTest {

    @Test
    void aFunctionTheEngineDoesNotHaveYetIsACaseItCannotRun() {
        Outcome o = new EngineSide().xpath("json-doc('a.json')", Map.of(), "<a/>".getBytes(StandardCharsets.UTF_8));
        assertThat(o).isInstanceOf(Outcome.Cannot.class);
        assertThatThrownBy(() -> EngineSide.part(() -> { throw new Unavailable("not yet"); })).isInstanceOf(Unavailable.class);
    }

    @Test
    void anyOtherFailureInsideTheEngineIsAnAnswerThatDiverges() {
        assertThat(EngineSide.part(() -> { throw new UnsupportedOperationException("a list that cannot change"); }))
                .isEqualTo("failed with java.lang.UnsupportedOperationException");
    }
}

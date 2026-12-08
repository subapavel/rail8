package dev.rail8.core.flow;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.function.IntUnaryOperator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A step's fresh id: the cases in {@code step-id-cases.json}, which the flow editor runs too, and the form of every id made. */
class StepIdsTest {

    /** A source that gives {@code draws} in order, each checked against the bound it is asked for. */
    static IntUnaryOperator source(List<Integer> draws) {
        Iterator<Integer> next = draws.iterator();
        return bound -> {
            int draw = next.next();
            assertTrue(draw >= 0 && draw < bound, "draw " + draw + " is below its bound " + bound);
            return draw;
        };
    }

    @TestFactory
    Stream<DynamicTest> everyCaseMakesTheIdTheEditorMakes() throws IOException {
        JsonObject cases;
        try (InputStream in = StepIdsTest.class.getResourceAsStream("step-id-cases.json")) {
            assertNotNull(in, "step-id-cases.json");
            cases = new JsonObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        return cases.getJsonArray("cases").stream().map(JsonObject.class::cast).map(c -> DynamicTest.dynamicTest(c.getString("name"), () -> {
            Set<String> taken = new HashSet<>();
            c.getJsonArray("taken").forEach(t -> taken.add((String) t));
            List<Integer> draws = new ArrayList<>();
            c.getJsonArray("draws").forEach(d -> draws.add(((Number) d).intValue()));
            assertEquals(c.getString("id"), StepIds.fresh(taken, source(draws)));
        }));
    }

    @Test
    void everyIdMadeHasTheFormAndNoneIsOneTheFileHas() {
        SplittableRandom random = new SplittableRandom(7);
        Set<String> taken = new HashSet<>();
        for (int i = 0; i < 2000; i++) {
            String id = StepIds.fresh(taken, random::nextInt);
            assertTrue(StepIds.isId(id), id);
            assertTrue(taken.add(id), "drawn again: " + id);
        }
        assertFalse(StepIds.isId("1abcde"), "starts with a digit");
        assertFalse(StepIds.isId("abcde"), "five characters");
        assertFalse(StepIds.isId("abcdefg"), "seven characters");
        assertFalse(StepIds.isId("aBcdef"), "a capital");
        assertFalse(StepIds.isId("abc-ef"), "a dash");
        assertThrows(NullPointerException.class, () -> StepIds.fresh(null, random::nextInt));
    }
}

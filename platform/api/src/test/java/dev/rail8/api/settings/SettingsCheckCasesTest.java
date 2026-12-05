package dev.rail8.api.settings;

import dev.rail8.api.settings.Settings.Problem;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The cases in {@code check-cases.json}, which the UI's form runs too: its description is the JSON form of
 * {@link SettingsCheckTest#DROP}, and {@link Settings#check} finds each case's problems in their order, each with its
 * phrase: the text code, the values and the refs.
 */
class SettingsCheckCasesTest {

    static JsonObject cases() throws IOException {
        try (InputStream in = SettingsCheckCasesTest.class.getResourceAsStream("check-cases.json")) {
            assertNotNull(in, "check-cases.json");
            return new JsonObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void theFileDescribesTheSameSettings() throws IOException {
        assertEquals(cases().getJsonObject("description"), new JsonObject(new JsonObject(SettingsCheckTest.DROP.toJson()).encode()));
    }

    @TestFactory
    Stream<DynamicTest> everyCaseHasItsProblems() throws IOException {
        JsonArray all = cases().getJsonArray("cases");
        return all.stream().map(JsonObject.class::cast).map(c -> DynamicTest.dynamicTest(c.getString("name"), () -> {
            List<JsonObject> expected = new ArrayList<>();
            for (Object p : c.getJsonArray("problems")) expected.add((JsonObject) p);
            Direction direction = Direction.valueOf(c.getString("direction").toUpperCase(Locale.ROOT));
            List<JsonObject> found = new ArrayList<>();
            for (Problem p : SettingsCheckTest.DROP.check(c.getJsonObject("options").getMap(), direction)) found.add(json(p));
            assertEquals(expected, found);
        }));
    }

    @Test
    void everyTextCodeHasACase() throws IOException {
        Set<String> texts = new TreeSet<>();
        for (Object c : cases().getJsonArray("cases")) {
            for (Object p : ((JsonObject) c).getJsonArray("problems")) texts.add(((JsonObject) p).getString("text"));
        }
        assertEquals(new TreeSet<>(List.of("required", "requiredWhen", "text", "empty", "pattern", "whole", "wholeAtLeast", "wholeAtMost",
                "wholeFromTo", "boolean", "choice", "outOnly", "inOnly", "unknown", "exactlyOne")), texts);
    }

    /** A problem as the file writes it: its path, code and message, and its phrase's text code, values and refs. */
    static JsonObject json(Problem p) {
        assertEquals("check", p.phrase().namespace(), p::message);
        assertEquals(p.message(), p.phrase().english());
        Map<String, Object> phrase = p.phrase().toJson();
        return new JsonObject(new JsonObject().put("path", p.path()).put("code", p.code()).put("message", p.message())
                .put("text", p.phrase().code()).put("values", phrase.get("values")).put("refs", phrase.get("refs")).encode());
    }
}

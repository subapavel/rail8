package dev.rail8.runtime.text;

import dev.rail8.api.settings.Choice;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Ref;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PhraseWireTest {

    static final Forms HTTP = new Forms(
            Settings.of(Field.choice("auth", "Authentication", "How it signs in.", Choice.of("none", "None"), Choice.of("basic", "Basic")).out(),
                    Field.text("user", "User", "Who signs in.").required().visibleWhen("auth", "basic").out()),
            Settings.of(Field.text("path", "Path", "Where it sends.").out()),
            Map.of(Direction.OUT, Forms.Reach.CONNECTION));
    static final Function<String, Forms> FORMS = scheme -> scheme.equals("http") ? HTTP : null;

    @Test
    void aCheckProblemCarriesItsTextValuesAndRefsInTheFormItWasCheckedAgainst() {
        Settings.Problem problem = HTTP.connection().check(Map.of("auth", "basic"), Direction.OUT).getFirst();
        JsonObject wire = PhraseWire.problem(problem, "http", "connection", FORMS);
        assertEquals(new JsonObject().put("path", "/user").put("code", "required").put("message", "is required when auth is basic")
                .put("text", "requiredWhen").put("values", new JsonObject().put("field", "auth").put("value", "basic"))
                .put("refs", new JsonObject()
                        .put("field", new JsonObject().put("kind", "setting").put("key", "auth").put("scheme", "http").put("form", "connection"))
                        .put("value", new JsonObject().put("kind", "choice").put("key", "basic").put("field", "auth").put("scheme", "http").put("form", "connection"))),
                wire);
        assertEquals(new JsonObject()
                        .put("setting:http:connection:auth", new JsonObject().put("label", "Authentication").put("labelKey", "http.field.auth.label"))
                        .put("choice:http:connection:auth:basic", new JsonObject().put("label", "Authentication").put("labelKey", "http.field.auth.label")
                                .put("choiceLabel", "Basic").put("choiceLabelKey", "http.field.auth.choice.basic")),
                PhraseWire.names(new JsonObject().put("lines", new JsonArray().add(wire)), FORMS));
    }

    @Test
    void aProblemWithoutAPhraseHasItsTextOnly() {
        JsonObject wire = PhraseWire.problem(new Settings.Problem("/x", "type", "must be text"), "http", "connection", FORMS);
        assertEquals(new JsonObject().put("path", "/x").put("code", "type").put("message", "must be text"), wire);
    }

    @Test
    void aStampedComponentPhraseNamesItsSchemeFindsTheFormOfEachSettingAndDropsItsQuotesWhenAsked() {
        Phrase phrase = Phrase.of("refused", "{path} refused: {said}", "path", Ref.setting("path"), "said", Phrase.quote("no"))
                .because(Phrase.of("auth", "{auth} failed for {conn}", "auth", Ref.setting("auth"), "conn", Ref.connection("acme/erp/rest")));
        JsonObject wire = PhraseWire.phrase(phrase, "http", null, null, FORMS, false);
        assertEquals("http", wire.getString("scheme"));
        assertEquals(new JsonObject().put("path", "path"), wire.getJsonObject("values"), "the quote is dropped");
        assertEquals("flow", wire.getJsonObject("refs").getJsonObject("path").getString("form"));
        JsonObject cause = wire.getJsonObject("cause");
        assertEquals("http", cause.getString("scheme"));
        assertEquals("connection", cause.getJsonObject("refs").getJsonObject("auth").getString("form"));
        JsonObject names = PhraseWire.names(new JsonObject().put("cause", wire), FORMS);
        assertEquals(new JsonObject().putNull("name"), names.getJsonObject("connection:acme/erp/rest"));
        assertTrue(names.containsKey("setting:http:flow:path"));
        assertTrue(names.containsKey("setting:http:connection:auth"));
        JsonObject kept = PhraseWire.phrase(phrase, "http", null, null, FORMS, true);
        assertEquals(new JsonObject().put("quote", "no"), kept.getJsonObject("values").getJsonObject("said"));
    }

    @Test
    void aRecordedPlatformPhraseWhoseCauseCarriesItsOwnSchemeNamesTheCausesSettingsInThatAdapter() {
        Map<String, Object> recorded = Map.of("namespace", "platform", "code", "step-timed-out", "template", "its time limit of {after} passed",
                "values", Map.of("after", "PT5S"), "refs", Map.of(),
                "cause", Map.of("namespace", "component", "scheme", "http", "code", "refused", "template", "{path} refused",
                        "values", Map.of("path", "path"), "refs", Map.of("path", Map.of("kind", "setting", "key", "path"))));
        JsonObject wire = PhraseWire.recorded(recorded, FORMS);
        assertFalse(wire.containsKey("scheme"));
        JsonObject cause = wire.getJsonObject("cause");
        assertEquals("http", cause.getString("scheme"));
        assertEquals(new JsonObject().put("kind", "setting").put("key", "path").put("scheme", "http").put("form", "flow"),
                cause.getJsonObject("refs").getJsonObject("path"));
        assertTrue(PhraseWire.names(wire, FORMS).containsKey("setting:http:flow:path"));
    }

    @Test
    void aPlatformPhraseIsNeverStampedAndAnUnknownAdapterGivesNoForm() {
        JsonObject wire = PhraseWire.phrase(Phrase.platform("x", "{f} is wrong", "f", Ref.settings(List.of("a", "b"))), "http", "ftp", null, FORMS, true);
        assertFalse(wire.containsKey("scheme"));
        assertEquals(new JsonObject().put("kind", "settings").put("keys", new JsonArray().add("a").add("b")).put("scheme", "ftp"),
                wire.getJsonObject("refs").getJsonObject("f"));
        assertEquals(new JsonObject(), PhraseWire.names(wire, FORMS), "no form, so no name");
        assertEquals(new JsonObject(), PhraseWire.phrase(Phrase.of("bad", "{missing}"), null, null, null, FORMS, true), "malformed");
    }
}

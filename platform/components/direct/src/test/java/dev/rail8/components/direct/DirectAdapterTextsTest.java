package dev.rail8.components.direct;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** The direct adapter's own texts: its title, every phrase it says with its English as it has always been, and each phrase translated into Czech, German and Russian. */
class DirectAdapterTextsTest {

    @Test
    void itDeclaresItsTitleAndEveryPhraseItSays() {
        assertEquals(Optional.of("Direct call"), DirectAdapter.DESCRIPTION.title());
        assertEquals(Map.ofEntries(
                Map.entry("address-taken", "the direct address {address} is served by the flow {flow} already"),
                Map.entry("address-form", "flow '{flow}', step '{step}': the setting '{setting}' must be a path such as /orders, of at most 256 characters, was {address}"),
                Map.entry("depth-unreadable", "message {message}: the prop {prop} is not a whole number of calls from 0 to {max}, was {depth}"),
                Map.entry("too-deep", "message {message} would call {address} {depth} calls deep, more than the {max} a chain of calls may go"),
                Map.entry("deadline-passed", "deadline passed: message {message} not sent"),
                Map.entry("not-served", "no flow serves the direct address {address}"),
                Map.entry("call-cut", "deadline passed: the call was cut"),
                Map.entry("body-too-large", "a body of {size} bytes is above the {max} the flow {flow} takes"),
                Map.entry("callee-nacked", "message {message} of the called flow: {reason}"),
                Map.entry("callee-failed", "message {message} of the called flow failed: {failure}")), DirectAdapter.DESCRIPTION.phrases());
    }

    @ParameterizedTest
    @ValueSource(strings = {"cs", "de", "ru"})
    void everyPhraseItSaysIsTranslated(String language) throws IOException {
        String file = "/META-INF/rail8/texts/direct/" + language + ".json";
        JsonObject texts;
        try (InputStream in = DirectAdapter.class.getResourceAsStream(file)) {
            assertNotNull(in, file);
            texts = new JsonObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        List<String> untranslated = DirectAdapter.DESCRIPTION.phrases().keySet().stream()
                .map(code -> "direct.phrase." + code)
                .filter(key -> texts.getString(key, "").isBlank())
                .sorted()
                .toList();
        assertEquals(List.of(), untranslated, file);
    }
}

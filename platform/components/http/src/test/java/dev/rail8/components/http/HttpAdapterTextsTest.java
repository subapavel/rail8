package dev.rail8.components.http;

import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Ref;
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
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The http adapter's own texts: its title, and every phrase it says with its English as it has always been, the status
 * phrases of {@link HttpStatusException} among them, which it makes with the declared template, and each phrase translated
 * into Czech, German and Russian.
 */
class HttpAdapterTextsTest {

    @Test
    void itDeclaresItsTitleAndEveryPhraseItSays() {
        String setting = "connection '{connection}', flow '{flow}', step '{step}': the setting '{setting}' ";
        assertEquals(Optional.of("HTTP"), HttpAdapter.DESCRIPTION.title());
        assertEquals(Map.ofEntries(
                Map.entry("deadline-passed", "deadline passed: message {message} not sent to {connection}"),
                Map.entry("path-form", setting + "must be a path from /, without a query or fragment"),
                Map.entry("url-without-host", setting + "takes no path: it does not parse as a URI with a host"),
                Map.entry("url-not-http", setting + "is no http(s) URL"),
                Map.entry("path-unparsable", setting + "does not parse joined to the url: {path}"),
                Map.entry("path-leaves-url", setting + "leaves the url's path: {path}"),
                Map.entry("request-timed-out", "HTTP request to {connection} timed out"),
                Map.entry("connection-failed", "HTTP connection to {connection} failed"),
                Map.entry("request-cut", "deadline passed: the HTTP request to {connection} was cut"),
                Map.entry("status", "HTTP {status}"),
                Map.entry("status-from", "HTTP {status} from {connection}")), HttpAdapter.DESCRIPTION.phrases());
    }

    @Test
    void theStatusPhrasesAreTheDeclaredOnes() {
        assertEquals(HttpAdapter.DESCRIPTION.say("status-from", "status", 503, "connection", Ref.connection("partner")),
                new HttpStatusException(503, "partner").phrase());
        Phrase bare = new HttpStatusException(404, "").phrase();
        assertEquals(HttpAdapter.DESCRIPTION.say("status", "status", 404), bare);
        assertEquals("HTTP 404", bare.english());
    }

    @ParameterizedTest
    @ValueSource(strings = {"cs", "de", "ru"})
    void everyPhraseAndRetryConditionIsTranslated(String language) throws IOException {
        String file = "/META-INF/rail8/texts/http/" + language + ".json";
        JsonObject texts;
        try (InputStream in = HttpAdapter.class.getResourceAsStream(file)) {
            assertNotNull(in, file);
            texts = new JsonObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        List<String> untranslated = Stream.concat(HttpAdapter.DESCRIPTION.phrases().keySet().stream().map(code -> "http.phrase." + code),
                        HttpAdapter.DESCRIPTION.send().orElseThrow().retryConditions().stream().map(c -> "http.retry." + c.name()))
                .filter(key -> texts.getString(key, "").isBlank())
                .sorted()
                .toList();
        assertEquals(List.of(), untranslated, file);
    }
}

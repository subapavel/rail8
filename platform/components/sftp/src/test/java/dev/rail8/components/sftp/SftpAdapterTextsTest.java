package dev.rail8.components.sftp;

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

/** The sftp adapter's own texts: its title, every phrase it says with its English as it has always been, and each phrase translated into Czech, German and Russian. */
class SftpAdapterTextsTest {

    @Test
    void itDeclaresItsTitleAndEveryPhraseItSays() {
        assertEquals(Optional.of("SFTP"), SftpAdapter.DESCRIPTION.title());
        assertEquals(Map.of(
                "user-beside-credentials", "input {input}: the setting '{setting}' is given by the credentials of '{secret}'; leave it out",
                "user-required", "input {input}: the setting '{setting}' is required",
                "move-to-required", "input {input}: the setting '{setting}' is required when {field} is {value}"), SftpAdapter.DESCRIPTION.phrases());
    }

    @ParameterizedTest
    @ValueSource(strings = {"cs", "de", "ru"})
    void everyPhraseItSaysIsTranslated(String language) throws IOException {
        String file = "/META-INF/rail8/texts/sftp/" + language + ".json";
        JsonObject texts;
        try (InputStream in = SftpAdapter.class.getResourceAsStream(file)) {
            assertNotNull(in, file);
            texts = new JsonObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        List<String> untranslated = SftpAdapter.DESCRIPTION.phrases().keySet().stream()
                .map(code -> "sftp.phrase." + code)
                .filter(key -> texts.getString(key, "").isBlank())
                .sorted()
                .toList();
        assertEquals(List.of(), untranslated, file);
    }
}

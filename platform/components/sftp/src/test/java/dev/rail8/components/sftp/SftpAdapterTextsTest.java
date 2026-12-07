package dev.rail8.components.sftp;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The sftp adapter's own texts: its title, and every phrase it says with its English as it has always been. */
class SftpAdapterTextsTest {

    @Test
    void itDeclaresItsTitleAndEveryPhraseItSays() {
        assertEquals(Optional.of("SFTP"), SftpAdapter.DESCRIPTION.title());
        assertEquals(Map.of(
                "user-beside-credentials", "input {input}: the setting '{setting}' is given by the credentials of '{secret}'; leave it out",
                "user-required", "input {input}: the setting '{setting}' is required",
                "move-to-required", "input {input}: the setting '{setting}' is required when {field} is {value}"), SftpAdapter.DESCRIPTION.phrases());
    }
}

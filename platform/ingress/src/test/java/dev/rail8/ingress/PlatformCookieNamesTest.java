package dev.rail8.ingress;

import io.vertx.core.MultiMap;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The port cuts a cookie from a request exactly when the node's UI would read it as one of its own: the cases the UI's server
 * tests its reading of a cookie's name with, each as {@code rail8-session} decorated, and whether the UI reads it as that name.
 */
class PlatformCookieNamesTest {

    /** The cases, shared with the UI's server, from this module's directory. */
    static final Path CASES = Path.of("../../ui/server/cookieNameCases.json");

    @Test
    void theCookiesCutAreTheOnesTheUiReadsAsItsOwn() throws IOException {
        JsonArray cases = new JsonArray(Files.readString(CASES));
        assertFalse(cases.isEmpty(), "the cases in " + CASES);
        for (Object c : cases) {
            JsonObject one = (JsonObject) c;
            String name = one.getString("name");
            boolean read = one.getBoolean("read");
            String cookie = name + "=v; theme=dark";
            MultiMap head = MultiMap.caseInsensitiveMultiMap().add("cookie", cookie);
            SharedHttpPort.withoutProof(head);
            assertEquals(read ? "theme=dark" : cookie, head.get("cookie"), "the cookie named " + escaped(name));
        }
    }

    /** A kept cookie loses only what the UI's reading of a name also removes, so it never comes to name a platform cookie. */
    @Test
    void aKeptCookieNeverComesToNameAPlatformCookie() {
        for (String odd : List.of("\u001crail8-session=v", "\u001frail8-device=v", "\u0085rail8-session=v")) {
            MultiMap head = MultiMap.caseInsensitiveMultiMap().add("cookie", "rail8-session=s; " + odd + " ");
            SharedHttpPort.withoutProof(head);
            assertEquals(odd, head.get("cookie"), "the kept cookie " + escaped(odd));
        }
    }

    private static String escaped(String name) {
        StringBuilder out = new StringBuilder();
        for (char ch : name.toCharArray()) out.append(ch >= ' ' && ch < 0x7f ? String.valueOf(ch) : String.format("\\u%04x", (int) ch));
        return out.toString();
    }
}

package dev.rail8.runtime.config;

import io.vertx.core.json.JsonObject;

import java.util.Base64;
import java.util.List;

/**
 * The tests' own reckoning of an object's {@code etag}: the answer with the paths no token covers taken out by the test, then
 * the SHA-256 of the RFC 8785 JSON of {@code ["rail8 etag v3", answer]}, in base64url without padding. The paths are the top
 * members {@code etag}, {@code run}, {@code stopped}, {@code nodes} and {@code form}, and in each entry of {@code secrets} the
 * members the admin route adds from the secret store's list; a member of the same name deeper in the answer stays.
 */
public final class Answers {

    private static final List<String> TOP = List.of("etag", "run", "stopped", "nodes", "form");
    private static final List<String> SECRET_STATE = List.of("set", "kind", "changedAt", "changedBy", "unreadable");

    private Answers() {}

    /** The {@code etag} that {@code answer} should carry. */
    public static String etag(JsonObject answer) {
        JsonObject covered = answer.copy();
        TOP.forEach(covered::remove);
        if (covered.getValue("secrets") instanceof io.vertx.core.json.JsonArray secrets) {
            for (Object s : secrets) SECRET_STATE.forEach(((JsonObject) s)::remove);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(Jcs.sha256(List.of("rail8 etag v3", covered)));
    }
}

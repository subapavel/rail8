package dev.rail8.runtime.copies;

import dev.rail8.runtime.refusal.RefusalCode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * A refused read or change of a copy: its HTTP status, its code, an English text and the values the text names. Nothing of a
 * refused change is done.
 *
 * @since 0.1
 */
public final class CopyRefused extends Exception {

    private final int status;
    private final RefusalCode code;
    private final Map<String, Object> values;
    private final OptionalLong retryAfter;

    private CopyRefused(int status, RefusalCode code, String text, Map<String, Object> values, OptionalLong retryAfter) {
        super(text, null, false, false);
        this.status = status;
        this.code = Objects.requireNonNull(code, "code");
        this.values = new LinkedHashMap<>(values);
        this.retryAfter = retryAfter;
    }

    CopyRefused(int status, RefusalCode code, String text, Map<String, Object> values) {
        this(status, code, text, values, OptionalLong.empty());
    }

    CopyRefused(int status, RefusalCode code, String text) {
        this(status, code, text, Map.of());
    }

    public int status() {
        return status;
    }

    public RefusalCode code() {
        return code;
    }

    /** The values the text names: strings, numbers or lists of strings. */
    public Map<String, Object> values() {
        return new LinkedHashMap<>(values);
    }

    /** For a 429: the seconds after which a save is taken again. */
    public OptionalLong retryAfter() {
        return retryAfter;
    }

    static CopyRefused off() {
        return new CopyRefused(404, RefusalCode.COPIES_OFF, "this node keeps no working copies (RAIL8_COPIES_DIR is not set)");
    }

    static CopyRefused noCopy(long copy) {
        return new CopyRefused(404, RefusalCode.NO_COPY, "there is no copy " + copy, Map.of("copy", copy));
    }

    static CopyRefused noPackage(String repository) {
        return new CopyRefused(404, RefusalCode.NO_PACKAGE, "there is no package in a repository named " + repository + " that this node can read",
                Map.of("repository", repository));
    }

    static CopyRefused notOwner(long copy) {
        return new CopyRefused(403, RefusalCode.NOT_OWNER, "only its developer changes copy " + copy, Map.of("copy", copy));
    }

    /** 412: what the caller saw of {@code key} (a path, {@code head} or {@code copy}) is not what is there now. */
    static CopyRefused changed(String key, Map<String, Object> now) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("key", key);
        values.putAll(now);
        return new CopyRefused(412, RefusalCode.CHANGED, key + " changed since it was read: read it again", values);
    }

    static CopyRefused tooLarge(long max) {
        return new CopyRefused(413, RefusalCode.TOO_LARGE, "a file of a copy holds at most " + max + " bytes", Map.of("max", max));
    }

    static CopyRefused badPath(String why) {
        return new CopyRefused(422, RefusalCode.BAD_PATH, "the path is refused: " + why);
    }

    static CopyRefused notAFile(String path) {
        return new CopyRefused(422, RefusalCode.NOT_A_FILE, path + " is a link or a submodule, which a copy carries and does not open or change",
                Map.of("path", path));
    }

    static CopyRefused noPath(String path) {
        return new CopyRefused(404, RefusalCode.NO_PATH, "there is no file " + path, Map.of("path", path));
    }

    static CopyRefused noCommit(String commit) {
        return new CopyRefused(404, RefusalCode.NO_COMMIT, "the commit " + commit + " is in the history of neither head nor upstream",
                Map.of("commit", commit));
    }

    static CopyRefused baseGone(String head) {
        return new CopyRefused(409, RefusalCode.BASE_GONE, "this node cannot get the commit " + head + " the copy stands on: pull to go on",
                Map.of("head", head));
    }

    static CopyRefused copyFull(String what, long max) {
        return new CopyRefused(409, RefusalCode.COPY_FULL, "the copy holds the most " + what + " it may (" + max + ")",
                Map.of("limit", what, "max", max));
    }

    static CopyRefused copiesFull(String what, long max) {
        return new CopyRefused(409, RefusalCode.COPIES_FULL, "the copies hold the most " + what + " they may (" + max + ")",
                Map.of("limit", what, "max", max));
    }

    static CopyRefused tooFast(String what, long seconds) {
        return new CopyRefused(429, RefusalCode.TOO_FAST, "saves come faster than " + what + " takes: save again in " + seconds + " s",
                Map.of("limit", what, "seconds", seconds), OptionalLong.of(seconds));
    }

    static CopyRefused busy(String what) {
        return new CopyRefused(503, RefusalCode.BUSY, "the node is busy " + what + "; nothing was done: try again");
    }

    static CopyRefused gitTimedOut() {
        return new CopyRefused(504, RefusalCode.GIT_TIMED_OUT, "git did not answer in time (RAIL8_GIT_TIMEOUT)");
    }

    /** 502 with one fixed text of a few: never the transport's own words. */
    static CopyRefused gitFailed(String text) {
        return new CopyRefused(502, RefusalCode.GIT_FAILED, text);
    }

    static CopyRefused invalid(String field, String text) {
        return new CopyRefused(422, RefusalCode.INVALID, field + ": " + text,
                Map.of("field", field));
    }

    static CopyRefused listingTooLong(int max) {
        return new CopyRefused(422, RefusalCode.LISTING_TOO_LONG, "the package folder holds more than " + max + " entries", Map.of("max", max));
    }
}

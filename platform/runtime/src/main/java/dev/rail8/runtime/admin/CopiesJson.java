package dev.rail8.runtime.admin;

import dev.rail8.runtime.copies.Content;
import dev.rail8.runtime.copies.Contents;
import dev.rail8.runtime.copies.CopyList;
import dev.rail8.runtime.copies.CopyState;
import dev.rail8.runtime.copies.Listing;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.Base64;
import java.util.List;

/** The working copies' answers as the admin API writes them. */
final class CopiesJson {

    private CopiesJson() {}

    /**
     * A copy's state: {@code {id, repository, owner, ownerBlocked, branch, head, upstream, fetchedAt, ahead, behind, bytes, idle,
     * touchedAt, handed, changes, kept}}, {@code behind} null where it cannot be counted, {@code handed} {@code {from, by, at}} or null.
     */
    static JsonObject state(CopyState state) {
        return head(state).put("changes", changes(state.changes(), true)).put("kept", changes(state.kept(), false));
    }

    /**
     * A list: {@code {copies, truncated}}, each copy its state without {@code changes} and {@code kept} and with {@code changed}, its
     * number of changed paths; with {@code paths}, each also with {@code changes} and {@code kept} without tags.
     */
    static JsonObject list(CopyList list, boolean paths) {
        JsonArray copies = new JsonArray();
        for (CopyList.Item item : list.copies()) {
            JsonObject copy = head(item.state()).put("changed", item.changed());
            if (paths) copy.put("changes", changes(item.state().changes(), false)).put("kept", changes(item.state().kept(), false));
            copies.add(copy);
        }
        return new JsonObject().put("copies", copies).put("truncated", list.truncated());
    }

    /** A listing: {@code {entries: [{path, kind, tag, size}], truncated}}, {@code kind} and {@code tag} null for no entry. */
    static JsonObject listing(Listing listing) {
        JsonArray entries = new JsonArray();
        for (Listing.Entry e : listing.entries()) {
            entries.add(new JsonObject().put("path", e.path()).put("kind", e.kind().map(Listing.Kind::id).orElse(null))
                    .put("tag", e.tag().orElse(null)).put("size", e.size()));
        }
        return new JsonObject().put("entries", entries).put("truncated", listing.truncated());
    }

    /** One file: {@code {path, tag, size, text}}, or {@code base64} in place of {@code text} when the bytes are not UTF-8. */
    static JsonObject file(String path, Content content) {
        return content(new JsonObject().put("path", path).put("tag", content.tag()).put("size", content.size()), content);
    }

    /** A bulk read: {@code {files: [{path, tag, text or base64}], rest: [path]}}. */
    static JsonObject contents(Contents contents) {
        JsonArray files = new JsonArray();
        for (Contents.File f : contents.files()) files.add(content(new JsonObject().put("path", f.path()).put("tag", f.content().tag()), f.content()));
        return new JsonObject().put("files", files).put("rest", new JsonArray(contents.rest()));
    }

    private static JsonObject head(CopyState s) {
        return new JsonObject().put("id", s.id()).put("repository", s.repository()).put("owner", s.owner()).put("ownerBlocked", s.ownerBlocked())
                .put("branch", s.branch()).put("head", s.head()).put("upstream", s.upstream()).put("fetchedAt", s.fetchedAt().toString())
                .put("ahead", s.ahead()).put("behind", s.behind().isPresent() ? s.behind().getAsInt() : null).put("bytes", s.bytes())
                .put("idle", s.idle()).put("touchedAt", s.touchedAt().toString())
                .put("handed", s.handed().map(h -> new JsonObject().put("from", h.from()).put("by", h.by()).put("at", h.at().toString())).orElse(null));
    }

    /** Changed paths: {@code [{path, change, tag, size}]} with {@code tags}, else {@code [{path, change}]}. */
    private static JsonArray changes(List<CopyState.FileChange> changes, boolean tags) {
        JsonArray all = new JsonArray();
        for (CopyState.FileChange c : changes) {
            JsonObject change = new JsonObject().put("path", c.path()).put("change", c.change().id());
            if (tags) change.put("tag", c.tag().orElse(null)).put("size", c.size());
            all.add(change);
        }
        return all;
    }

    private static JsonObject content(JsonObject into, Content content) {
        return content.text().map(text -> into.put("text", text))
                .orElseGet(() -> into.put("base64", Base64.getEncoder().encodeToString(content.bytes())));
    }
}

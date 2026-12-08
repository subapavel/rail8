package dev.rail8.runtime.admin;

import dev.rail8.runtime.copies.Changed;
import dev.rail8.runtime.copies.Content;
import dev.rail8.runtime.copies.Contents;
import dev.rail8.runtime.copies.CopiesLimits;
import dev.rail8.runtime.copies.CopyList;
import dev.rail8.runtime.copies.CopyState;
import dev.rail8.runtime.copies.FileRead;
import dev.rail8.runtime.copies.Listing;
import dev.rail8.runtime.copies.PoolState;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.Base64;
import java.util.List;
import java.util.Optional;

/** The working copies' answers as the admin API writes them. */
final class CopiesJson {

    private CopiesJson() {}

    /**
     * A copy's state: {@code {id, repository, owner, ownerBlocked, branch, head, upstream, fetchedAt, rev, behind, bytes, idle,
     * touchedAt, handed, changes}}, {@code behind} null where it cannot be counted, {@code handed} {@code {from, by, at}} or null.
     */
    static JsonObject state(CopyState state) {
        return head(state).put("changes", changes(state.changes(), true));
    }

    /**
     * A page of the list: {@code {copies, next, sums: {repositories: {name: bytes}, bytes, copies}, caps}}, each copy its state
     * without {@code changes} and with {@code changed}, its number of changed paths; with {@code paths}, each also with
     * {@code changes} without tags. {@code next} is null on the last page. The caps' {@code repositoryBytes} is null: no
     * repository has a budget of its own.
     */
    static JsonObject list(CopyList list, boolean paths) {
        JsonArray copies = new JsonArray();
        for (CopyList.Item item : list.copies()) {
            JsonObject copy = head(item.state()).put("changed", item.changed());
            if (paths) copy.put("changes", changes(item.state().changes(), false));
            copies.add(copy);
        }
        JsonObject repositories = new JsonObject();
        list.bytesByRepository().forEach(repositories::put);
        return new JsonObject().put("copies", copies).put("next", list.next().orElse(null))
                .put("sums", new JsonObject().put("repositories", repositories).put("bytes", list.bytes()).put("copies", list.count()))
                .put("caps", caps(list.caps()));
    }

    /** A listing: {@code {entries: [{path, kind, tag, size}], next, at, commit}}, {@code kind} and {@code tag} null for no entry. */
    static JsonObject listing(Listing listing) {
        JsonArray entries = new JsonArray();
        for (Listing.Entry e : listing.entries()) {
            entries.add(new JsonObject().put("path", e.path()).put("kind", e.kind().map(Listing.Kind::id).orElse(null))
                    .put("tag", e.tag().orElse(null)).put("size", e.size()));
        }
        return new JsonObject().put("entries", entries).put("next", listing.next().orElse(null)).put("at", listing.at()).put("commit", listing.commit());
    }

    /** One file: {@code {path, tag, size, at, commit, text or base64}}. */
    static JsonObject file(FileRead read) {
        Content content = read.content();
        return content(new JsonObject().put("path", read.path()).put("tag", content.tag()).put("size", content.size()).put("at", read.at())
                .put("commit", read.commit()), content);
    }

    /** A bulk read: {@code {files: [{path, tag, text or base64}], rest: [path], at, commit}}. */
    static JsonObject contents(Contents contents) {
        JsonArray files = new JsonArray();
        for (Contents.File f : contents.files()) files.add(content(new JsonObject().put("path", f.path()).put("tag", f.content().tag()), f.content()));
        return new JsonObject().put("files", files).put("rest", new JsonArray(contents.rest())).put("at", contents.at()).put("commit", contents.commit());
    }

    /** A save: {@code {tag, rev, changed, bytes}}, {@code tag} null for no file. */
    static JsonObject saved(Changed.Saved saved) {
        return new JsonObject().put("tag", saved.tag().orElse(null)).put("rev", saved.rev()).put("changed", saved.changed()).put("bytes", saved.bytes());
    }

    /**
     * The pool: {@code {pool, node: {base, folder}, caps}}, {@code pool} null while nobody set it, else {@code {state, base, folder,
     * branch, setBy, setAt, copies, bytes, minute: {from, bytes}, hour: {from, bytes}}}.
     */
    static JsonObject pool(PoolState state) {
        JsonObject pool = state.pool().map(p -> new JsonObject().put("state", p.state().id()).put("base", p.base()).put("folder", p.folder())
                .put("branch", p.branch()).put("setBy", p.setBy()).put("setAt", p.setAt().toString()).put("copies", p.copies()).put("bytes", p.bytes())
                .put("minute", new JsonObject().put("from", p.minuteFrom().toString()).put("bytes", p.minuteBytes()))
                .put("hour", new JsonObject().put("from", p.hourFrom().toString()).put("bytes", p.hourBytes()))).orElse(null);
        return new JsonObject().put("pool", pool).put("node", new JsonObject().put("base", state.nodeBase()).put("folder", state.nodeFolder()))
                .put("caps", caps(state.caps()));
    }

    private static JsonObject caps(CopiesLimits caps) {
        return new JsonObject().put("copiesOfPerson", caps.copiesOfPerson()).put("copiesOfPool", caps.copiesOfPool())
                .put("changedPaths", caps.changedPaths()).put("copyBytes", caps.copyBytes()).put("poolBytes", caps.poolBytes())
                .put("repositoryBytes", null).put("savesPerMinute", caps.savesPerMinute()).put("bytesPerMinute", caps.bytesPerMinute())
                .put("poolBytesPerMinute", caps.poolBytesPerMinute()).put("poolBytesPerHour", caps.poolBytesPerHour());
    }

    private static JsonObject head(CopyState s) {
        return new JsonObject().put("id", s.id()).put("repository", s.repository()).put("owner", s.owner()).put("ownerBlocked", s.ownerBlocked())
                .put("branch", s.branch()).put("head", s.head()).put("upstream", s.upstream()).put("fetchedAt", s.fetchedAt().toString())
                .put("rev", s.rev()).put("behind", s.behind().isPresent() ? s.behind().getAsInt() : null).put("bytes", s.bytes())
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

    /**
     * {@code text} when the bytes are UTF-8 and their JSON form is no longer than their base64, else {@code base64}: a file's part
     * of an answer is never more than its base64.
     */
    private static JsonObject content(JsonObject into, Content content) {
        Optional<String> text = content.text().filter(t -> escaped(t) <= (content.size() + 2) / 3 * 4);
        return text.map(t -> into.put("text", t)).orElseGet(() -> into.put("base64", Base64.getEncoder().encodeToString(content.bytes())));
    }

    /** The bytes of {@code text} as a JSON string's content, written as UTF-8. */
    static long escaped(String text) {
        long bytes = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\' || c == '\n' || c == '\r' || c == '\t' || c == '\b' || c == '\f') bytes += 2;
            else if (c < 0x20) bytes += 6;
            else if (c < 0x80) bytes += 1;
            else if (c < 0x800) bytes += 2;
            else if (Character.isSurrogate(c)) bytes += 2;
            else bytes += 3;
        }
        return bytes;
    }
}

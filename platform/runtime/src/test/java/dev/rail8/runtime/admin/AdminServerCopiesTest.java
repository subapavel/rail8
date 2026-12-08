package dev.rail8.runtime.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.rail8.runtime.copies.Changed;
import dev.rail8.runtime.copies.Content;
import dev.rail8.runtime.copies.Contents;
import dev.rail8.runtime.copies.CopiesLimits;
import dev.rail8.runtime.copies.CopiesStub;
import dev.rail8.runtime.copies.CopyList;
import dev.rail8.runtime.copies.CopyRefused;
import dev.rail8.runtime.copies.CopyState;
import dev.rail8.runtime.copies.FileRead;
import dev.rail8.runtime.copies.Listing;
import dev.rail8.runtime.copies.PoolState;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The routes of {@code /admin/copies} over a stub of the copies' seam: what each route asks the seam from its query and body,
 * the answers' JSON and statuses, the refusals' bodies and headers, the bodies' limits, and the copies in {@code /health}.
 */
class AdminServerCopiesTest extends AdminAccessFixture {

    static final String COMMIT = "a".repeat(40);
    final CopiesStub stub = new CopiesStub();
    String root;
    String developer;

    {
        copies = Optional.of(stub);
    }

    @BeforeEach
    void people() {
        root = root();
        developer = changed("dev", person(root, "dev", "developer"));
        stub.asked.clear();
    }

    Answer call(String bearer, String method, String path, JsonObject body) {
        return send(key, method, path, Optional.of(bearer), body == null ? null : body.encode());
    }

    @Test
    void opensACopyAnswering201ForANewOneAnd200ForTheOneThereIs() {
        stub.answer.set(new Changed(Optional.of(CopiesStub.state(7, 0, List.of())), true, Optional.empty()));
        Answer made = call(developer, "POST", "/admin/copies", new JsonObject().put("repository", "orders"));
        assertEquals(201, made.status(), made.body());
        assertEquals(7, made.json().getLong("id"));
        assertEquals(0, made.json().getLong("rev"));
        assertEquals(List.of("dev: Open[repository=orders]"), stub.asked);

        stub.answer.set(new Changed(Optional.of(CopiesStub.state(7, 3, List.of())), false, Optional.empty()));
        assertEquals(200, call(developer, "POST", "/admin/copies", new JsonObject().put("repository", "orders")).status());
        assertEquals(400, call(developer, "POST", "/admin/copies", new JsonObject().put("repository", 1)).status());
    }

    @Test
    void listsWithTheCursorTheSumsAndTheCaps() {
        stub.answer.set(new CopyList(List.of(new CopyList.Item(CopiesStub.state(7, 2, List.of()), 0)), Optional.of("next-page"), Map.of("orders", 5L),
                5, 1, CopiesLimits.defaults(CopiesLimits.DEFAULT_POOL_BYTES)));
        Answer list = call(root, "GET", "/admin/copies?repository=orders&after=page-2", null);
        assertEquals(200, list.status(), list.body());
        JsonObject body = list.json();
        assertEquals("next-page", body.getString("next"));
        assertEquals(new JsonObject().put("repositories", new JsonObject().put("orders", 5)).put("bytes", 5).put("copies", 1), body.getJsonObject("sums"));
        assertTrue(body.getJsonObject("caps").containsKey("repositoryBytes"));
        assertEquals(null, body.getJsonObject("caps").getValue("repositoryBytes"), "no repository has a budget of its own");
        assertEquals(2, body.getJsonArray("copies").getJsonObject(0).getLong("rev"));
        assertEquals(List.of("root: All[repository=Optional[orders], owner=Optional.empty, after=Optional[page-2]]"), stub.asked);
    }

    @Test
    void readsFilesAFileAndManyAtARevision() {
        stub.answer.set(new Listing(List.of(new Listing.Entry("a.yaml", Optional.of(Listing.Kind.FILE), Optional.of(COMMIT), 3)), Optional.of("c2"), 4,
                COMMIT));
        Answer files = call(developer, "GET", "/admin/copies/7/files?rev=work&against=head&at=4&after=c1", null);
        assertEquals(200, files.status(), files.body());
        assertEquals(new JsonObject().put("entries", new JsonArray().add(new JsonObject().put("path", "a.yaml").put("kind", "file").put("tag", COMMIT)
                .put("size", 3))).put("next", "c2").put("at", 4).put("commit", COMMIT), files.json());

        stub.answer.set(new FileRead("a.yaml", content("a: 1\n"), 4, COMMIT));
        Answer file = call(developer, "GET", "/admin/copies/7/file?path=a.yaml&rev=" + COMMIT, null);
        assertEquals("a: 1\n", file.json().getString("text"));
        assertEquals(4, file.json().getLong("at"));
        assertEquals(400, call(developer, "GET", "/admin/copies/7/file", null).status());
        assertEquals(400, call(developer, "GET", "/admin/copies/7/file?path=a.yaml&at=x", null).status());

        stub.answer.set(new Contents(List.of(new Contents.File("a.yaml", content("\u0000\u0001\u0002"))), List.of("b.yaml"), 4, COMMIT));
        Answer read = call(developer, "POST", "/admin/copies/7/read", new JsonObject().put("rev", "work").put("paths", new JsonArray().add("a.yaml").add("b.yaml"))
                .put("at", 4));
        assertEquals(200, read.status(), read.body());
        assertEquals(Base64.getEncoder().encodeToString(new byte[] {0, 1, 2}), read.json().getJsonArray("files").getJsonObject(0).getString("base64"),
                "a text whose escaped form is longer than its base64 goes as base64");
        assertEquals(new JsonArray().add("b.yaml"), read.json().getJsonArray("rest"));
        assertEquals(List.of("dev: Files[copy=7, rev=Work[], against=Optional[Head[]], at=OptionalLong[4], after=Optional[c1]]",
                "dev: File[copy=7, rev=At[commit=" + COMMIT + "], path=a.yaml, at=OptionalLong.empty]",
                "dev: Texts[copy=7, rev=Work[], paths=[a.yaml, b.yaml], at=OptionalLong[4]]"), stub.asked);
    }

    @Test
    void savesTextBase64OrADeletionAndAnswersTheRevision() {
        stub.answer.set(new Changed(Optional.empty(), false, Optional.of(new Changed.Saved(Optional.of(COMMIT), 9, 1, 5))));
        Answer text = call(developer, "POST", "/admin/copies/7/-/save", new JsonObject().put("path", "a.yaml").put("seen", null).put("text", "hello"));
        assertEquals(200, text.status(), text.body());
        assertEquals(new JsonObject().put("tag", COMMIT).put("rev", 9).put("changed", 1).put("bytes", 5), text.json());
        call(developer, "POST", "/admin/copies/7/-/save", new JsonObject().put("path", "a.yaml").put("seen", COMMIT)
                .put("base64", Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8))));
        call(developer, "POST", "/admin/copies/7/-/save", new JsonObject().put("path", "a.yaml").put("seen", COMMIT).put("delete", true));
        assertEquals(3, stub.asked.size());
        assertTrue(stub.asked.get(2).contains("content=Optional.empty"), stub.asked.get(2));

        for (JsonObject bad : List.of(new JsonObject().put("path", "a.yaml").put("seen", null).put("text", "x").put("delete", true),
                new JsonObject().put("path", "a.yaml").put("text", "x"), new JsonObject().put("path", "a.yaml").put("seen", null).put("delete", false),
                new JsonObject().put("path", "a.yaml").put("seen", null).put("base64", "**"))) {
            assertEquals(400, call(developer, "POST", "/admin/copies/7/-/save", bad).status(), bad.encode());
        }
        Answer large = call(developer, "POST", "/admin/copies/7/-/save", new JsonObject().put("path", "a.yaml").put("seen", null)
                .put("text", "x".repeat((1 << 20) + 1)));
        assertEquals(413, large.status(), large.body());
        Answer tooLarge = call(developer, "POST", "/admin/copies/7/-/save", new JsonObject().put("path", "a.yaml").put("seen", null)
                .put("base64", "x".repeat(1536 * 1024)));
        assertEquals(413, tooLarge.status());
    }

    @Test
    void answersARefusalWithItsCodeItsRetryAfterAndForARemovalTheCopyAsItIs() {
        stub.refusal.set(CopiesStub.tooFast(12));
        Answer fast = call(developer, "POST", "/admin/copies/7/-/save", new JsonObject().put("path", "a.yaml").put("seen", null).put("text", "x"));
        assertEquals(429, fast.status());
        assertEquals("too-fast", fast.code());
        assertEquals("12", fast.headers().firstValue("retry-after").orElseThrow());

        stub.refusal.set(CopiesStub.copyChanged(CopiesStub.state(7, 5, List.of(new CopyState.FileChange("a.yaml", CopyState.How.ADDED,
                Optional.of(COMMIT), 1)))));
        Answer stale = call(developer, "POST", "/admin/copies/7/-/remove", new JsonObject().put("owner", "dev").put("rev", 4));
        assertEquals(412, stale.status());
        assertEquals(5, stale.json().getJsonObject("values").getLong("rev"));
        assertEquals(5, stale.json().getJsonObject("state").getLong("rev"));
        assertEquals(1, stale.json().getJsonObject("state").getJsonArray("changes").size());

        stub.answer.set(new Changed(Optional.empty(), false, Optional.empty()));
        assertEquals(204, call(developer, "POST", "/admin/copies/7/-/remove", new JsonObject().put("owner", "dev").put("rev", 5)).status());
        assertEquals(400, call(developer, "POST", "/admin/copies/7/-/remove", new JsonObject().put("owner", "dev").put("rev", 5.5)).status());
        assertEquals("no-copy", call(developer, "GET", "/admin/copies/seven", null).code());

        stub.refusal.set(CopyRefused.originDiffers("file:///other", ""));
        assertEquals("origin-differs", call(developer, "GET", "/admin/copies/7", null).code());
    }

    @Test
    void discardsWhatTheCallerSaw() {
        stub.answer.set(new Changed(Optional.of(CopiesStub.state(7, 6, List.of())), false, Optional.empty()));
        Answer discarded = call(developer, "POST", "/admin/copies/7/-/discard", new JsonObject().put("head", COMMIT)
                .put("paths", new JsonArray().add(new JsonObject().put("path", "a.yaml").put("tag", null))));
        assertEquals(200, discarded.status(), discarded.body());
        assertEquals("dev: Discard[copy=7, head=" + COMMIT + ", paths=[SeenPath[path=a.yaml, tag=Optional.empty]]]", stub.asked.getFirst());
        assertEquals(400, call(developer, "POST", "/admin/copies/7/-/discard", new JsonObject().put("head", COMMIT)
                .put("paths", new JsonArray().add(new JsonObject().put("path", "a.yaml")))).status());
    }

    @Test
    void anAdministratorSetsThePoolAndEveryCopiesReaderSeesIt() {
        Instant at = Instant.parse("2026-12-08T08:00:00Z");
        stub.answer.set(new PoolState(Optional.of(new PoolState.Pool(PoolState.State.OPEN, "file:///repos", "", "refs/heads/main", "root", at, 0, 0, at,
                0, at, 0)), "file:///repos", "", CopiesLimits.defaults(CopiesLimits.DEFAULT_POOL_BYTES)));
        JsonObject setting = new JsonObject().put("state", "open").put("base", "file:///repos").put("folder", "").put("branch", "refs/heads/main");

        Answer set = call(root, "POST", "/admin/copies/-/pool", setting);
        assertEquals(200, set.status(), set.body());
        assertEquals("open", set.json().getJsonObject("pool").getString("state"));
        assertEquals("file:///repos", set.json().getJsonObject("node").getString("base"));
        assertEquals(List.of("root: Setting[state=OPEN, base=file:///repos, folder=, branch=refs/heads/main]"), stub.asked);
        assertEquals(403, call(developer, "POST", "/admin/copies/-/pool", setting).status());
        assertEquals(400, call(root, "POST", "/admin/copies/-/pool", setting.copy().put("state", "ajar")).status());
        assertEquals(200, call(developer, "GET", "/admin/copies/-/pool", null).status());
    }

    @Test
    void anAnswerPastTheBudgetIsBusyAndHealthShowsTheCopies() {
        stub.answer.set(new Listing(List.of(new Listing.Entry("x".repeat(33 << 20), Optional.empty(), Optional.empty(), 0)), Optional.empty(), 1, COMMIT));
        Answer busy = call(developer, "GET", "/admin/copies/7/files", null);
        assertEquals(503, busy.status());
        assertEquals("busy", busy.code());
        stub.answer.set(CopiesStub.state(7, 0, List.of()));
        assertEquals(200, call(developer, "GET", "/admin/copies/7", null).status(), "the budget took back what the refused answer held");

        assertEquals("OPEN", send(key, "GET", "/health", Optional.empty(), null).json().getJsonObject("copies").getString("state"));
        stub.standing = dev.rail8.runtime.copies.Copies.Standing.ORIGIN_DIFFERS;
        assertEquals("ORIGIN_DIFFERS", send(key, "GET", "/health", Optional.empty(), null).json().getJsonObject("copies").getString("state"));
    }

    @Test
    void aTokenReadsNoCopy() {
        String token = token(developer, "ci");
        assertEquals("session-required", call(token, "GET", "/admin/copies", null).code());
        assertEquals("session-required", call(token, "POST", "/admin/copies", new JsonObject().put("repository", "orders")).code());
        assertEquals(List.of(), stub.asked);
    }

    private static Content content(String text) {
        try {
            return Content.of(text.getBytes(StandardCharsets.UTF_8));
        } catch (CopyRefused refused) {
            throw new IllegalStateException(refused);
        }
    }
}

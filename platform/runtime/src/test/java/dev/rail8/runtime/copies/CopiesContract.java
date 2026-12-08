package dev.rail8.runtime.copies;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.rail8.runtime.access.AccessRefused;
import dev.rail8.runtime.access.Caller;
import dev.rail8.runtime.access.Kind;
import dev.rail8.runtime.access.Role;
import dev.rail8.runtime.access.Via;
import dev.rail8.runtime.git.CopiesCache;
import dev.rail8.runtime.git.GitSettings;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/**
 * What every keeper of the copies' rows answers, on two nodes that share the rows and each keep an object cache of their own,
 * over a git host of bare repositories under a {@code file://} base: open, state, files, file, the bulk read, save, discard,
 * remove, the list; the order of refusals, the path rules, a file and a folder of one name, and each limit at its edge. Each save
 * and discard plays the same story through git's porcelain on a folder and compares the ids.
 */
abstract class CopiesContract {

    static final Instant T0 = Instant.parse("2026-12-08T08:00:00Z");
    static final String REMOTE = "203.0.113.7";
    static final String MAIN = "refs/heads/main";
    static final String PACKAGE = "name: orders\n";
    static final String FLOW = "flow: in\n";

    @TempDir
    Path temp;

    final FakeClock clock = FakeClock.at(T0);
    final FakeTimer timer = new FakeTimer(clock);
    final List<RowCopies> made = new ArrayList<>();
    GitHost host;
    Caller alice;
    Caller bob;
    Caller carol;
    Caller olga;
    Caller aliceToken;
    String first;

    /** The rows both nodes share, emptied before each case. */
    abstract CopyRows rows();

    /** A new person's id, named {@code name}. */
    abstract long person(String name);

    /** The audit rows, oldest first, as {@code {action, subject, actor, detail}}. */
    abstract List<JsonObject> audit();

    /** Empties the rows before a case, ahead of everything the case makes. */
    void empty() {
    }

    @BeforeEach
    void host() {
        empty();
        host = new GitHost(temp);
        first = host.commitTexts("orders", "main", Map.of("package.yaml", PACKAGE, "flows/in.yaml", FLOW, "maps/a.json", "{}\n"));
        long a = person("alice");
        alice = new Caller(OptionalLong.of(a), "alice", Kind.PERSON, Set.of(Role.DEVELOPER), Via.SESSION, Optional.of("s-alice"), false);
        aliceToken = new Caller(OptionalLong.of(a), "alice", Kind.PERSON, Set.of(Role.DEVELOPER), Via.TOKEN, Optional.of("t-alice"), false);
        long b = person("bob");
        bob = new Caller(OptionalLong.of(b), "bob", Kind.PERSON, Set.of(Role.DEVELOPER), Via.SESSION, Optional.of("s-bob"), false);
        long c = person("carol");
        carol = new Caller(OptionalLong.of(c), "carol", Kind.PERSON, Set.of(Role.ADMINISTRATOR), Via.SESSION, Optional.of("s-carol"), false);
        long o = person("olga");
        olga = new Caller(OptionalLong.of(o), "olga", Kind.PERSON, Set.of(Role.OPERATOR), Via.SESSION, Optional.of("s-olga"), false);
    }

    @AfterEach
    void close() {
        made.forEach(RowCopies::close);
    }

    // --- nodes

    static CopiesLimits limits() {
        return CopiesLimits.defaults(CopiesLimits.DEFAULT_POOL_BYTES);
    }

    RowCopies node(String name, CopiesLimits limits, Optional<String> branch, String folder) {
        GitSettings settings = new GitSettings(host.base(), folder, Optional.empty(), GitSettings.TIMEOUT_DEFAULT, GitSettings.MAX_BYTES_DEFAULT);
        CopiesCache cache = new CopiesCache(settings, temp.resolve("node-" + name), 1L << 30, clock, timer, Optional::empty);
        RowCopies node = new RowCopies(rows(), cache, branch, limits, clock, timer);
        made.add(node);
        return node;
    }

    RowCopies node(String name, CopiesLimits limits) {
        return node(name, limits, Optional.of(MAIN), "");
    }

    RowCopies node(String name) {
        return node(name, limits());
    }

    // --- helpers

    static Content content(String text) throws CopyRefused {
        return Content.of(text.getBytes(StandardCharsets.UTF_8));
    }

    static String id(String text) {
        return CopiesCache.blobId(text.getBytes(StandardCharsets.UTF_8));
    }

    static long open(Copies node, Caller caller, String repository) throws CopyRefused {
        return node.change(caller, REMOTE, new Change.Open(repository)).state().orElseThrow().id();
    }

    static Changed.Saved save(Copies node, Caller caller, long copy, String path, Optional<String> seen, Optional<String> text) throws CopyRefused {
        Optional<Content> content = text.isEmpty() ? Optional.empty() : Optional.of(content(text.get()));
        return node.change(caller, REMOTE, new Change.Save(copy, path, seen, content)).saved().orElseThrow();
    }

    static Changed.Saved write(Copies node, Caller caller, long copy, String path, Optional<String> seen, String text) throws CopyRefused {
        return save(node, caller, copy, path, seen, Optional.of(text));
    }

    static String text(Copies node, Caller caller, long copy, Rev rev, String path) throws CopyRefused {
        return node.read(caller, new Query.File(copy, rev, path)).text().orElseThrow();
    }

    static Map<String, String> work(Copies node, Caller caller, long copy) throws CopyRefused {
        return listed(node.read(caller, new Query.Files(copy, new Rev.Work(), Optional.empty())));
    }

    static Map<String, String> listed(Listing listing) {
        Map<String, String> ids = new TreeMap<>();
        listing.entries().forEach(e -> ids.put(e.path(), e.tag().orElse("")));
        return ids;
    }

    static CopyRefused refused(int status, String code, Executable call) {
        CopyRefused refused = assertThrows(CopyRefused.class, call);
        assertEquals(code, refused.code().code(), refused.getMessage());
        assertEquals(status, refused.status(), refused.getMessage());
        return refused;
    }

    static void forbidden(String code, Executable call) {
        AccessRefused refused = assertThrows(AccessRefused.class, call);
        assertEquals(code, refused.code().code());
    }

    static Map<String, Optional<String>> story(Object... pathsAndTexts) {
        Map<String, Optional<String>> story = new LinkedHashMap<>();
        for (int i = 0; i < pathsAndTexts.length; i += 2) story.put((String) pathsAndTexts[i], Optional.ofNullable((String) pathsAndTexts[i + 1]));
        return story;
    }

    // --- open

    @Test
    void opensACopyOnTheBranchTipAndAnswersTheSameCopyAgain() throws Exception {
        RowCopies a = node("a");

        Changed opened = a.change(alice, REMOTE, new Change.Open("orders"));
        CopyState state = opened.state().orElseThrow();
        assertTrue(opened.created());
        assertEquals("orders", state.repository());
        assertEquals("alice", state.owner());
        assertEquals(MAIN, state.branch());
        assertEquals(first, state.head());
        assertEquals(first, state.upstream());
        assertEquals(java.util.OptionalInt.of(0), state.behind());
        assertEquals(List.of(), state.changes());
        assertEquals(0, state.bytes());

        Changed again = node("b").change(alice, REMOTE, new Change.Open("orders"));
        assertFalse(again.created());
        assertEquals(state.id(), again.state().orElseThrow().id());

        List<JsonObject> rows = audit();
        assertEquals(1, rows.size());
        assertEquals("copy.open", rows.get(0).getString("action"));
        assertEquals("copy/" + state.id(), rows.get(0).getString("subject"));
        assertEquals("alice", rows.get(0).getString("actor"));
        assertEquals(new JsonObject().put("repository", "orders").put("branch", MAIN).put("head", first).put("remote", REMOTE),
                rows.get(0).getJsonObject("detail"));
    }

    @Test
    void opensOnTheBranchTheNodeIsGivenOrTheOneHeadNames() throws Exception {
        String release = host.commitTexts("orders", "release", Map.of("package.yaml", PACKAGE + "release: true\n"));

        long copy = open(node("a", limits(), Optional.of("refs/heads/release"), ""), alice, "orders");
        CopyState state = node("b").read(alice, new Query.State(copy));
        assertEquals("refs/heads/release", state.branch());
        assertEquals(release, state.head());

        CopyState byHead = node("c", limits(), Optional.empty(), "").change(bob, REMOTE, new Change.Open("orders")).state().orElseThrow();
        assertEquals(MAIN, byHead.branch());
        assertEquals(first, byHead.head());
    }

    @Test
    void refusesWhatHoldsNoPackageAndLeavesNothingOnTheNode() throws Exception {
        host.commitTexts("notes", "main", Map.of("README.md", "no package\n"));
        RowCopies a = node("a");

        refused(404, "no-package", () -> a.change(alice, REMOTE, new Change.Open("missing")));
        refused(404, "no-package", () -> a.change(alice, REMOTE, new Change.Open("notes")));
        refused(422, "invalid", () -> a.change(alice, REMOTE, new Change.Open("../orders")));
        assertFalse(Files.exists(temp.resolve("node-a").resolve("notes.git")), "the cache keeps nothing of a repository that holds no package");
        assertFalse(Files.exists(temp.resolve("node-a").resolve("missing.git")));
        refused(404, "no-package", () -> node("p", limits(), Optional.of(MAIN), "pkg").change(alice, REMOTE, new Change.Open("orders")));
        assertEquals(List.of(), audit());
    }

    @Test
    void readsBelowThePackageFolderOnly() throws Exception {
        String commit = host.commitTexts("nested", "main", Map.of("pkg/package.yaml", PACKAGE, "pkg/flows/in.yaml", FLOW, "README.md", "outside\n"));
        RowCopies a = node("a", limits(), Optional.of(MAIN), "pkg");
        long copy = open(a, alice, "nested");

        assertEquals(Map.of("package.yaml", id(PACKAGE), "flows/in.yaml", id(FLOW)), work(a, alice, copy));
        refused(404, "no-path", () -> a.read(alice, new Query.File(copy, new Rev.Work(), "README.md")));
        write(a, alice, copy, "flows/out.yaml", Optional.empty(), "flow: out\n");
        assertEquals(host.indexAfter("nested", commit, "pkg", story("flows/out.yaml", "flow: out\n")), work(a, alice, copy));
    }

    // --- save, read, discard: the stories through git's porcelain

    @Test
    void savesAndDiscardsAsGitWouldHaveIt() throws Exception {
        RowCopies a = node("a");
        RowCopies b = node("b");
        long copy = open(a, alice, "orders");
        Map<String, Optional<String>> story = story("flows/in.yaml", "flow: changed\n", "flows/new/out.yaml", "flow: out\n", "maps/a.json", null,
                "package.yaml", PACKAGE + "version: 2\n");

        write(a, alice, copy, "flows/in.yaml", Optional.of(id(FLOW)), "flow: changed\n");
        write(b, alice, copy, "flows/new/out.yaml", Optional.empty(), "flow: out\n");
        save(a, alice, copy, "maps/a.json", Optional.of(id("{}\n")), Optional.empty());
        Changed.Saved last = write(b, alice, copy, "package.yaml", Optional.of(id(PACKAGE)), PACKAGE + "version: 2\n");

        assertEquals(host.indexAfter("orders", first, "", story), work(a, alice, copy));
        assertEquals(host.indexAfter("orders", first, "", story), work(b, bob, copy));
        assertEquals(new Changed.Saved(Optional.of(id(PACKAGE + "version: 2\n")), 4, last.bytes()), last);
        CopyState state = b.read(bob, new Query.State(copy));
        assertEquals(Map.of("flows/in.yaml", CopyState.How.MODIFIED, "flows/new/out.yaml", CopyState.How.ADDED, "maps/a.json", CopyState.How.DELETED,
                "package.yaml", CopyState.How.MODIFIED), state.changes().stream().collect(Collectors.toMap(CopyState.FileChange::path, CopyState.FileChange::change)));
        assertEquals("flow: changed\n", text(b, bob, copy, new Rev.Work(), "flows/in.yaml"));
        assertEquals(FLOW, text(b, bob, copy, new Rev.Head(), "flows/in.yaml"));
        assertEquals(FLOW, text(b, bob, copy, new Rev.At(first), "flows/in.yaml"));
        refused(404, "no-path", () -> b.read(bob, new Query.File(copy, new Rev.Work(), "maps/a.json")));
        long bytes = "flow: changed\n".length() + "flow: out\n".length() + (PACKAGE + "version: 2\n").length();
        assertEquals(bytes, state.bytes());

        Changed discarded = b.change(alice, REMOTE, new Change.Discard(copy, first, List.of(new SeenPath("maps/a.json", Optional.empty()),
                new SeenPath("flows/in.yaml", Optional.of(id("flow: changed\n"))), new SeenPath("flows/unchanged.yaml", Optional.empty()))));
        Map<String, Optional<String>> kept = story("flows/new/out.yaml", "flow: out\n", "package.yaml", PACKAGE + "version: 2\n");
        assertEquals(host.indexAfter("orders", first, "", kept), work(a, alice, copy));
        assertEquals(2, discarded.state().orElseThrow().changes().size());
        assertEquals(bytes - "flow: changed\n".length(), discarded.state().orElseThrow().bytes());
    }

    @Test
    void aSaveBackToHeadsContentLeavesNoChange() throws Exception {
        RowCopies a = node("a");
        long copy = open(a, alice, "orders");

        write(a, alice, copy, "flows/in.yaml", Optional.of(id(FLOW)), "flow: changed\n");
        Changed.Saved back = write(a, alice, copy, "flows/in.yaml", Optional.of(id("flow: changed\n")), FLOW);
        assertEquals(new Changed.Saved(Optional.of(id(FLOW)), 0, 0), back);
        write(a, alice, copy, "flows/new.yaml", Optional.empty(), "x\n");
        Changed.Saved gone = save(a, alice, copy, "flows/new.yaml", Optional.of(id("x\n")), Optional.empty());
        assertEquals(new Changed.Saved(Optional.empty(), 0, 0), gone);
        assertEquals(List.of(), a.read(alice, new Query.State(copy)).changes());
        assertEquals(host.indexAfter("orders", first, "", Map.of()), work(a, alice, copy));
    }

    @Test
    void twoSavesThatSawTheSameTagGiveOne412() throws Exception {
        RowCopies a = node("a");
        RowCopies b = node("b");
        long copy = open(a, alice, "orders");

        write(a, alice, copy, "flows/in.yaml", Optional.of(id(FLOW)), "flow: first\n");
        CopyRefused second = refused(412, "changed", () -> write(b, alice, copy, "flows/in.yaml", Optional.of(id(FLOW)), "flow: second\n"));
        assertEquals("flows/in.yaml", second.values().get("key"));
        assertEquals(id("flow: first\n"), second.values().get("tag"));
        refused(412, "changed", () -> write(b, alice, copy, "flows/added.yaml", Optional.of(id(FLOW)), "x\n"));
        assertEquals("flow: first\n", text(b, alice, copy, new Rev.Work(), "flows/in.yaml"));
    }

    @Test
    void refusesAPathThatBreaksItsRule() throws Exception {
        RowCopies a = node("a");
        long copy = open(a, alice, "orders");

        for (String path : List.of("../x.yaml", "./x.yaml", "a//b.yaml", "/x.yaml", "x/", ".git/config", "flows/.git/x", "flows/.GIT", "con",
                "flows/x.yaml.", "a".repeat(513))) {
            refused(422, "bad-path", () -> write(a, alice, copy, path, Optional.empty(), "x\n"));
        }
        write(a, alice, copy, "a".repeat(512), Optional.empty(), "x\n");
        refused(422, "bad-path", () -> a.read(alice, new Query.File(copy, new Rev.Work(), "../x.yaml")));
    }

    @Test
    void neverMakesAFileAndAFolderOfOneName() throws Exception {
        RowCopies a = node("a");
        long copy = open(a, alice, "orders");

        refused(422, "bad-path", () -> write(a, alice, copy, "flows", Optional.empty(), "a file\n"));
        refused(422, "bad-path", () -> write(a, alice, copy, "package.yaml/inner", Optional.empty(), "x\n"));
        write(a, alice, copy, "made/x.yaml", Optional.empty(), "x\n");
        refused(422, "bad-path", () -> write(a, alice, copy, "made", Optional.empty(), "x\n"));
        refused(422, "bad-path", () -> write(a, alice, copy, "made/x.yaml/y", Optional.empty(), "y\n"));

        save(a, alice, copy, "flows/in.yaml", Optional.of(id(FLOW)), Optional.empty());
        write(a, alice, copy, "flows", Optional.empty(), "now a file\n");
        refused(422, "bad-path", () -> write(a, alice, copy, "flows/other.yaml", Optional.empty(), "x\n"));
        refused(422, "bad-path", () -> a.change(alice, REMOTE, new Change.Discard(copy, first, List.of(new SeenPath("flows/in.yaml", Optional.empty())))));
        a.change(alice, REMOTE, new Change.Discard(copy, first, List.of(new SeenPath("flows/in.yaml", Optional.empty()),
                new SeenPath("flows", Optional.of(id("now a file\n"))))));
        assertEquals(host.indexAfter("orders", first, "", story("made/x.yaml", "x\n")), work(a, alice, copy));
    }

    @Test
    void listsLinksWithTheirKindAndOpensOnlyFiles() throws Exception {
        String commit = host.commit("orders", "main", story("flows/current", "->in.yaml"));
        RowCopies a = node("a");
        long copy = open(a, alice, "orders");

        Listing.Entry link = a.read(alice, new Query.Files(copy, new Rev.Head(), Optional.empty())).entries().stream()
                .filter(e -> e.path().equals("flows/current")).findFirst().orElseThrow();
        assertEquals(Optional.of(Listing.Kind.LINK), link.kind());
        assertEquals(commit, a.read(alice, new Query.State(copy)).head());
        refused(422, "not-a-file", () -> a.read(alice, new Query.File(copy, new Rev.Work(), "flows/current")));
        refused(422, "not-a-file", () -> write(a, alice, copy, "flows/current", Optional.of(link.tag().orElseThrow()), "x\n"));
        refused(404, "no-path", () -> a.read(alice, new Query.File(copy, new Rev.Head(), "flows")));
    }

    @Test
    void readsAtACommitOfTheHistoryAndNoOther() throws Exception {
        String second = host.commitTexts("orders", "main", Map.of("flows/in.yaml", "flow: second\n"));
        String other = host.commitTexts("orders", "elsewhere", Map.of("flows/in.yaml", "flow: elsewhere\n"));
        RowCopies a = node("a");
        long copy = open(a, alice, "orders");

        assertEquals(second, a.read(alice, new Query.State(copy)).head());
        assertEquals(FLOW, text(node("b"), alice, copy, new Rev.At(first), "flows/in.yaml"));
        refused(404, "no-commit", () -> a.read(alice, new Query.File(copy, new Rev.At(other), "flows/in.yaml")));
        refused(404, "no-commit", () -> a.read(alice, new Query.File(copy, new Rev.At("0".repeat(40)), "flows/in.yaml")));
        refused(422, "invalid", () -> a.read(alice, new Query.File(copy, new Rev.At("first"), "flows/in.yaml")));
        Listing changed = a.read(alice, new Query.Files(copy, new Rev.Head(), Optional.of(new Rev.At(first))));
        assertEquals(Map.of("flows/in.yaml", id("flow: second\n")), listed(changed));
    }

    @Test
    void listsOnlyThePathsThatDifferAgainstAnotherRev() throws Exception {
        RowCopies a = node("a");
        long copy = open(a, alice, "orders");
        write(a, alice, copy, "flows/in.yaml", Optional.of(id(FLOW)), "flow: changed\n");
        save(a, alice, copy, "maps/a.json", Optional.of(id("{}\n")), Optional.empty());

        Listing differ = a.read(alice, new Query.Files(copy, new Rev.Work(), Optional.of(new Rev.Head())));
        assertEquals(List.of(new Listing.Entry("flows/in.yaml", Optional.of(Listing.Kind.FILE), Optional.of(id("flow: changed\n")), 14),
                new Listing.Entry("maps/a.json", Optional.empty(), Optional.empty(), 0)), differ.entries());
        assertFalse(differ.truncated());
    }

    @Test
    void readsManyFilesInOneBoundedAnswer() throws Exception {
        RowCopies a = node("a", new CopiesLimits(20, 1000, 1000, 32L << 20, CopiesLimits.DEFAULT_POOL_BYTES, 120, 16L << 20, 32L << 20, 400, 2,
                Duration.ofSeconds(2), 2, Duration.ofSeconds(5)));
        long copy = open(a, alice, "orders");
        write(a, alice, copy, "flows/in.yaml", Optional.of(id(FLOW)), "flow: changed\n");

        Contents read = a.read(alice, new Query.Texts(copy, new Rev.Work(), List.of("flows/in.yaml", "missing.yaml", "package.yaml", "maps/a.json")));
        assertEquals(List.of("flows/in.yaml", "package.yaml"), read.files().stream().map(Contents.File::path).toList());
        assertEquals("flow: changed\n", read.files().get(0).content().text().orElseThrow());
        assertEquals(id(PACKAGE), read.files().get(1).content().tag());
        assertEquals(List.of("maps/a.json"), read.rest());

        Contents atHead = a.read(alice, new Query.Texts(copy, new Rev.Head(), List.of("flows/in.yaml")));
        assertEquals(FLOW, atHead.files().get(0).content().text().orElseThrow());
    }

    // --- who

    @Test
    void onlyItsDeveloperChangesACopyAndEveryDeveloperReadsIt() throws Exception {
        RowCopies a = node("a");
        long copy = open(a, alice, "orders");
        write(a, alice, copy, "flows/in.yaml", Optional.of(id(FLOW)), "flow: alice\n");

        refused(403, "not-owner", () -> write(a, bob, copy, "flows/in.yaml", Optional.of(id("flow: alice\n")), "flow: bob\n"));
        refused(403, "not-owner", () -> a.change(bob, REMOTE, new Change.Discard(copy, first, List.of())));
        refused(403, "not-owner", () -> a.change(bob, REMOTE, new Change.Remove(copy, new Seen("alice", first, 1, 0))));
        assertEquals("flow: alice\n", text(a, bob, copy, new Rev.Work(), "flows/in.yaml"));
        refused(404, "no-copy", () -> a.read(bob, new Query.State(copy + 100)));
        refused(404, "no-copy", () -> write(a, alice, copy + 100, "x.yaml", Optional.empty(), "x\n"));

        assertEquals(1, a.read(carol, new Query.All(Optional.empty(), Optional.empty())).copies().size());
        forbidden("not-allowed", () -> a.read(carol, new Query.File(copy, new Rev.Work(), "flows/in.yaml")));
        forbidden("not-allowed", () -> a.change(carol, REMOTE, new Change.Open("orders")));
        forbidden("not-allowed", () -> a.read(olga, new Query.All(Optional.empty(), Optional.empty())));
        forbidden("session-required", () -> a.read(aliceToken, new Query.State(copy)));
        forbidden("session-required", () -> write(a, aliceToken, copy, "flows/in.yaml", Optional.of(id("flow: alice\n")), "x\n"));
        forbidden("not-allowed", () -> a.read(Caller.emergencyKey(), new Query.All(Optional.empty(), Optional.empty())));
    }

    @Test
    void listsTheCopiesWithTheirChangedPathsForOneRepository() throws Exception {
        host.commitTexts("billing", "main", Map.of("package.yaml", "name: billing\n"));
        RowCopies a = node("a");
        long mine = open(a, alice, "orders");
        long bobs = open(a, bob, "orders");
        long billing = open(a, alice, "billing");
        write(a, bob, bobs, "flows/in.yaml", Optional.of(id(FLOW)), "flow: bob\n");

        CopyList all = a.read(carol, new Query.All(Optional.empty(), Optional.empty()));
        assertEquals(List.of(billing, mine, bobs), all.copies().stream().map(i -> i.state().id()).toList());
        assertEquals(List.of(0, 0, 1), all.copies().stream().map(CopyList.Item::changed).toList());
        assertTrue(all.copies().stream().allMatch(i -> i.state().changes().isEmpty()));

        CopyList orders = a.read(alice, new Query.All(Optional.of("orders"), Optional.empty()));
        assertEquals(List.of(mine, bobs), orders.copies().stream().map(i -> i.state().id()).toList());
        assertEquals(List.of(new CopyState.FileChange("flows/in.yaml", CopyState.How.MODIFIED, Optional.empty(), 10)),
                orders.copies().get(1).state().changes());
        assertEquals(List.of(mine, billing).stream().sorted().toList(),
                a.read(alice, new Query.All(Optional.empty(), Optional.of("alice"))).copies().stream().map(i -> i.state().id()).sorted().toList());
    }

    // --- discard, remove

    @Test
    void discardsOnlyWhatTheCallerSaw() throws Exception {
        RowCopies a = node("a");
        long copy = open(a, alice, "orders");
        write(a, alice, copy, "flows/in.yaml", Optional.of(id(FLOW)), "flow: changed\n");

        CopyRefused head = refused(412, "changed", () -> a.change(alice, REMOTE, new Change.Discard(copy, "0".repeat(40), List.of())));
        assertEquals("head", head.values().get("key"));
        assertEquals(first, head.values().get("head"));
        CopyRefused path = refused(412, "changed", () -> a.change(alice, REMOTE, new Change.Discard(copy, first,
                List.of(new SeenPath("flows/in.yaml", Optional.of(id(FLOW)))))));
        assertEquals(id("flow: changed\n"), path.values().get("tag"));
        assertEquals(1, a.read(alice, new Query.State(copy)).changes().size());
    }

    @Test
    void removesACopyThatIsAsTheCallerWasShown() throws Exception {
        RowCopies a = node("a");
        long copy = open(a, alice, "orders");
        write(a, alice, copy, "flows/in.yaml", Optional.of(id(FLOW)), "flow: changed\n");

        CopyRefused stale = refused(412, "changed", () -> a.change(alice, REMOTE, new Change.Remove(copy, new Seen("alice", first, 0, 0))));
        assertEquals("copy", stale.values().get("key"));
        assertEquals(1, stale.values().get("changed"));
        Changed removed = a.change(alice, REMOTE, new Change.Remove(copy, new Seen("alice", first, 1, 0)));
        assertEquals(Optional.empty(), removed.state());
        refused(404, "no-copy", () -> a.read(alice, new Query.State(copy)));
        JsonObject row = audit().get(audit().size() - 1);
        assertEquals("copy.remove", row.getString("action"));
        assertEquals(new JsonObject().put("repository", "orders").put("owner", "alice").put("head", first).put("changed", 1).put("ahead", 0)
                .put("remote", REMOTE), row.getJsonObject("detail"));
        assertTrue(open(a, alice, "orders") != copy, "a copy opened after a removal is a new one");
    }

    // --- the limits at their edges

    static CopiesLimits limits(int copiesOfPerson, int copiesOfPool, int changedPaths, long copyBytes, long poolBytes, int saves, long bytesPerMinute,
                               long poolPerMinute) {
        return new CopiesLimits(copiesOfPerson, copiesOfPool, changedPaths, copyBytes, poolBytes, saves, bytesPerMinute, poolPerMinute, 4L << 20, 2,
                Duration.ofSeconds(2), 2, Duration.ofSeconds(5));
    }

    @Test
    void aFileHoldsAtMostOneMebibyte() throws Exception {
        assertEquals(1L << 20, Content.of(new byte[1 << 20]).size());
        refused(413, "too-large", () -> Content.of(new byte[(1 << 20) + 1]));
    }

    @Test
    void aSaveTakesTheChangedPathsOfACopyUpToTheLimit() throws Exception {
        RowCopies a = node("a", limits(20, 1000, 2, 32L << 20, 1L << 30, 120, 16L << 20, 32L << 20));
        long copy = open(a, alice, "orders");
        write(a, alice, copy, "one.yaml", Optional.empty(), "1\n");
        write(a, alice, copy, "two.yaml", Optional.empty(), "2\n");

        CopyRefused full = refused(409, "copy-full", () -> write(a, alice, copy, "three.yaml", Optional.empty(), "3\n"));
        assertEquals(2L, full.values().get("max"));
        write(a, alice, copy, "two.yaml", Optional.of(id("2\n")), "2 again\n");
        save(a, alice, copy, "one.yaml", Optional.of(id("1\n")), Optional.empty());
        write(a, alice, copy, "three.yaml", Optional.empty(), "3\n");
    }

    @Test
    void aSaveTakesTheBytesOfACopyUpToTheLimit() throws Exception {
        RowCopies a = node("a", limits(20, 1000, 1000, 10, 1L << 30, 120, 16L << 20, 32L << 20));
        long copy = open(a, alice, "orders");
        write(a, alice, copy, "one.yaml", Optional.empty(), "12345");
        write(a, alice, copy, "two.yaml", Optional.empty(), "12345");

        refused(409, "copy-full", () -> write(a, alice, copy, "three.yaml", Optional.empty(), "1"));
        refused(409, "copy-full", () -> write(a, alice, copy, "two.yaml", Optional.of(id("12345")), "123456"));
        write(a, alice, copy, "two.yaml", Optional.of(id("12345")), "1234");
        write(a, alice, copy, "three.yaml", Optional.empty(), "1");
    }

    @Test
    void opensUpToTheCopiesOfAPersonAndOfThePool() throws Exception {
        for (String name : List.of("billing", "shipping")) host.commitTexts(name, "main", Map.of("package.yaml", "name: " + name + "\n"));
        RowCopies a = node("a", limits(2, 3, 1000, 32L << 20, 1L << 30, 120, 16L << 20, 32L << 20));
        open(a, alice, "orders");
        open(a, alice, "billing");

        CopyRefused person = refused(409, "copies-full", () -> a.change(alice, REMOTE, new Change.Open("shipping")));
        assertEquals("copies of a person", person.values().get("limit"));
        assertFalse(a.change(alice, REMOTE, new Change.Open("orders")).created(), "a person at the limit still gets the copy they have");
        open(a, bob, "orders");
        CopyRefused pool = refused(409, "copies-full", () -> a.change(bob, REMOTE, new Change.Open("billing")));
        assertEquals("copies of the pool", pool.values().get("limit"));
    }

    @Test
    void refusesASaveThatAddsBytesWhenThePoolIsFull() throws Exception {
        RowCopies a = node("a", limits(20, 1000, 1000, 32L << 20, 8, 120, 16L << 20, 32L << 20));
        long copy = open(a, alice, "orders");
        write(a, alice, copy, "one.yaml", Optional.empty(), "12345678");
        clock.advance(CopiesLimits.POOL_BYTES_READ);

        CopyRefused full = refused(409, "copies-full", () -> write(a, alice, copy, "two.yaml", Optional.empty(), "1"));
        assertEquals("bytes", full.values().get("limit"));
        write(a, alice, copy, "one.yaml", Optional.of(id("12345678")), "1234");
        save(a, alice, copy, "one.yaml", Optional.of(id("1234")), Optional.empty());
    }

    @Test
    void takesTheSavesOfACopyAtItsRateAndSaysWhenToSaveAgain() throws Exception {
        RowCopies a = node("a", limits(20, 1000, 1000, 32L << 20, 1L << 30, 2, 16L << 20, 32L << 20));
        RowCopies b = node("b", limits(20, 1000, 1000, 32L << 20, 1L << 30, 2, 16L << 20, 32L << 20));
        long copy = open(a, alice, "orders");
        write(a, alice, copy, "one.yaml", Optional.empty(), "1\n");
        clock.advance(Duration.ofSeconds(20));
        write(b, alice, copy, "two.yaml", Optional.empty(), "2\n");

        CopyRefused fast = refused(429, "too-fast", () -> write(a, alice, copy, "three.yaml", Optional.empty(), "3\n"));
        assertEquals(OptionalLong.of(40), fast.retryAfter());
        clock.advance(Duration.ofSeconds(40));
        write(b, alice, copy, "three.yaml", Optional.empty(), "3\n");
    }

    @Test
    void takesTheSavedBytesOfACopyAtItsRate() throws Exception {
        RowCopies a = node("a", limits(20, 1000, 1000, 32L << 20, 1L << 30, 120, 10, 32L << 20));
        long copy = open(a, alice, "orders");
        write(a, alice, copy, "one.yaml", Optional.empty(), "12345");
        write(a, alice, copy, "two.yaml", Optional.empty(), "12345");

        refused(429, "too-fast", () -> write(a, alice, copy, "three.yaml", Optional.empty(), "1"));
        clock.advance(Duration.ofMinutes(1));
        write(a, alice, copy, "three.yaml", Optional.empty(), "1");
    }

    @Test
    void takesTheSavedBytesOfThePoolAtItsRate() throws Exception {
        RowCopies a = node("a", limits(20, 1000, 1000, 32L << 20, 1L << 30, 120, 16L << 20, 10));
        RowCopies b = node("b", limits(20, 1000, 1000, 32L << 20, 1L << 30, 120, 16L << 20, 10));
        long mine = open(a, alice, "orders");
        long bobs = open(b, bob, "orders");
        write(a, alice, mine, "one.yaml", Optional.empty(), "123456");
        clock.advance(CopiesLimits.POOL_RATE_READ);

        CopyRefused pool = refused(429, "too-fast", () -> write(b, bob, bobs, "one.yaml", Optional.empty(), "123456"));
        assertEquals(OptionalLong.of(CopiesLimits.POOL_RATE_READ.toSeconds()), pool.retryAfter());
        write(b, bob, bobs, "one.yaml", Optional.empty(), "1234");
        clock.advance(Duration.ofMinutes(1));
        write(b, bob, bobs, "two.yaml", Optional.empty(), "123456");
    }

    // --- a base the host dropped, and time

    @Test
    void keepsChangedFilesReadableAndWritableWhenTheBaseIsGone() throws Exception {
        RowCopies a = node("a");
        long copy = open(a, alice, "orders");
        write(a, alice, copy, "flows/in.yaml", Optional.of(id(FLOW)), "flow: changed\n");
        host.delete("orders");
        host.commitTexts("orders", "main", Map.of("package.yaml", "name: orders\nrewritten: true\n"));
        RowCopies b = node("b");

        refused(409, "base-gone", () -> b.read(alice, new Query.File(copy, new Rev.Head(), "package.yaml")));
        refused(409, "base-gone", () -> b.read(alice, new Query.Files(copy, new Rev.Work(), Optional.empty())));
        assertEquals("flow: changed\n", text(b, alice, copy, new Rev.Work(), "flows/in.yaml"));
        write(b, alice, copy, "flows/in.yaml", Optional.of(id("flow: changed\n")), "flow: again\n");
        refused(409, "base-gone", () -> write(b, alice, copy, "flows/new.yaml", Optional.empty(), "x\n"));
        assertEquals("flow: again\n", text(a, alice, copy, new Rev.Work(), "flows/in.yaml"));
    }

    @Test
    void listsACopyNobodyChangedForNinetyDaysAsIdle() throws Exception {
        RowCopies a = node("a");
        long copy = open(a, alice, "orders");
        clock.advance(CopyState.IDLE_AFTER.minusSeconds(1));
        assertFalse(a.read(alice, new Query.State(copy)).idle());
        clock.advance(Duration.ofSeconds(1));
        assertTrue(a.read(alice, new Query.State(copy)).idle());
        write(a, alice, copy, "x.yaml", Optional.empty(), "x\n");
        assertFalse(a.read(alice, new Query.State(copy)).idle());
    }

    @Test
    void aRefusedChangeLeavesNothing() throws Exception {
        RowCopies a = node("a", limits(20, 1000, 1, 32L << 20, 1L << 30, 120, 16L << 20, 32L << 20));
        long copy = open(a, alice, "orders");
        write(a, alice, copy, "one.yaml", Optional.empty(), "1\n");
        CopyState before = a.read(alice, new Query.State(copy));

        refused(409, "copy-full", () -> write(a, alice, copy, "two.yaml", Optional.empty(), "2\n"));
        refused(412, "changed", () -> a.change(alice, REMOTE, new Change.Discard(copy, first, List.of(new SeenPath("one.yaml", Optional.empty())))));
        assertEquals(before, a.read(alice, new Query.State(copy)));
        assertArrayEquals("1\n".getBytes(StandardCharsets.UTF_8), a.read(alice, new Query.File(copy, new Rev.Work(), "one.yaml")).bytes());
    }
}

package dev.rail8.runtime.git;

import dev.rail8.runtime.git.CopiesCache.Entry;
import dev.rail8.runtime.git.CopiesCache.Kind;
import dev.rail8.runtime.git.CopiesCache.Tip;
import dev.rail8.runtime.git.GitFailure.Reason;
import dev.rail8.runtime.git.PackageRepositoriesContract.File;
import dev.rail8.runtime.git.PackageRepositoriesContract.Link;
import dev.rail8.runtime.git.PackageRepositoriesContract.Submodule;
import dev.rail8.testkit.FakeClock;
import dev.rail8.testkit.FakeTimer;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.SystemReader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static dev.rail8.runtime.git.PackageRepositoriesContract.file;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The copies' object cache over {@code file://} repositories the test builds: a branch fetched, by its name or as the one
 * {@code HEAD} names; a tree and a file read at a commit below the package's folder; git's id of bytes; a fill that fetches only
 * when the cache lacks the commit, and pauses after one that did not bring it; nothing left by a failed fetch; a commit that is only
 * in it not found by the deploy's cache; and JGit set up to read no configuration of the machine and start no process.
 */
class CopiesCacheTest {

    private static final String MAIN = "refs/heads/main";

    @TempDir
    Path temp;

    private final FakeClock clock = FakeClock.at(Instant.parse("2026-12-08T08:00:00Z"));
    private final FakeTimer timer = new FakeTimer(clock);
    private GitSource source;

    @BeforeEach
    void source() {
        source = new GitSource(temp.resolve("source"));
    }

    private CopiesCache cache(String path) {
        GitSettings settings = new GitSettings(source.base(), path, Optional.empty(), GitSettings.TIMEOUT_DEFAULT, GitSettings.MAX_BYTES_DEFAULT);
        return new CopiesCache(settings, temp.resolve("copies"), 1L << 30, clock, timer, Optional::empty);
    }

    private CopiesCache cache() {
        return cache("");
    }

    /** The folder of the cache's directory that holds the source's repositories. */
    private Path repos() {
        return temp.resolve("copies").resolve(CopiesCache.namespace(cache().base()));
    }

    @Test
    void keepsTheRepositoriesOfEachBaseInAFolderOfItsOwn() throws Exception {
        source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));
        GitSource other = new GitSource(temp.resolve("other"));
        other.commit("orders", "main", Map.of("package.yaml", file("name: elsewhere\n")));
        GitSettings elsewhere = new GitSettings(other.base(), "", Optional.empty(), GitSettings.TIMEOUT_DEFAULT, GitSettings.MAX_BYTES_DEFAULT);
        CopiesCache second = new CopiesCache(elsewhere, temp.resolve("copies"), 1L << 30, clock, timer, Optional::empty);

        cache().fetch("orders", Optional.of(MAIN));
        second.fetch("orders", Optional.of(MAIN));

        Path mine = repos();
        Path theirs = temp.resolve("copies").resolve(CopiesCache.namespace(second.base()));
        assertNotEquals(mine, theirs);
        assertEquals(16, mine.getFileName().toString().length());
        assertTrue(Files.isRegularFile(mine.resolve("orders.git").resolve(CopiesCache.MARKER)));
        assertTrue(Files.isRegularFile(theirs.resolve("orders.git").resolve(CopiesCache.MARKER)));
    }

    @Test
    void deletesNoFolderItDidNotMake() throws Exception {
        Path stray = Files.createDirectories(repos().resolve("stray.git"));
        Files.write(stray.resolve("kept"), new byte[2 << 20]);
        source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));
        GitSettings settings = new GitSettings(source.base(), "", Optional.empty(), GitSettings.TIMEOUT_DEFAULT, GitSettings.MAX_BYTES_DEFAULT);
        CopiesCache small = new CopiesCache(settings, temp.resolve("copies"), 1L << 20, clock, timer, Optional::empty);

        small.forget("stray");
        assertThrows(GitFailure.class, () -> small.fetch("orders", Optional.of(MAIN)));   // full: the stray folder is not the cache's to drop

        assertTrue(Files.isRegularFile(stray.resolve("kept")));
    }

    @Test
    void tellsAWalkThatEndedAtItsLimitFromAHistoryWithoutTheCommit() throws Exception {
        String first = source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));
        source.commit("orders", "main", Map.of("package.yaml", file("name: orders 2\n")));
        String third = source.commit("orders", "main", Map.of("package.yaml", file("name: orders 3\n")));
        CopiesCache cache = cache();
        cache.fetch("orders", Optional.of(MAIN));

        assertEquals(CopiesCache.History.IN, cache.inHistory("orders", third, first, 3));
        assertEquals(CopiesCache.History.PAST_THE_LIMIT, cache.inHistory("orders", third, first, 2));
        assertEquals(CopiesCache.History.NOT_IN, cache.inHistory("orders", third, "0123456789abcdef0123456789abcdef01234567", 3));
    }

    @Test
    void fetchesABranchAndReadsItsTreeAndAFileAtItsCommit() throws Exception {
        byte[] flow = "flow: in\n".getBytes(StandardCharsets.UTF_8);
        String commit = source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n"), "flows/in.yaml", new File(flow),
                "flows/current", new Link("in.yaml"), "vendor/lib", new Submodule("0123456789abcdef0123456789abcdef01234567")));
        CopiesCache cache = cache();

        assertEquals(new Tip(MAIN, commit), cache.fetch("orders", Optional.of(MAIN)));

        String flowId = CopiesCache.blobId(flow);
        assertEquals(List.of(
                new Entry("flows/current", Kind.LINK, CopiesCache.blobId("in.yaml".getBytes(StandardCharsets.UTF_8)), 7),
                new Entry("flows/in.yaml", Kind.FILE, flowId, flow.length),
                new Entry("package.yaml", Kind.FILE, CopiesCache.blobId("name: orders\n".getBytes(StandardCharsets.UTF_8)), 13),
                new Entry("vendor/lib", Kind.SUBMODULE, "0123456789abcdef0123456789abcdef01234567", 0)), cache.tree("orders", commit));
        assertEquals(Optional.of(new Entry("flows/in.yaml", Kind.FILE, flowId, flow.length)), cache.entry("orders", commit, "flows/in.yaml"));
        assertEquals(Kind.FOLDER, cache.entry("orders", commit, "flows").orElseThrow().kind());
        assertEquals(Optional.empty(), cache.entry("orders", commit, "flows/out.yaml"));
        assertEquals(Optional.empty(), cache.entry("orders", commit, "package.yaml/inner"));
        assertArrayEquals(flow, cache.blob("orders", flowId));
    }

    @Test
    void fetchesTheBranchTheRepositorysHeadNames() throws Exception {
        source.commit("orders", "release", Map.of("package.yaml", file("name: orders\nrelease: true\n")));
        String main = source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));

        assertEquals(new Tip(MAIN, main), cache().fetch("orders", Optional.empty()));
    }

    @Test
    void readsBelowThePackageFolderOnly() throws Exception {
        String commit = source.commit("orders", "main", Map.of("pkg/package.yaml", file("name: orders\n"), "README.md", file("not the package\n")));
        CopiesCache cache = cache("pkg");
        cache.fetch("orders", Optional.of(MAIN));

        assertEquals(List.of("package.yaml"), cache.tree("orders", commit).stream().map(Entry::path).toList());
        assertEquals(Optional.empty(), cache.entry("orders", commit, "README.md"));
        for (String path : List.of("../README.md", "./package.yaml", "", "pkg//package.yaml", "package.yaml/")) {
            assertThrows(IllegalArgumentException.class, () -> cache.entry("orders", commit, path), path);
        }
        String noFolder = source.commit("orders", "main", Map.of("README.md", file("the package moved\n")));
        cache.fetch("orders", Optional.of(MAIN));
        assertThrows(IllegalArgumentException.class, () -> cache.tree("orders", noFolder));
    }

    @Test
    void theIdOfBytesIsGitsBlobId() {
        assertEquals("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391", CopiesCache.blobId(new byte[0]));
        assertEquals("ce013625030ba8dba906f756967f9e9ca394464a", CopiesCache.blobId("hello\n".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void readsFetchNothingAndAnswerNotFoundForWhatTheCacheLacks() throws Exception {
        String commit = source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));
        CopiesCache cache = cache();

        assertEquals(Reason.NOT_FOUND, assertThrows(GitFailure.class, () -> cache.tree("orders", commit)).reason());
        cache.fetch("orders", Optional.of(MAIN));
        String later = source.commit("orders", "main", Map.of("package.yaml", file("name: orders\nversion: 2\n")));
        assertEquals(Reason.NOT_FOUND, assertThrows(GitFailure.class, () -> cache.tree("orders", later)).reason());
        assertEquals(Reason.NOT_FOUND, assertThrows(GitFailure.class,
                () -> cache.blob("orders", CopiesCache.blobId("name: orders\nversion: 2\n".getBytes(StandardCharsets.UTF_8)))).reason());
    }

    @Test
    void refusesABlobLargerThanAFileMayBe() throws Exception {
        byte[] large = new byte[(int) CopiesCache.MAX_FILE_BYTES + 1];
        String commit = source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n"), "large.bin", new File(large)));
        CopiesCache cache = cache();
        cache.fetch("orders", Optional.of(MAIN));

        Entry entry = cache.entry("orders", commit, "large.bin").orElseThrow();
        assertEquals(large.length, entry.size());
        assertThrows(IllegalArgumentException.class, () -> cache.blob("orders", entry.id()));
    }

    @Test
    void refusesToListMoreEntriesThanTheLimit() throws Exception {
        Map<String, PackageRepositoriesContract.Entry> full = new java.util.HashMap<>();
        full.put("package.yaml", file("name: orders\n"));
        for (int i = 1; i < CopiesCache.MAX_ENTRIES; i++) full.put("flows/" + i + ".yaml", file("flow\n"));
        String fits = source.commit("orders", "main", full);
        full.put("flows/one-more.yaml", file("flow\n"));
        String over = source.commit("orders", "main", full);
        CopiesCache cache = cache();
        cache.fetch("orders", Optional.of(MAIN));

        assertEquals(CopiesCache.MAX_ENTRIES, cache.tree("orders", fits).size());
        assertThrows(IllegalArgumentException.class, () -> cache.tree("orders", over));
    }

    @Test
    void aFillFetchesOnlyWhenTheCacheLacksTheCommit() throws Exception {
        String first = source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));
        CopiesCache cache = cache();
        cache.fill("orders", MAIN, first);
        source.delete("orders");

        cache.fill("orders", MAIN, first);   // held: the source is not asked
        assertEquals(1, cache.tree("orders", first).size());
    }

    @Test
    void afterAFillThatDidNotBringTheCommitTriesNoneForThirtySeconds() throws Exception {
        source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));
        String elsewhere = source.commit("orders", "feature", Map.of("package.yaml", file("name: orders\nfeature: true\n")));
        CopiesCache cache = cache();

        GitFailure missing = assertThrows(GitFailure.class, () -> cache.fill("orders", MAIN, elsewhere));
        assertEquals(Reason.NOT_FOUND, missing.reason());
        assertEquals("orders at " + elsewhere + ": not found", missing.getMessage());
        source.branch("orders", "main", elsewhere);

        clock.advance(CopiesCache.PAUSE.minusSeconds(1));
        assertEquals(Reason.NOT_FOUND, assertThrows(GitFailure.class, () -> cache.fill("orders", MAIN, elsewhere)).reason());
        clock.advance(Duration.ofSeconds(1));
        cache.fill("orders", MAIN, elsewhere);
        assertEquals(1, cache.tree("orders", elsewhere).size());
    }

    @Test
    void aFetchThatSucceedsEndsThePause() throws Exception {
        source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));
        String elsewhere = source.commit("orders", "feature", Map.of("package.yaml", file("name: orders\nfeature: true\n")));
        CopiesCache cache = cache();
        assertThrows(GitFailure.class, () -> cache.fill("orders", MAIN, elsewhere));
        source.branch("orders", "main", elsewhere);

        assertEquals(new Tip(MAIN, elsewhere), cache.fetch("orders", Optional.of(MAIN)));
        String later = source.commit("orders", "main", Map.of("package.yaml", file("name: orders\nversion: 3\n")));
        cache.fill("orders", MAIN, later);
    }

    @Test
    void aFillOfARepositoryThatIsNotTherePausesItAndLeavesTheOthers() throws Exception {
        String invoices = source.commit("invoices", "main", Map.of("package.yaml", file("name: invoices\n")));
        CopiesCache cache = cache();
        String absent = "0123456789abcdef0123456789abcdef01234567";
        assertEquals(Reason.NOT_FOUND, assertThrows(GitFailure.class, () -> cache.fill("orders", MAIN, absent)).reason());
        String orders = source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));

        assertEquals(Reason.NOT_FOUND, assertThrows(GitFailure.class, () -> cache.fill("orders", MAIN, orders)).reason());
        cache.fill("invoices", MAIN, invoices);
    }

    @Test
    void aFillThatFindsAFolderAFetchIsStillMakingCreatesNothingInIt() throws Exception {
        CopiesCache cache = cache();
        String absent = "0123456789abcdef0123456789abcdef01234567";
        assertEquals(Reason.NOT_FOUND, assertThrows(GitFailure.class, () -> cache.fill("orders", MAIN, absent)).reason());   // paused
        Path making = Files.createDirectories(repos().resolve("orders.git"));

        assertEquals(Reason.NOT_FOUND, assertThrows(GitFailure.class, () -> cache.fill("orders", MAIN, absent)).reason());
        assertEquals(Reason.NOT_FOUND, assertThrows(GitFailure.class, () -> cache.tree("orders", absent)).reason());
        try (Stream<Path> files = Files.list(making)) {
            assertEquals(List.of(), files.toList());
        }
    }

    @Test
    void aFailedFetchLeavesNoRepositoryItMade() {
        CopiesCache cache = cache();

        assertEquals(Reason.NOT_FOUND, assertThrows(GitFailure.class, () -> cache.fetch("absent", Optional.of(MAIN))).reason());
        assertFalse(Files.exists(repos().resolve("absent.git")));
        source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));
        assertEquals(Reason.NOT_FOUND, assertThrows(GitFailure.class, () -> cache.fetch("orders", Optional.of("refs/heads/none"))).reason());
        assertFalse(Files.exists(repos().resolve("orders.git")));
    }

    @Test
    void refusesANameThatIsNoRepositoryOrNoBranch() {
        CopiesCache cache = cache();
        for (String branch : List.of("main", "refs/tags/v1", "refs/heads/a..b", "refs/heads/" + "x".repeat(190))) {
            assertThrows(IllegalArgumentException.class, () -> cache.fetch("orders", Optional.of(branch)), branch);
        }
        assertThrows(IllegalArgumentException.class, () -> cache.fetch("../orders", Optional.of(MAIN)));
    }

    @Test
    void theDeploysCacheFindsNoObjectThatIsOnlyInTheCopiesCache() throws Exception {
        String pushed = source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n")));
        CopiesCache copies = cache();
        copies.fetch("orders", Optional.of(MAIN));
        String own;
        try (Repository cached = new FileRepositoryBuilder().setGitDir(repos().resolve("orders.git").toFile()).setBare().build();
             ObjectInserter inserter = cached.newObjectInserter()) {
            CommitBuilder commit = new CommitBuilder();
            commit.setTreeId(inserter.insert(new org.eclipse.jgit.lib.TreeFormatter()));
            commit.setParentId(ObjectId.fromString(pushed));
            PersonIdent who = new PersonIdent("Rail8 test", "test@rail8.invalid", Instant.parse("2026-12-08T08:00:00Z"), ZoneOffset.UTC);
            commit.setAuthor(who);
            commit.setCommitter(who);
            commit.setMessage("not pushed\n");
            own = inserter.insert(commit).name();
            inserter.flush();
        }
        assertTrue(copies.tree("orders", own).isEmpty(), "the copies' cache reads its own commit");

        GitCache deploys = new GitCache(new GitSettings(source.base()), temp.resolve("data").resolve("git"), 1L << 20, false, timer, Set::of,
                Optional::empty);
        try (PackageRepositories repositories = deploys.open()) {
            assertEquals(Reason.NOT_FOUND, assertThrows(GitFailure.class, () -> repositories.recorded("orders", own)).reason());
            assertEquals(pushed, repositories.recorded("orders", pushed).id());
        }
    }

    @Test
    void jgitReadsNoConfigurationOfTheMachineOrOfAUser() throws Exception {
        cache();

        SystemReader reader = SystemReader.getInstance();
        for (FileBasedConfig config : List.of(reader.openSystemConfig(null, FS.DETECTED), reader.openUserConfig(null, FS.DETECTED),
                reader.openJGitConfig(null, FS.DETECTED))) {
            config.load();
            assertNull(config.getFile(), config.toString());
            assertTrue(config.getSections().isEmpty(), config.toText());
        }
    }

    @Test
    void aFileJGitMakesExecutableIsExecutableByItsOwnerOnly() throws Exception {
        cache();
        Path file = Files.createFile(temp.resolve("probe"));

        assertTrue(FS.DETECTED.setExecute(file.toFile(), true));
        Set<PosixFilePermission> executable = EnumSet.of(PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_EXECUTE);
        executable.retainAll(Files.getPosixFilePermissions(file));
        assertEquals(EnumSet.of(PosixFilePermission.OWNER_EXECUTE), executable);
    }

    @Test
    void startsNoChildProcess() throws Exception {
        Path recorded = temp.resolve("processes.jfr");
        try (Recording recording = new Recording()) {
            recording.enable("jdk.ProcessStart").withStackTrace();
            recording.start();
            CopiesCache cache = cache();   // before the first repository this JVM opens, the test's own included
            String commit = source.commit("orders", "main", Map.of("package.yaml", file("name: orders\n"), "flows/in.yaml", file("flow: in\n")));
            cache.fetch("orders", Optional.empty());
            cache.fill("orders", MAIN, commit);
            for (Entry entry : cache.tree("orders", commit)) cache.blob("orders", entry.id());
            // JGit asks git for the machine's configuration once per file system object: a new one asks again.
            FS fresh = FS.detect(null);
            SystemReader.getInstance().openSystemConfig(null, fresh).load();
            SystemReader.getInstance().openUserConfig(null, fresh).load();
            recording.stop();
            recording.dump(recorded);
        }
        List<RecordedEvent> started = RecordingFile.readAllEvents(recorded).stream()
                .filter(event -> event.getEventType().getName().equals("jdk.ProcessStart")).toList();
        assertEquals(List.of(), started.stream().map(event -> event.getString("command") + " at " + event.getStackTrace()).toList());
    }
}

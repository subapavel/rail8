package dev.rail8.runtime.git;

import dev.rail8.api.Secret;
import dev.rail8.api.Timer;
import dev.rail8.runtime.git.GitFailure.Reason;
import dev.rail8.runtime.secret.SecretStore;
import org.eclipse.jgit.errors.CorruptObjectException;
import org.eclipse.jgit.errors.IncorrectObjectTypeException;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.errors.NoRemoteRepositoryException;
import org.eclipse.jgit.errors.RepositoryNotFoundException;
import org.eclipse.jgit.lib.AnyObjectId;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectChecker;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.ProgressMonitor;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.FetchConnection;
import org.eclipse.jgit.transport.Transport;
import org.eclipse.jgit.transport.TransportHttp;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.util.FileUtils;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * The node's object cache of the working copies, on JGit with no git binary and no work tree: what each package repository under
 * {@code RAIL8_GIT_BASE} has, as a bare repository {@code <repository>.git} in a directory of its own. It is no state: losing it
 * loses nothing, and a node with an empty one fetches again.
 *
 * <ul>
 *   <li>The directory is the copies' alone. The deploy's cache ({@link GitCache}) never opens it and this cache never opens the
 *       deploy's, so neither reads an object of the other: a commit that is only here is not found by a deploy.</li>
 *   <li>A fetch asks for one branch of a repository, or for the branch the repository's {@code HEAD} names, with the pool's
 *       read-only credentials (the secret store's {@code rail8.git}, read once for the fetch, given only to the base's origin), and
 *       keeps it under the same name. It takes at most {@code RAIL8_GIT_TIMEOUT} on the node's timer. A fetch that fails leaves no
 *       repository it made.</li>
 *   <li>A fill fetches the branch only when the cache lacks the commit asked for. One fetch of a repository runs at a time; other
 *       fills and fetches of it wait for it, and a fill that finds the commit after waiting fetches nothing. After a fill that
 *       failed or did not bring the commit, a fill of that repository fails at once, as that fill did, for {@link #PAUSE}; a fetch
 *       that succeeds ends the pause.</li>
 *   <li>The cache holds at most {@code maxBytes}, checked before a fetch receives and while it receives, with what every fetch
 *       running at the time has received counted. When a fetch would pass it, the repository used least recently that no operation is using is deleted first, then the next; a fetch that would still
 *       pass it stops as {@link Reason#CACHE_FULL}.</li>
 *   <li>The reads answer what the cache holds, below the package's folder ({@code RAIL8_GIT_PATH}) only, and fetch nothing: a
 *       commit or object it lacks is {@link Reason#NOT_FOUND}.</li>
 * </ul>
 *
 * Making one sets JGit up for the process: it reads no git configuration of the machine or of a user, and starts no process.
 * Blocking: called on a virtual thread.
 *
 * @since 0.1
 */
public final class CopiesCache {

    /** How long a node tries no fill of a repository after one failed or did not bring the commit. */
    public static final Duration PAUSE = Duration.ofSeconds(30);
    /** The largest blob {@link #blob} reads. */
    public static final long MAX_FILE_BYTES = 1L << 20;
    /** The most entries {@link #tree} lists. */
    public static final int MAX_ENTRIES = 10_000;
    /** The most commits {@link #inHistory} walks. */
    public static final int MAX_WALK = 100_000;
    /** The longest branch name, in bytes. */
    private static final int MAX_BRANCH_BYTES = 200;

    /** The longest path of a working copy's file, in bytes. */
    public static final int MAX_PATH_BYTES = 512;
    /** What a walk of a history found: the commit, not the commit, or {@link #MAX_WALK} commits without it. */
    public enum History { IN, NOT_IN, PAST_THE_LIMIT }

    /** What an entry of a tree is. */
    public enum Kind { FILE, FOLDER, LINK, SUBMODULE }

    /** A read refused for what the commit holds, not for what the cache lacks. */
    public static final class Unreadable extends IllegalArgumentException {

        /** Why it is refused. */
        public enum Why {
            /** The commit has no package folder. */
            NO_FOLDER,
            /** The package folder holds more than {@link #MAX_ENTRIES} entries. */
            TOO_MANY_ENTRIES,
            /** A file name is not UTF-8. */
            NOT_UTF8,
            /** The blob holds more than {@link #MAX_FILE_BYTES} bytes. */
            TOO_LARGE
        }

        private final Why why;

        Unreadable(Why why, String message) {
            super(message);
            this.why = why;
        }

        public Why why() {
            return why;
        }
    }

    /**
     * One entry of a commit's tree.
     *
     * @param path its path relative to the package's folder, {@code /} between segments
     * @param kind what it is; a {@link Kind#FILE} is regular or executable
     * @param id git's id of its blob, tree or, for a submodule, commit
     * @param size the bytes of a file's or a link's blob; 0 for a folder and a submodule
     */
    public record Entry(String path, Kind kind, String id, long size) {
        public Entry {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(id, "id");
        }
    }

    /**
     * A branch's commit in the repository at a fetch.
     *
     * @param branch the branch's full name, {@code refs/heads/…}
     * @param commit its commit's id
     */
    public record Tip(String branch, String commit) {
        public Tip {
            Objects.requireNonNull(branch, "branch");
            Objects.requireNonNull(commit, "commit");
        }
    }

    private final GitSettings settings;
    /** The folder of this base's repositories: {@code <dir>/<16 hex digits of SHA-256 of the base>}. */
    private final Path dir;
    private final long maxBytes;
    private final Clock clock;
    private final Timer timer;
    private final Supplier<Optional<SecretStore.Held>> credentials;
    private final SSLSocketFactory tls;
    /** Guards {@link #using}, {@link #lastUsed}, {@link #paused} and the deletion of a repository. */
    private final ReentrantLock state = new ReentrantLock();
    /** The repositories operations use now. */
    private final Map<String, InUse> using = new HashMap<>();
    private final Map<String, Instant> lastUsed = new HashMap<>();
    private final Map<String, Paused> paused = new HashMap<>();
    /** Guards the room every running fetch shares: {@link #stored} and {@link #receiving}. Taken before {@link #state}, never after. */
    private final ReentrantLock room = new ReentrantLock();
    /** The bytes of the cache without the packs being received; -1 when they must be measured again. */
    private long stored = -1;
    /** The bytes every running fetch has received so far. */
    private long receiving;

    /**
     * @param settings the {@code RAIL8_GIT_*} settings: the base, the package's folder and the timeout
     * @param dir the copies' own directory, made when it is missing; never the deploy's cache. The repositories of the base lie in
     *            a folder of it named by the first 16 hexadecimal digits of the SHA-256 of the base as {@link #base} writes it
     * @param maxBytes the most the cache may hold
     * @param clock the node's clock: when a repository was last used, and when a pause ends
     * @param timer the node's timer, on which each fetch's {@code RAIL8_GIT_TIMEOUT} runs
     * @param credentials the secret store's platform read of {@code rail8.git}, from the node's memory: empty when the store
     *                    holds none
     */
    public CopiesCache(GitSettings settings, Path dir, long maxBytes, Clock clock, Timer timer, Supplier<Optional<SecretStore.Held>> credentials) {
        this(settings, dir, maxBytes, clock, timer, credentials, HttpsURLConnection.getDefaultSSLSocketFactory());
    }

    /** As the public constructor, with the TLS sockets an https fetch uses: the tests' own trust. */
    CopiesCache(GitSettings settings, Path dir, long maxBytes, Clock clock, Timer timer, Supplier<Optional<SecretStore.Held>> credentials,
                SSLSocketFactory tls) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.dir = Objects.requireNonNull(dir, "dir").resolve(namespace(settings.base().toString()));
        if (maxBytes <= 0) throw new IllegalArgumentException("maxBytes must be positive, was " + maxBytes);
        this.maxBytes = maxBytes;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.tls = Objects.requireNonNull(tls, "tls");
        IsolatedJGit.install();
    }

    /** The base the repositories are read from, as {@code RAIL8_GIT_BASE} names it once made canonical. */
    public String base() {
        return settings.base().toString();
    }

    /** The package's folder in each repository, {@code RAIL8_GIT_PATH}; empty for the root. */
    public String folder() {
        return settings.path();
    }

    /** The folder of the cache's directory that holds the repositories of {@code base}: 16 hexadecimal digits of its SHA-256. */
    static String namespace(String base) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(base.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("the JDK has no SHA-256", e);
        }
    }

    /** Git's id of {@code bytes} as a blob: the id a file of that content has in every commit. */
    public static String blobId(byte[] bytes) {
        return new ObjectInserter.Formatter().idFor(Constants.OBJ_BLOB, bytes).name();
    }

    /**
     * Fetches a branch of {@code repository} into the cache, after waiting for a fetch of it that runs.
     *
     * @param repository the repository's name under the base
     * @param branch the branch's full name, {@code refs/heads/…}; empty for the branch the repository's {@code HEAD} names
     * @return the branch's name and its commit at the fetch
     * @throws GitFailure when the repository or the branch is not there, or the fetch fails
     */
    public Tip fetch(String repository, Optional<String> branch) throws GitFailure {
        Requests.repository(repository);
        branch.ifPresent(CopiesCache::branch);
        try (Use use = use(repository)) {
            ReentrantLock lock = use.fetching();
            lock.lock();
            try {
                Tip tip = fetchNow(repository, branch);
                state.lock();
                try {
                    paused.remove(repository);
                } finally {
                    state.unlock();
                }
                return tip;
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Makes the cache hold {@code commit}: when it lacks it, fetches {@code branch}, as {@link #fetch} does.
     *
     * @param repository the repository's name under the base
     * @param branch the branch's full name, {@code refs/heads/…}, whose history should hold the commit
     * @param commit the commit's id
     * @throws GitFailure when the fetch fails, or did not bring the commit ({@link Reason#NOT_FOUND}); and for {@link #PAUSE} after
     *                    such a fill, as that fill failed, with nothing fetched
     */
    public void fill(String repository, String branch, String commit) throws GitFailure {
        Requests.repository(repository);
        branch(branch);
        String id = Requests.commit(commit);
        try (Use use = use(repository)) {
            if (holds(repository, id)) return;
            ReentrantLock lock = use.fetching();
            lock.lock();
            try {
                if (holds(repository, id)) return;
                state.lock();
                try {
                    Paused pause = paused.get(repository);
                    if (pause != null && clock.instant().isBefore(pause.until())) throw new GitFailure(pause.reason(), repository, id);
                } finally {
                    state.unlock();
                }
                Reason failed;
                try {
                    fetchNow(repository, Optional.of(branch));
                    failed = holds(repository, id) ? null : Reason.NOT_FOUND;
                } catch (GitFailure failure) {
                    failed = failure.reason();
                }
                state.lock();
                try {
                    if (failed == null) {
                        paused.remove(repository);
                        return;
                    }
                    Instant now = clock.instant();
                    paused.values().removeIf(pause -> !now.isBefore(pause.until()));
                    paused.put(repository, new Paused(now.plus(PAUSE), failed));
                } finally {
                    state.unlock();
                }
                throw new GitFailure(failed, repository, id);
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Lists the package's folder at {@code commit}: every file, link and submodule below it, folders not listed.
     *
     * @return at most {@link #MAX_ENTRIES} entries, in git's order
     * @throws GitFailure when the cache lacks the commit ({@link Reason#NOT_FOUND}) or part of its tree
     *                    ({@link Reason#HISTORY_INCOMPLETE})
     * @throws IllegalArgumentException when the commit has no package folder, a path is not UTF-8, or the folder holds more than
     *                                  {@link #MAX_ENTRIES} entries
     */
    public List<Entry> tree(String repository, String commit) throws GitFailure {
        Requests.repository(repository);
        String id = Requests.commit(commit);
        try (Use ignored = use(repository); Repository cached = existing(repository, id); ObjectReader reader = cached.newObjectReader();
             TreeWalk walk = new TreeWalk(reader)) {
            walk.addTree(folder(reader, repository, id));
            walk.setRecursive(true);
            List<Entry> entries = new ArrayList<>();
            while (walk.next()) {
                if (entries.size() == MAX_ENTRIES) {
                    throw new Unreadable(Unreadable.Why.TOO_MANY_ENTRIES,
                            repository + " at " + id + ": the package folder holds more than " + MAX_ENTRIES + " entries");
                }
                entries.add(entry(reader, path(walk.getRawPath(), repository, id), walk.getRawMode(0), walk.getObjectId(0)));
            }
            return List.copyOf(entries);
        } catch (MissingObjectException e) {
            throw new GitFailure(Reason.HISTORY_INCOMPLETE, repository, id);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The entry at {@code path} in the package's folder at {@code commit}.
     *
     * @param path relative to the package's folder, {@code /} between segments, none of them empty, {@code .} or {@code ..}
     * @return the entry; empty when the commit has nothing there
     * @throws GitFailure when the cache lacks the commit ({@link Reason#NOT_FOUND}) or part of its tree
     *                    ({@link Reason#HISTORY_INCOMPLETE})
     * @throws IllegalArgumentException when the path breaks its rule or the commit has no package folder
     */
    public Optional<Entry> entry(String repository, String commit, String path) throws GitFailure {
        Requests.repository(repository);
        String id = Requests.commit(commit);
        relative(path);
        try (Use ignored = use(repository); Repository cached = existing(repository, id); ObjectReader reader = cached.newObjectReader();
             TreeWalk at = TreeWalk.forPath(reader, path, folder(reader, repository, id))) {
            return at == null ? Optional.empty() : Optional.of(entry(reader, path, at.getRawMode(0), at.getObjectId(0)));
        } catch (MissingObjectException e) {
            throw new GitFailure(Reason.HISTORY_INCOMPLETE, repository, id);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The bytes of the blob {@code id}: a file's content as git stores it, as an {@link Entry} names it.
     *
     * @throws GitFailure when the cache lacks the blob ({@link Reason#NOT_FOUND})
     * @throws IllegalArgumentException when it is larger than {@link #MAX_FILE_BYTES}
     */
    public byte[] blob(String repository, String id) throws GitFailure {
        Requests.repository(repository);
        String blob = Requests.commit(id);
        try (Use ignored = use(repository); Repository cached = existing(repository, blob); ObjectReader reader = cached.newObjectReader()) {
            ObjectLoader loader = reader.open(ObjectId.fromString(blob), Constants.OBJ_BLOB);
            if (loader.getSize() > MAX_FILE_BYTES) {
                throw new Unreadable(Unreadable.Why.TOO_LARGE, repository + ": the blob " + blob + " holds more than " + MAX_FILE_BYTES + " bytes");
            }
            return loader.getBytes();
        } catch (MissingObjectException | IncorrectObjectTypeException e) {
            throw new GitFailure(Reason.NOT_FOUND, repository, blob);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Whether {@code commit} is {@code tip} or in its history, walking at most {@link #MAX_WALK} commits.
     *
     * @return {@link History#IN}; {@link History#NOT_IN} for a commit the whole history does not hold, and for an id the cache does
     *         not hold as a commit; {@link History#PAST_THE_LIMIT} when the walk ended at its bound without meeting it
     * @throws GitFailure when the cache lacks {@code tip} ({@link Reason#NOT_FOUND}) or part of its history
     *                    ({@link Reason#HISTORY_INCOMPLETE})
     */
    public History inHistory(String repository, String tip, String commit) throws GitFailure {
        return inHistory(repository, tip, commit, MAX_WALK);
    }

    /** {@link #inHistory(String, String, String)}, walking at most {@code limit} commits. */
    History inHistory(String repository, String tip, String commit, int limit) throws GitFailure {
        Requests.repository(repository);
        String from = Requests.commit(tip);
        String sought = Requests.commit(commit);
        try (Use ignored = use(repository); Repository cached = existing(repository, from); RevWalk walk = new RevWalk(cached)) {
            try {
                walk.markStart(walk.parseCommit(ObjectId.fromString(from)));
            } catch (MissingObjectException | IncorrectObjectTypeException e) {
                throw new GitFailure(Reason.NOT_FOUND, repository, from);
            }
            ObjectId id = ObjectId.fromString(sought);
            int walked = 0;
            for (var next = walk.next(); next != null; next = walk.next()) {
                if (walked++ == limit) return History.PAST_THE_LIMIT;
                if (next.equals(id)) return History.IN;
            }
            return History.NOT_IN;
        } catch (MissingObjectException e) {
            throw new GitFailure(Reason.HISTORY_INCOMPLETE, repository, from);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Deletes the cached repository {@code repository} unless an operation uses it: a fetch that found no package leaves nothing. */
    public void forget(String repository) {
        Requests.repository(repository);
        state.lock();
        try {
            if (using.containsKey(repository)) return;
            delete(repository);
            lastUsed.remove(repository);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            state.unlock();
        }
    }

    /**
     * Why {@code path} may not name a file of a working copy, or empty when it may: at most {@link #MAX_PATH_BYTES} bytes, relative
     * to the package's folder with no empty, {@code .}, {@code ..} or {@code .git} segment, and a name the package's tree takes,
     * safe on Linux, Windows and macOS.
     */
    public static Optional<String> unsafePath(String path) {
        Objects.requireNonNull(path, "path");
        if (path.getBytes(StandardCharsets.UTF_8).length > MAX_PATH_BYTES) return Optional.of("a path holds at most " + MAX_PATH_BYTES + " bytes");
        try {
            relative(path);
        } catch (IllegalArgumentException e) {
            return Optional.of(e.getMessage());
        }
        try {
            new ObjectChecker().setSafeForWindows(true).setSafeForMacOS(true).checkPath(path);
        } catch (CorruptObjectException unsafe) {
            return Optional.of("'" + path + "' is not a safe file name");
        }
        return Optional.empty();
    }

    /** Whether {@code name} is a branch's full name a fetch takes: {@code refs/heads/…}, a valid ref, at most 200 bytes. */
    public static boolean isBranch(String name) {
        return name != null && name.startsWith(Constants.R_HEADS) && Repository.isValidRefName(name)
                && name.getBytes(StandardCharsets.UTF_8).length <= MAX_BRANCH_BYTES;
    }

    /** {@code name} when it is a branch's full name: {@code refs/heads/…}, a valid ref, at most 200 bytes. */
    private static String branch(String name) {
        if (!isBranch(name)) {
            throw new IllegalArgumentException("a branch is named by its full name under refs/heads/ of at most " + MAX_BRANCH_BYTES + " bytes");
        }
        return name;
    }

    /** Refuses a path with an empty, {@code .} or {@code ..} segment. */
    private static void relative(String path) {
        Objects.requireNonNull(path, "path");
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw new IllegalArgumentException("a path is relative to the package's folder, with no empty, '.' or '..' segment");
            }
        }
    }

    private static String path(byte[] raw, String repository, String commit) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException e) {
            throw new Unreadable(Unreadable.Why.NOT_UTF8, repository + " at " + commit + ": a file name is not UTF-8");
        }
    }

    private static Entry entry(ObjectReader reader, String path, int mode, ObjectId id) throws IOException {
        Kind kind = switch (mode & FileMode.TYPE_MASK) {
            case FileMode.TYPE_FILE -> Kind.FILE;
            case FileMode.TYPE_TREE -> Kind.FOLDER;
            case FileMode.TYPE_SYMLINK -> Kind.LINK;
            case FileMode.TYPE_GITLINK -> Kind.SUBMODULE;
            default -> throw new IllegalArgumentException("'" + path + "' is of no kind git knows");
        };
        long size = kind == Kind.FILE || kind == Kind.LINK ? reader.getObjectSize(id, Constants.OBJ_BLOB) : 0;
        return new Entry(path, kind, id.name(), size);
    }

    /** The tree of the package's folder at {@code commit}. */
    private AnyObjectId folder(ObjectReader reader, String repository, String commit) throws IOException, GitFailure {
        AnyObjectId tree;
        try (RevWalk walk = new RevWalk(reader)) {
            tree = walk.parseCommit(ObjectId.fromString(commit)).getTree();
        } catch (MissingObjectException | IncorrectObjectTypeException e) {
            throw new GitFailure(Reason.NOT_FOUND, repository, commit);
        }
        if (settings.path().isEmpty()) return tree;
        try (TreeWalk at = TreeWalk.forPath(reader, settings.path(), tree)) {
            if (at == null || !at.isSubtree()) {
                throw new Unreadable(Unreadable.Why.NO_FOLDER, PackageTree.noFolder(repository, commit, settings.path()).getMessage());
            }
            return at.getObjectId(0);
        }
    }

    /** The file the cache writes into each repository it makes: it deletes no folder without it. */
    static final String MARKER = "rail8-copies";

    /** Deletes the repository {@code name} when the cache made it: its folder holds {@link #MARKER}. */
    private void delete(String name) throws IOException {
        Path folder = repositoryDir(name);
        if (Files.isRegularFile(folder.resolve(MARKER), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            FileUtils.delete(folder.toFile(), FileUtils.RECURSIVE | FileUtils.SKIP_MISSING);
        }
    }

    private Path repositoryDir(String name) {
        return dir.resolve(name + ".git");
    }

    private Repository openRepository(String name) throws IOException {
        Repository repository = new FileRepositoryBuilder().setGitDir(repositoryDir(name).toFile()).setBare().build();
        if (!repository.getObjectDatabase().exists()) {
            repository.create(true);
            Files.writeString(repositoryDir(name).resolve(MARKER), "made by the working copies' cache of a Rail8 node\n");
        }
        return repository;
    }

    /** The cached repository {@code name}; one the cache does not hold is {@link Reason#NOT_FOUND} at {@code target}. */
    private Repository existing(String name, String target) throws IOException, GitFailure {
        if (!Files.isDirectory(repositoryDir(name))) throw new GitFailure(Reason.NOT_FOUND, name, target);
        try {
            return new FileRepositoryBuilder().setGitDir(repositoryDir(name).toFile()).setBare().setMustExist(true).build();
        } catch (RepositoryNotFoundException e) {
            throw new GitFailure(Reason.NOT_FOUND, name, target);
        }
    }

    /** Whether the cache holds the object {@code id} of {@code repository}: a read of it needs no fetch. */
    public boolean holds(String repository, String id) {
        Requests.repository(repository);
        Requests.commit(id);
        if (!Files.isDirectory(repositoryDir(repository))) return false;
        try (Repository cached = new FileRepositoryBuilder().setGitDir(repositoryDir(repository).toFile()).setBare().setMustExist(true).build()) {
            return cached.getObjectDatabase().has(ObjectId.fromString(id));
        } catch (RepositoryNotFoundException e) {
            return false;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Marks {@code repository} used now and in use until the answer is closed: it is not deleted meanwhile. */
    private Use use(String repository) {
        state.lock();
        try {
            InUse in = using.computeIfAbsent(repository, name -> new InUse());
            in.count++;
            lastUsed.put(repository, clock.instant());
            return new Use(repository, in);
        } finally {
            state.unlock();
        }
    }

    /**
     * Deletes the cached repository used least recently that no operation is using; one used before this node's start counts as
     * older than every other. Answers whether there was one.
     */
    private boolean evictOne() {
        state.lock();
        try {
            List<String> names = new ArrayList<>();
            try (DirectoryStream<Path> repositories = Files.newDirectoryStream(dir, "*.git")) {
                for (Path repository : repositories) {
                    String file = repository.getFileName().toString();
                    String name = file.substring(0, file.length() - ".git".length());
                    if (!using.containsKey(name) && Files.isRegularFile(repository.resolve(MARKER), java.nio.file.LinkOption.NOFOLLOW_LINKS)) names.add(name);
                }
            } catch (NoSuchFileException e) {
                return false;
            }
            Optional<String> oldest = names.stream()
                    .min(Comparator.comparing((String name) -> lastUsed.getOrDefault(name, Instant.MIN)).thenComparing(Comparator.naturalOrder()));
            if (oldest.isEmpty()) return false;
            delete(oldest.get());
            lastUsed.remove(oldest.get());
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            state.unlock();
        }
    }

    /** The bytes of every file in the cache but the packs fetches are receiving. */
    private long size() {
        if (!Files.isDirectory(dir)) return 0;
        long[] bytes = {0};
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    if (attributes.isRegularFile() && !file.getFileName().toString().startsWith("incoming_")) bytes[0] += attributes.size();
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) throws IOException {
                    if (e instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
                    throw e;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes[0];
    }

    /** The bytes of the cache without the packs being received, measured when they are not known; the caller holds {@link #room}. */
    private long stored() {
        if (stored < 0) stored = size();
        return stored;
    }

    /** Fetches the branch, or {@code HEAD}'s, into the cache under its name; the caller holds the repository's fetch lock. */
    private Tip fetchNow(String repository, Optional<String> branch) throws GitFailure {
        String target = branch.orElse(Constants.HEAD);
        boolean existed = Files.isDirectory(repositoryDir(repository));
        Fetch fetch = new Fetch(repository);
        Timer.Cancellable deadline = timer.schedule(settings.timeout(), fetch::abort);
        boolean done = false;
        try (Repository cached = openRepository(repository)) {
            URIish uri = new URIish(settings.repository(repository).toString());
            Ref ref;
            try (Transport transport = Transport.open(cached, uri)) {
                fetch.configure(transport);
                try (FetchConnection connection = transport.openFetch()) {
                    Map<String, Ref> refs = connection.getRefsMap();
                    String name = branch.orElseGet(() -> headBranch(refs.get(Constants.HEAD)));
                    ref = name == null ? null : refs.get(name);
                    if (ref == null) throw new GitFailure(Reason.NOT_FOUND, repository, target);
                    if (!cached.getObjectDatabase().has(ref.getObjectId())) {
                        fetch.before();
                        connection.fetch(fetch, List.of(ref), Set.of());
                    }
                }
            } catch (IOException | RuntimeException e) {
                fetch.rethrowLocal();
                throw new GitFailure(fetch.reason(e), repository, target);
            }
            fetch.rethrowLocal();
            update(cached, ref.getName(), ref.getObjectId());
            done = true;
            return new Tip(ref.getName(), ref.getObjectId().name());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (URISyntaxException e) {
            throw new IllegalStateException("the repository's URI is not one git reads", e);
        } finally {
            deadline.cancel();
            try {
                if (!done && !existed) drop(repository);
            } finally {
                fetch.end();
            }
        }
    }

    /** The branch a {@code HEAD} names; null when it names none. */
    private static String headBranch(Ref head) {
        if (head == null || !head.isSymbolic()) return null;
        String name = head.getTarget().getName();
        return name.startsWith(Constants.R_HEADS) ? name : null;
    }

    /** Deletes a repository a failed fetch made. */
    private void drop(String repository) {
        try {
            delete(repository);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void update(Repository repository, String name, AnyObjectId id) throws IOException {
        RefUpdate update = repository.updateRef(name);
        update.setNewObjectId(id);
        RefUpdate.Result result = update.forceUpdate();
        if (result != RefUpdate.Result.NEW && result != RefUpdate.Result.FORCED && result != RefUpdate.Result.NO_CHANGE) {
            throw new IOException("the cache could not move its reference " + name + ": " + result);
        }
    }

    /** How many operations use a repository now, and the lock that lets one fetch of it run at a time. */
    private static final class InUse {
        int count;
        final ReentrantLock fetching = new ReentrantLock();
    }

    /** One operation's use of a repository, until it is closed. */
    private final class Use implements AutoCloseable {

        private final String repository;
        private final InUse in;

        Use(String repository, InUse in) {
            this.repository = repository;
            this.in = in;
        }

        /** The lock that lets one fetch of the repository run at a time: the same object while any operation uses it. */
        ReentrantLock fetching() {
            return in.fetching;
        }

        @Override
        public void close() {
            state.lock();
            try {
                if (--in.count > 0) return;
                using.remove(repository);
                if (!Files.isDirectory(repositoryDir(repository))) lastUsed.remove(repository);
            } finally {
                state.unlock();
            }
        }
    }

    /** No fill of a repository until {@code until}; a fill meanwhile fails as {@code reason}. */
    private record Paused(Instant until, Reason reason) {}

    /** One fetch of one repository: its deadline, its limit on the cache's size, its https connections and why it failed. */
    private final class Fetch implements ProgressMonitor {

        private final Path objects;
        private volatile boolean expired;
        private volatile GuardedHttps https;
        private volatile boolean unreadable;
        /** What this fetch has added to {@link #receiving}. */
        private long counted;
        private boolean full;
        private RuntimeException local;
        private Path incoming;
        private long received;

        Fetch(String repository) {
            this.objects = repositoryDir(repository).resolve("objects");
        }

        void configure(Transport transport) {
            if (transport instanceof TransportHttp http) {
                transport.setCredentialsProvider(new BaseCredentials(settings.base(), this::credentials));
                GuardedHttps connections = new GuardedHttps(settings.base(), tls, bytes -> {
                    received = bytes;
                    if (over()) throw new IOException("the copies' git cache is full");
                });
                https = connections;
                http.setHttpConnectionFactory(connections);
                // The deadline may have passed before the connections were set: the timer then found nothing to close.
                if (expired) connections.abort();
            }
        }

        /** The deadline passed: the fetch stops at its next read or check. */
        void abort() {
            expired = true;
            GuardedHttps connections = https;
            if (connections != null) connections.abort();
        }

        /** Before objects are received: room for one byte at least, made when the cache is full. */
        void before() throws IOException {
            room.lock();
            try {
                while (stored() + receiving >= maxBytes && evictOne()) stored = -1;
                if (stored() + receiving < maxBytes) return;
            } catch (RuntimeException e) {
                local = e;
            } finally {
                room.unlock();
            }
            full = true;
            throw new IOException("the copies' git cache is full");
        }

        /** The fetch ended: what it received is no longer counted as being received, and the cache is measured again. */
        void end() {
            room.lock();
            try {
                receiving -= counted;
                counted = 0;
                stored = -1;
            } finally {
                room.unlock();
            }
        }

        /** A failure of this node's own disk while the fetch ran: the caller's to see as it is. */
        void rethrowLocal() {
            if (local != null) throw local;
        }

        /** Whether what every running fetch has received would pass the limit, after room was made. */
        private boolean over() {
            if (full) return true;
            try {
                long now = Math.max(received, incoming());
                room.lock();
                try {
                    receiving += now - counted;
                    counted = now;
                    while (stored() + receiving > maxBytes) {
                        if (!evictOne()) {
                            full = true;
                            return true;
                        }
                        stored = -1;
                    }
                    return false;
                } finally {
                    room.unlock();
                }
            } catch (RuntimeException e) {
                local = e;
                full = true;
                return true;
            }
        }

        /** The bytes of the pack being received, in a file of its own in the repository's objects. */
        private long incoming() {
            try {
                if (incoming == null) {
                    try (DirectoryStream<Path> files = Files.newDirectoryStream(objects, "incoming_*.pack")) {
                        for (Path file : files) incoming = file;
                    }
                }
                return incoming == null ? 0 : Files.size(incoming);
            } catch (NoSuchFileException e) {
                return 0;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /** {@code rail8.git} as the store holds it now: read once, by this fetch's transport. */
        private Optional<Secret.Credentials> credentials() {
            Optional<SecretStore.Held> held = credentials.get();
            if (held.isEmpty()) return Optional.empty();
            if (held.get().value() instanceof Secret.Credentials pair) return Optional.of(pair);
            unreadable = true;
            return Optional.empty();
        }

        /** The one reason this failure is, from what the fetch saw, never from the exception's text. */
        Reason reason(Exception e) {
            if (expired) return Reason.TIMED_OUT;
            if (unreadable) return Reason.CREDENTIALS_UNREADABLE;
            if (full) return Reason.CACHE_FULL;
            if (https != null && https.refused()) return Reason.TRANSPORT_FAILED;
            int status = https == null ? 0 : https.status();
            if (status == 401 || status == 403) return Reason.CREDENTIALS_REFUSED;
            if (status == 404 || e instanceof NoRemoteRepositoryException) return Reason.NOT_FOUND;
            return Reason.TRANSPORT_FAILED;
        }

        @Override
        public boolean isCancelled() {
            return expired || over();
        }

        @Override
        public void start(int totalTasks) {}

        @Override
        public void beginTask(String title, int totalWork) {}

        @Override
        public void update(int completed) {}

        @Override
        public void endTask() {}

        @Override
        public void showDuration(boolean enabled) {}
    }
}

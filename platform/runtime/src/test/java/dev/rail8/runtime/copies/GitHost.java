package dev.rail8.runtime.copies;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.util.FileUtils;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.TreeMap;

/**
 * The git host of the copies' tests, through JGit's porcelain only: bare repositories under a {@code file://} base, each changed
 * through a working folder of its own (write the files, add everything, commit, push), as a developer with git would.
 */
final class GitHost {

    private final Path dir;
    private long commits;

    GitHost(Path dir) {
        this.dir = dir;
    }

    /** The base the repositories live under. */
    URI base() {
        return dir.resolve("host").toUri();
    }

    /**
     * Commits {@code files} on top of {@code branch} of {@code repository} (made with its first commit) and pushes it.
     *
     * @param files each path relative to the repository's root with its new text, or empty to delete it; a value starting with
     *              {@code ->} makes a symbolic link to the rest
     * @return the commit's id
     */
    String commit(String repository, String branch, Map<String, Optional<String>> files) {
        try (Git git = working(repository, branch)) {
            Path folder = git.getRepository().getWorkTree().toPath();
            write(folder, files);
            git.add().addFilepattern(".").call();
            git.add().setUpdate(true).addFilepattern(".").call();
            commits++;
            PersonIdent who = new PersonIdent("Rail8 test", "test@rail8.invalid", Instant.parse("2026-11-19T08:00:00Z").plusSeconds(commits), ZoneOffset.UTC);
            String id = git.commit().setMessage("commit " + commits).setAuthor(who).setCommitter(who).setAllowEmpty(true).setSign(false).call().name();
            git.push().setRemote("origin").setRefSpecs(new RefSpec("HEAD:" + Constants.R_HEADS + branch)).setForce(true).call();
            return id;
        } catch (GitAPIException | IOException e) {
            throw new IllegalStateException("fixture: commit to " + repository, e);
        }
    }

    /** Text files only: {@link #commit} with each path's text. */
    String commitTexts(String repository, String branch, Map<String, String> files) {
        Map<String, Optional<String>> all = new TreeMap<>();
        files.forEach((path, text) -> all.put(path, Optional.of(text)));
        return commit(repository, branch, all);
    }

    /** Deletes a repository from the host, with its history: a commit made after starts it anew. */
    void delete(String repository) {
        try {
            FileUtils.delete(dir.resolve("host").resolve(repository).toFile(), FileUtils.RECURSIVE | FileUtils.SKIP_MISSING);
            FileUtils.delete(dir.resolve("work").resolve(repository).toFile(), FileUtils.RECURSIVE | FileUtils.SKIP_MISSING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * What git itself makes of {@code files} written on a fresh checkout of {@code commit}: the index after everything is added,
     * as path to blob id, below {@code folder} of the repository ({@code ""} for its root) and relative to it.
     */
    Map<String, String> indexAfter(String repository, String commit, String folder, Map<String, Optional<String>> files) {
        Path work = dir.resolve("story-" + (++commits));
        try (Git git = Git.cloneRepository().setURI(base().resolve(repository).toString()).setDirectory(work.toFile()).setNoCheckout(true).call()) {
            git.checkout().setName(commit).call();
            Map<String, Optional<String>> under = new TreeMap<>();
            files.forEach((path, text) -> under.put(folder.isEmpty() ? path : folder + "/" + path, text));
            write(work, under);
            git.add().addFilepattern(".").call();
            git.add().setUpdate(true).addFilepattern(".").call();
            DirCache index = git.getRepository().readDirCache();
            Map<String, String> ids = new TreeMap<>();
            String prefix = folder.isEmpty() ? "" : folder + "/";
            for (int i = 0; i < index.getEntryCount(); i++) {
                String path = index.getEntry(i).getPathString();
                if (path.startsWith(prefix)) ids.put(path.substring(prefix.length()), index.getEntry(i).getObjectId().name());
            }
            return ids;
        } catch (GitAPIException | IOException e) {
            throw new IllegalStateException("fixture: the story of " + repository, e);
        }
    }

    private Git working(String repository, String branch) throws GitAPIException, IOException {
        Path bare = dir.resolve("host").resolve(repository);
        Path work = dir.resolve("work").resolve(repository);
        if (!Files.isDirectory(bare)) {
            Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        }
        Git git;
        if (Files.isDirectory(work)) {
            git = Git.open(work.toFile());
        } else {
            git = Git.cloneRepository().setURI(bare.toUri().toString()).setDirectory(work.toFile()).call();
        }
        git.fetch().setRemote("origin").call();
        boolean exists = git.getRepository().exactRef(Constants.R_REMOTES + "origin/" + branch) != null;
        if (exists) {
            git.checkout().setForced(true).setName("origin/" + branch).call();
        } else if (git.getRepository().resolve(Constants.HEAD) != null) {
            git.checkout().setForced(true).setName(git.getRepository().resolve(Constants.HEAD).name()).call();
        }
        return git;
    }

    private static void write(Path folder, Map<String, Optional<String>> files) {
        try {
            for (Map.Entry<String, Optional<String>> file : files.entrySet()) {
                Path at = folder.resolve(file.getKey());
                if (file.getValue().isEmpty()) {
                    Files.deleteIfExists(at);
                    continue;
                }
                Files.createDirectories(at.getParent());
                Files.deleteIfExists(at);
                String text = file.getValue().get();
                if (text.startsWith("->")) Files.createSymbolicLink(at, Path.of(text.substring(2)));
                else Files.write(at, text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

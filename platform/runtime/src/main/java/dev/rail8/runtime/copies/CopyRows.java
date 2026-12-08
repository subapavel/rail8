package dev.rail8.runtime.copies;

import dev.rail8.core.audit.Actor;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The copies' rows: the tables {@code copies} and {@code copy_files}, the names of their owners, and the audit rows of their
 * changes. Every instant comes from the node's clock. Blocking: called on a virtual thread.
 */
interface CopyRows {

    /**
     * A copy's row, with its owner's name and whether the owner is blocked.
     *
     * @param handedFrom the name of the developer who had it before its last hand-over, with {@code handedBy} and {@code handedAt}
     */
    record CopyRow(long id, String repository, long ownerId, String owner, boolean ownerBlocked, String branch, String head, String fork,
                   String upstream, Instant fetchedAt, int ahead, int changed, long bytes, Instant rateFrom, int rateSaves, long rateBytes,
                   Optional<String> handedFrom, Optional<String> handedBy, Optional<Instant> handedAt, Instant createdAt, Instant touchedAt) {
        public CopyRow {
            Objects.requireNonNull(repository, "repository");
            Objects.requireNonNull(owner, "owner");
            Objects.requireNonNull(branch, "branch");
            Objects.requireNonNull(head, "head");
            Objects.requireNonNull(fork, "fork");
            Objects.requireNonNull(upstream, "upstream");
        }

        /** This row with its counters and its last change replaced. */
        CopyRow counted(int changed, long bytes, Instant rateFrom, int rateSaves, long rateBytes, Instant touchedAt) {
            return new CopyRow(id, repository, ownerId, owner, ownerBlocked, branch, head, fork, upstream, fetchedAt, ahead, changed, bytes,
                    rateFrom, rateSaves, rateBytes, handedFrom, handedBy, handedAt, createdAt, touchedAt);
        }
    }

    /**
     * A changed path's row, without its content.
     *
     * @param blob git's id of its content at work; empty for a deletion
     * @param base git's id of the path at head; empty for no file there
     * @param size the bytes of its content; 0 for a deletion
     */
    record FileRow(String path, Optional<String> blob, Optional<String> base, long size) {
        public FileRow {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(blob, "blob");
            Objects.requireNonNull(base, "base");
        }
    }

    /** A row of the audit, written in the transaction of the change it records. */
    record Audit(Actor actor, String action, String subject, io.vertx.core.json.JsonObject detail) {}

    /** The reads of one snapshot. */
    interface Reader {

        Optional<CopyRow> copy(long id);

        Optional<CopyRow> copyOf(String repository, long owner);

        /** The copies {@code repository} and {@code owner} keep (all when empty), by repository, then owner's name, then id; at most {@code limit}. */
        List<CopyRow> copies(Optional<String> repository, Optional<String> owner, int limit);

        /** The changed paths of {@code copy}, by path in byte order. */
        List<FileRow> files(long copy);

        /** The changed paths of each copy, by path. */
        Map<Long, List<FileRow>> files(Collection<Long> copies);

        /** The rows of {@code paths} of {@code copy} that are there. */
        List<FileRow> files(long copy, Collection<String> paths);

        /** The rows of {@code copy} whose path starts with {@code prefix}. */
        List<FileRow> filesUnder(long copy, String prefix);

        /** The contents of those of {@code paths} of {@code copy} that have a row holding one. */
        Map<String, byte[]> contents(long copy, Collection<String> paths);

        /** The number of copies of {@code owner}. */
        int copiesOf(long owner);

        /** The number of copies of the pool. */
        int copies();
    }

    /** The statements of one transaction. */
    interface Writer extends Reader {

        /** The copy's row, locked to the transaction's end. */
        Optional<CopyRow> lock(long id);

        /** The pool's lock of opens, held to the transaction's end: counts of copies read under it stay true. */
        void lockOpens();

        /** A new copy's id. */
        long insert(CopyRow row);

        /** Writes the row of {@code path} with its whole content, or a deletion when empty. */
        void put(long copy, String path, Optional<byte[]> content, Optional<String> blob, Optional<String> base);

        void delete(long copy, String path);

        /** Writes the copy's counters, rate and last change. */
        void update(CopyRow row);

        /** Deletes the copy with its files. */
        void remove(long copy);

        void audit(Audit row);
    }

    /** {@code work} on one snapshot that writes nothing. */
    <T> T read(Work<Reader, T> work) throws CopyRefused;

    /** {@code work} in one transaction, committed when it returns, rolled back when it throws. */
    <T> T write(Work<Writer, T> work) throws CopyRefused;

    /** The bytes of every copy of the pool. */
    long totalBytes() throws CopyRefused;

    /** The saved bytes every copy counted in a rate window that began after {@code since}. */
    long savedSince(Instant since) throws CopyRefused;

    /** A unit of work on rows. */
    @FunctionalInterface
    interface Work<R, T> {
        T run(R rows) throws CopyRefused;
    }
}

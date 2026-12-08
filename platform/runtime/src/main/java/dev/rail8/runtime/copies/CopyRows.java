package dev.rail8.runtime.copies;

import dev.rail8.core.audit.Actor;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The copies' rows: the tables {@code copies}, {@code copy_files}, {@code copy_pool} and {@code copy_rates}, the names of their
 * owners, and the audit rows of their changes. Every instant comes from the node's clock. Blocking: called on a virtual thread.
 */
interface CopyRows {

    /**
     * A copy's row, with its owner's name and whether the owner is blocked.
     *
     * @param rev one more with every change of the copy
     * @param handedFrom the name of the developer who had it before its last hand-over, with {@code handedBy} and {@code handedAt}
     */
    record CopyRow(long id, String repository, long ownerId, String owner, boolean ownerBlocked, String branch, String head, String upstream,
                   Instant fetchedAt, long rev, int changed, long bytes, Optional<String> handedFrom, Optional<String> handedBy,
                   Optional<Instant> handedAt, Instant createdAt, Instant touchedAt) {
        public CopyRow {
            Objects.requireNonNull(repository, "repository");
            Objects.requireNonNull(owner, "owner");
            Objects.requireNonNull(branch, "branch");
            Objects.requireNonNull(head, "head");
            Objects.requireNonNull(upstream, "upstream");
        }

        /** This row after one change: its counters replaced, its revision one more. */
        CopyRow counted(int changed, long bytes, Instant touchedAt) {
            return new CopyRow(id, repository, ownerId, owner, ownerBlocked, branch, head, upstream, fetchedAt, rev + 1, changed, bytes, handedFrom,
                    handedBy, handedAt, createdAt, touchedAt);
        }
    }

    /**
     * The installation's pool row.
     *
     * @param setBy the id of who set it last
     */
    record PoolRow(PoolState.State state, String base, String folder, String branch, long setBy, String setByName, Instant setAt, int copies,
                   long bytes, Instant minuteFrom, long minuteBytes, Instant hourFrom, long hourBytes) {
        public PoolRow {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(base, "base");
            Objects.requireNonNull(folder, "folder");
            Objects.requireNonNull(branch, "branch");
            Objects.requireNonNull(setByName, "setByName");
            Objects.requireNonNull(setAt, "setAt");
            Objects.requireNonNull(minuteFrom, "minuteFrom");
            Objects.requireNonNull(hourFrom, "hourFrom");
        }

        /** This row with its counts and windows replaced. */
        PoolRow counted(int copies, long bytes, Instant minuteFrom, long minuteBytes, Instant hourFrom, long hourBytes) {
            return new PoolRow(state, base, folder, branch, setBy, setByName, setAt, copies, bytes, minuteFrom, minuteBytes, hourFrom, hourBytes);
        }

        PoolState.Pool shown() {
            return new PoolState.Pool(state, base, folder, branch, setByName, setAt, copies, bytes, minuteFrom, minuteBytes, hourFrom, hourBytes);
        }
    }

    /** One person's saves in the minute that began at {@code minuteFrom}, and their bytes. */
    record RateRow(long ownerId, Instant minuteFrom, int saves, long bytes) {
        public RateRow {
            Objects.requireNonNull(minuteFrom, "minuteFrom");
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

        /** The installation's pool row; empty while nobody set it. */
        Optional<PoolRow> pool();

        Optional<CopyRow> copy(long id);

        Optional<CopyRow> copyOf(String repository, long owner);

        /**
         * The copies {@code repository} and {@code owner} keep (all when empty), by repository, then owner's name, then id, each
         * compared by its bytes; with {@code after}, only those past it; at most {@code limit}.
         */
        List<CopyRow> copies(Optional<String> repository, Optional<String> owner, Optional<ListKey> after, int limit);

        /** The bytes of the copies of each repository that has one. */
        Map<String, Long> bytesByRepository();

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
    }

    /** Where a page of the copies list ended: the last copy's repository, owner's name and id. */
    record ListKey(String repository, String owner, long id) {
        public ListKey {
            Objects.requireNonNull(repository, "repository");
            Objects.requireNonNull(owner, "owner");
        }
    }

    /**
     * The statements of one transaction. Its locks are taken in one order: the copy's row, the person's rate row, the pool's row.
     */
    interface Writer extends Reader {

        /** The copy's row, locked to the transaction's end. */
        Optional<CopyRow> lock(long id);

        /** The rate row of {@code owner}, made when it has none, locked to the transaction's end. */
        RateRow lockRate(long owner, Instant now);

        /** The pool row, locked to the transaction's end; empty while nobody set it. */
        Optional<PoolRow> lockPool();

        /** A new copy's id. */
        long insert(CopyRow row);

        /** Writes the row of {@code path} with its whole content, or a deletion when empty. */
        void put(long copy, String path, Optional<byte[]> content, Optional<String> blob, Optional<String> base);

        void delete(long copy, String path);

        /** Writes the copy's counters, revision and last change. */
        void update(CopyRow row);

        /** Writes a person's rate row. */
        void update(RateRow row);

        /** Writes the pool row's counts and windows. */
        void update(PoolRow row);

        /** Writes the pool row's setting, making it with no copies and fresh windows when there is none. */
        void set(PoolRow row);

        /** Deletes the copy with its files. */
        void remove(long copy);

        void audit(Audit row);
    }

    /** {@code work} on one snapshot that writes nothing. */
    <T> T read(Work<Reader, T> work) throws CopyRefused;

    /** {@code work} in one transaction, committed when it returns, rolled back when it throws. */
    <T> T write(Work<Writer, T> work) throws CopyRefused;

    /** A unit of work on rows. */
    @FunctionalInterface
    interface Work<R, T> {
        T run(R rows) throws CopyRefused;
    }
}

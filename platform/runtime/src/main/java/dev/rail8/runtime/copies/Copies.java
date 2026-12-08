package dev.rail8.runtime.copies;

import dev.rail8.runtime.access.Caller;

/**
 * The working copies of the packages, kept by the node behind the admin API: one person's copy of one package is rows in the
 * pool's Postgres (the commit it stands on and each changed file, whole), and what the package's repository already has is read
 * from the node's object cache. Any node answers any request; no node owns a copy.
 *
 * <p>Copies are on while the installation's pool row is set and names the git base and package folder of the answering node;
 * otherwise every read and change is 404 {@code copies-off} or 409 {@code origin-differs}. An administrator sets the row with
 * {@link #configure}. Two entry points carry every other operation, under one order of checks: the caller may read or change
 * the copy's package (403), the copy exists (404), the caller is its developer (403 {@code not-owner}), what the caller saw (412), sizes and paths (413, 422), room (409),
 * rate (429), the git host outside any transaction (502, 504), then the change applied in one transaction with the copy's row
 * locked and its audit row in it. Every failure is a {@link CopyRefused}; nothing else leaves the seam but a failure of the node.
 *
 * <p>Blocking: called on a virtual thread.
 *
 * @since 0.1
 */
public interface Copies {

    /** Answers one question from one snapshot. Locks nothing, writes nothing, is not audited. */
    <T> T read(Caller caller, Query<T> query) throws CopyRefused;

    /**
     * Makes one change to one copy: wholly, or not at all.
     *
     * @param caller who asks; the change's audit row names it
     * @param remote the address the request came from, as the audit row records it
     */
    Changed change(Caller caller, String remote, Change change) throws CopyRefused;

    /**
     * Sets the installation's pool row: whether copies are open, the git base and package folder they read, which must be this
     * node's, and the branch they are opened on. The base and folder change only while there is no copy (409
     * {@code pool-in-use}). Audited as {@code copies.pool-set}.
     *
     * @param caller who asks: an administrator, in a session
     * @param remote the address the request came from
     * @return the pool after it
     */
    PoolState configure(Caller caller, String remote, PoolState.Setting setting) throws CopyRefused;

    /** Where the copies stand on this node, as its health shows them. */
    Standing standing() throws CopyRefused;

    /** Where the copies stand on a node that keeps them. */
    enum Standing {
        /** No pool's row: nobody set the copies' pool. */
        OFF,
        /** The pool's row is open and names this node's git base and package folder. */
        OPEN,
        /** The pool's row is closed: copies are read, discarded and removed, not opened or saved. */
        CLOSED,
        /** The pool's row names another git base or package folder than this node's: this node serves no copy. */
        ORIGIN_DIFFERS
    }
}

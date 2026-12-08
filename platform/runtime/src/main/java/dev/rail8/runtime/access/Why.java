package dev.rail8.runtime.access;

/** Why a grant that came near did not give an action. */
public enum Why {
    /** Its scope does not cover the object. */
    OUT_OF_SCOPE,
    /** The action changes a protected object, and the grant's scope does not name it. */
    PROTECTED,
    /** Its end is not after the request's admission. */
    ENDED,
    /** It comes through a group, and no membership behind it is by hand or confirmed within the directory's age. */
    MEMBERSHIP_STALE,
    /** Its role is not known on this node. */
    UNKNOWN_HERE,
    /** The action takes no scope, and the grant's scope is not the whole installation. */
    NEEDS_WHOLE_INSTALLATION,
    /** It is borne by a team the caller administers. */
    OWN_TEAM,
    /** It is team-borne, and the action takes no scope. */
    THROUGH_TEAM
}

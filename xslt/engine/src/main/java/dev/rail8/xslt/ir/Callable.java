package dev.rail8.xslt.ir;

import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.SequenceType;

import java.util.List;

/** A function a static call, a named reference or an arrow can name: its signature and what its result depends on. */
public interface Callable {

    QName name();

    /** The number of arguments it takes. */
    int arity();

    /** The declared types of its parameters. */
    List<SequenceType> params();

    /** The declared type of its result. */
    SequenceType result();

    /** Whether its result depends on the focus, so that a named reference to it binds the focus it is made in. */
    boolean focusDependent();

    /**
     * Whether a call whose arguments are constants may be evaluated at build: its result depends on nothing but its
     * arguments (no focus, no clock, no document, no new node identity).
     */
    boolean foldable();
}

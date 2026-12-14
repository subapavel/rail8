package dev.rail8.xslt;

import javax.xml.namespace.QName;
import java.io.Serial;
import java.util.List;

/**
 * An error found while compiling: a static error, a type error raised statically, or a compile limit. It always says
 * where it is; {@link #also()} lists where every further problem was found, at most {@value #MAX_ALSO} of them.
 */
public final class BuildError extends XmlError {

    @Serial
    private static final long serialVersionUID = 1L;

    /** How many further problems a build error lists at most. */
    public static final int MAX_ALSO = 100;

    private final transient List<Where> also;

    /** An error with {@code code} at {@code where}, with {@code also} its further problems, the first {@value #MAX_ALSO} kept. */
    public BuildError(QName code, Where where, String message, List<Where> also) {
        super(code, java.util.Objects.requireNonNull(where, "where"), message);
        this.also = List.copyOf(also.size() > MAX_ALSO ? also.subList(0, MAX_ALSO) : also);
    }

    /** Where each further problem was found. */
    public List<Where> also() { return also; }
}

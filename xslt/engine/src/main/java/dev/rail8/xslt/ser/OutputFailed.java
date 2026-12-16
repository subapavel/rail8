package dev.rail8.xslt.ser;

import java.io.IOException;
import java.io.Serial;

/** The output stream failed: a write or flush threw. The run ends; nothing in the language catches it. */
public final class OutputFailed extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public OutputFailed(IOException cause) {
        super("the output could not be written", cause, false, false);
    }

    /** The stream's exception. */
    public IOException cause() { return (IOException) getCause(); }
}

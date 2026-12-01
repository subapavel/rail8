package dev.rail8.steps.xslt;

import java.nio.charset.Charset;
import java.nio.charset.spi.CharsetProvider;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A provider of charsets that has none: it records each name the JVM's search for providers asks it for. */
public final class RecordingCharsets extends CharsetProvider {

    /** Each name asked for, in order. */
    static final List<String> ASKED = new CopyOnWriteArrayList<>();

    @Override
    public Iterator<Charset> charsets() {
        ASKED.add("every charset");
        return Collections.emptyIterator();
    }

    @Override
    public Charset charsetForName(String name) {
        ASKED.add(name);
        return null;
    }
}

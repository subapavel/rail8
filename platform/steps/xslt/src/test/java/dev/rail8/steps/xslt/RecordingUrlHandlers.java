package dev.rail8.steps.xslt;

import java.net.URLStreamHandler;
import java.net.spi.URLStreamHandlerProvider;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A provider of URL stream handlers that has none: it records each protocol the JVM's search for providers asks it for. */
public final class RecordingUrlHandlers extends URLStreamHandlerProvider {

    /** Each protocol asked for, in order. */
    static final List<String> ASKED = new CopyOnWriteArrayList<>();

    @Override
    public URLStreamHandler createURLStreamHandler(String protocol) {
        ASKED.add(protocol);
        return null;
    }
}

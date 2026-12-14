package dev.rail8.steps.xslt;

import org.xml.sax.XMLReader;

/** Today's step's XML reader, which is not public: one per parse, as the step makes them. */
public final class TodayReader {

    private TodayReader() { }

    public static XMLReader create() { return new SelfContainedXmlReader(); }
}

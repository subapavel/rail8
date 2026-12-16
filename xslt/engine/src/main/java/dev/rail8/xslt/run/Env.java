package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xml.XmlRuntime;

/**
 * What one run reads besides its focus and frames: the values of the program's external variables, the current
 * dateTime and the implicit timezone, both fixed when the run starts, the static base URI, and the XML runtime that
 * parses what the run reads.
 *
 * @param globals       the value of each external variable, by index
 * @param now           the current dateTime, with the implicit timezone
 * @param implicitZone  the implicit timezone, as an offset in minutes
 * @param staticBaseUri the static base URI, or null when there is none
 * @param xml           the XML runtime
 */
public record Env(Sequence[] globals, DateTimeValue now, int implicitZone, String staticBaseUri, XmlRuntime xml) { }

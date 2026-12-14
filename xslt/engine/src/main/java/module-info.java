/**
 * The XSLT 3.0 and XPath 3.1 engine. It reads nothing but the JDK; {@code java.xml} only for the name type of its public
 * error codes.
 */
// javac's module lint warns that the name component rail8 ends in a digit; the name is the project's
@SuppressWarnings("module")
module dev.rail8.xslt {
    requires transitive java.xml;

    exports dev.rail8.xslt;
}

package dev.rail8.mapping.oracle;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.xmlunit.builder.DiffBuilder;
import org.xmlunit.builder.Input;
import org.xmlunit.diff.Diff;

/**
 * The verdicts of the oracles. The golden corpus's: XMLUnit {@code checkForSimilar()} with {@code
 * ignoreElementContentWhitespace()}, so an expected file may be indented and carry PO's prefixes,
 * while whitespace inside a value still counts. {@code ignoreWhitespace} and {@code
 * normalizeWhitespace} are never used. Beside it, the namespace declarations per element, which
 * XMLUnit does not see, and the place a runtime error's message names.
 */
final class OracleVerdict {

  private OracleVerdict() {}

  static Diff similar(byte[] expected, byte[] actual) {
    return DiffBuilder.compare(Input.fromByteArray(expected))
        .withTest(Input.fromByteArray(actual))
        .checkForSimilar()
        .ignoreElementContentWhitespace()
        .build();
  }

  /**
   * The namespace declarations of {@code document}: per element in document order, the set of
   * {@code prefix=URI} pairs its start tag declares, {@code =URI} for a default namespace.
   */
  static List<Set<String>> declarations(byte[] document) {
    List<Set<String>> declarations = new ArrayList<>();
    try {
      XMLStreamReader reader =
          XMLInputFactory.newDefaultFactory()
              .createXMLStreamReader(new ByteArrayInputStream(document));
      try {
        while (reader.hasNext()) {
          if (reader.next() == XMLStreamConstants.START_ELEMENT) {
            Set<String> declared = new HashSet<>();
            for (int k = 0; k < reader.getNamespaceCount(); k++) {
              // the reader gives null for a default namespace (XMLStreamReader)
              String prefix = reader.getNamespacePrefix(k);
              declared.add((prefix == null ? "" : prefix) + "=" + reader.getNamespaceURI(k));
            }
            declarations.add(declared);
          }
        }
      } finally {
        reader.close();
      }
    } catch (XMLStreamException e) {
      throw new IllegalArgumentException("no well-formed document: " + e.getMessage(), e);
    }
    return declarations;
  }

  /**
   * The message of the runtime error {@code code} starts with the place it is raised at: {@code the
   * target field mapping <id> } for {@code po:MINOCCURS}, {@code the function box <id>: } for a
   * function's data error, {@code <id>} being {@code authoringId}.
   */
  static void assertNamesItsPlace(String message, String code, String authoringId, String what) {
    String place =
        code.equals("po:MINOCCURS")
            ? "the target field mapping " + authoringId + " "
            : "the function box " + authoringId + ": ";
    assertThat(message).as("%s: the message names its place", what).startsWith(place);
  }
}

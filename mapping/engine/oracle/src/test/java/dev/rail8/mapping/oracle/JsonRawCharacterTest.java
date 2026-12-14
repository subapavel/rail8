package dev.rail8.mapping.oracle;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.rail8.mapping.api.CompileOptions;
import dev.rail8.mapping.api.CompileResult;
import dev.rail8.mapping.api.CompiledMapping;
import dev.rail8.mapping.api.EngineFacade;
import dev.rail8.mapping.runtime.MalformedInputException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * A character written raw in a JSON input, not escaped: our runtime refuses a character XML 1.0
 * cannot hold, a raw U+FFFE or U+FFFF, with {@link MalformedInputException}, so that the output
 * stays well-formed XML, and drops a leading byte order mark. The corpus has no case for malformed
 * input, so this pins it. The mapping is the corpus's {@code json-tags}, which reads {@code
 * $/tags}.
 */
class JsonRawCharacterTest {

  private static final Path MAPPING = CaseFiles.corpus().resolve("mappings/json-tags.mapping.json");

  @Test
  void aRawU0fffeInAStringFails() throws Exception {
    assertRefused("{\"tags\": [\"a" + (char) 0xFFFE + "\"]}", "a raw U+FFFE");
  }

  @Test
  void aRawU0ffffInAKeyFails() throws Exception {
    assertRefused("{\"x" + (char) 0xFFFF + "\": 1, \"tags\": [\"a\"]}", "a raw U+FFFF");
  }

  @Test
  void aLeadingByteOrderMarkIsDropped() throws Exception {
    assertRead((char) 0xFEFF + "{\"tags\": [\"a\"]}", "<All>a</All>", "a leading BOM");
  }

  /** The witness: U+FEFF inside a string is a character XML holds, kept. */
  @Test
  void aByteOrderMarkInsideAStringIsKept() throws Exception {
    assertRead(
        "{\"tags\": [\"" + (char) 0xFEFF + "a\"]}", "<All>" + (char) 0xFEFF + "a</All>", "U+FEFF");
  }

  private static void assertRead(String json, String expected, String what) throws Exception {
    byte[] input = json.getBytes(UTF_8);
    EngineFacade facade = new EngineFacade();

    byte[] ours = facade.run(compiled(facade), input);

    assertThat(new String(ours, UTF_8)).as(what).contains(expected);
  }

  private static void assertRefused(String json, String what) throws Exception {
    byte[] input = json.getBytes(UTF_8);
    EngineFacade facade = new EngineFacade();
    CompiledMapping compiled = compiled(facade);
    assertThatThrownBy(() -> facade.run(compiled, input))
        .as("%s: ours", what)
        .isInstanceOf(MalformedInputException.class)
        .hasMessageContaining("a character XML 1.0 cannot hold");
  }

  private static CompiledMapping compiled(EngineFacade facade) throws Exception {
    CompileResult result =
        facade.compile(
            Files.readAllBytes(MAPPING),
            DirectoryResolver.over(MAPPING.getParent()),
            CompileOptions.DEPLOY);
    if (!(result instanceof CompileResult.Compiled(CompiledMapping compiled))) {
      throw new AssertionError("json-tags: expected Compiled, got " + result);
    }
    return compiled;
  }
}

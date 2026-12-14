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
 * A duplicate key in a JSON input is malformed input: our runtime refuses the run with {@link
 * MalformedInputException}, as it refuses XML that is not well-formed. The corpus has no case for
 * malformed input, so this pins it. The mapping is the corpus's {@code json-tags}, which reads
 * {@code $/tags}.
 */
class JsonDuplicateKeyTest {

  private static final Path MAPPING = CaseFiles.corpus().resolve("mappings/json-tags.mapping.json");

  /** A backslash, so that no escape of the JSON text below is read by javac. */
  private static final String BACKSLASH = "\\";

  @Test
  void aDuplicateKeyOfAFieldTheMappingReadsFails() throws Exception {
    assertRefused("{\"tags\": [\"a\"], \"tags\": [\"b\"]}", "the key tags twice");
  }

  @Test
  void aDuplicateKeyInAMemberTheProjectionSkipsFails() throws Exception {
    assertRefused(
        "{\"other\": {\"k\": 1, \"k\": 2}, \"tags\": [\"a\"]}",
        "the key k twice in a skipped member");
  }

  /** The keys compare as the strings they escape: the second key escapes its t, and is tags too. */
  @Test
  void aDuplicateKeySpelledWithAnEscapeFails() throws Exception {
    assertRefused(
        "{\"tags\": [\"a\"], \"" + BACKSLASH + "u0074ags\": [\"b\"]}", "tags and its escaped twin");
  }

  /** The witness: the same mapping with distinct keys runs. */
  @Test
  void distinctKeysRun() throws Exception {
    byte[] input = "{\"other\": {\"k\": 1, \"j\": 2}, \"tags\": [\"a\"]}".getBytes(UTF_8);
    EngineFacade facade = new EngineFacade();

    byte[] ours = facade.run(compiled(facade), input);

    assertThat(new String(ours, UTF_8)).contains("<All>a</All>");
  }

  private static void assertRefused(String json, String what) throws Exception {
    byte[] input = json.getBytes(UTF_8);
    EngineFacade facade = new EngineFacade();
    CompiledMapping compiled = compiled(facade);
    assertThatThrownBy(() -> facade.run(compiled, input))
        .as("%s: ours", what)
        .isInstanceOf(MalformedInputException.class)
        .hasMessageContaining("duplicate key");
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

package dev.rail8.mapping.oracle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import dev.rail8.mapping.api.CompileOptions;
import dev.rail8.mapping.api.CompileResult;
import dev.rail8.mapping.api.CompiledMapping;
import dev.rail8.mapping.api.EngineFacade;
import dev.rail8.mapping.oracle.CaseFiles.CorpusCase;
import dev.rail8.mapping.runtime.MappingRunException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * po:FIXVALUES names the key the table lacks: the corpus case fn/fixValues/004, whose key f its
 * note names, after the box its expected-error.json names, F1. This class is no corpus class, so
 * the ratchet does not read its test as a case id (scripts/ratchet.java).
 */
class FixValuesErrorMessageTest {

  @Test
  void theMessageNamesTheMissingKey() throws Exception {
    String id = "fn/fixValues/004";
    String message = "the function box F1: fixValues: the key \"f\" is not in the table";
    CorpusCase c = CaseFiles.read(CaseFiles.cases(), CaseFiles.cases().resolve(id));
    Path mapping = CaseFiles.corpus().resolve(c.mapping());
    byte[] model = Files.readAllBytes(mapping);
    byte[] input = Files.readAllBytes(c.input());
    EngineFacade facade = new EngineFacade();
    CompileResult result =
        facade.compile(model, DirectoryResolver.over(mapping.getParent()), CompileOptions.DEPLOY);
    assertThat(result).as(id).isInstanceOf(CompileResult.Compiled.class);
    CompiledMapping compiled = ((CompileResult.Compiled) result).mapping();

    Throwable ours = catchThrowable(() -> facade.run(compiled, input));

    assertThat(ours).as("%s: ours", id).isInstanceOf(MappingRunException.class);
    assertThat(ours.getMessage()).as("%s: ours", id).isEqualTo(message);
  }
}

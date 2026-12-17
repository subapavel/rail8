package dev.rail8.xslt.regex;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.reflect.AccessFlag;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * No class of the package builds static state at its first use: every static field it declares, read from its class
 * file, is {@code final} or of a primitive type.
 */
class StaticFieldsAreFinalTest {

    @Test
    void everyStaticFieldOfThePackageIsFinalOrPrimitive() throws Exception {
        Path dir = Paths.get(Regex.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .resolve(Regex.class.getPackageName().replace('.', '/'));
        List<String> read = new ArrayList<>();
        List<String> open = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".class"))::iterator) {
                ClassModel m = ClassFile.of().parse(f);
                read.add(m.thisClass().asInternalName());
                for (FieldModel field : m.fields()) {
                    var flags = field.flags();
                    if (!flags.has(AccessFlag.STATIC) || flags.has(AccessFlag.FINAL)) continue;
                    String type = field.fieldType().stringValue();
                    if (type.length() == 1) continue;
                    open.add(m.thisClass().asInternalName() + "." + field.fieldName().stringValue() + " " + type);
                }
            }
        }
        assertThat(read).as("the package's class files").contains("dev/rail8/xslt/regex/Regexes");
        assertThat(open).isEmpty();
    }
}

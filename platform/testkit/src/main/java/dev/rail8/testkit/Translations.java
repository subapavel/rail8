package dev.rail8.testkit;

import dev.rail8.api.adapter.Description;
import dev.rail8.api.settings.Forms;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The checks of the texts a component declares and of its translations: every English text is an ICU message, and each
 * file of translations, {@code META-INF/rail8/texts/<scheme>/<language>.json} in the jar or the directory of classes the
 * component's class comes from, is one flat JSON object of strings whose keys the component declares, each an ICU message
 * with the same arguments as its English: the same names, each of the same type. The sub-messages of a {@code plural} or a
 * {@code select} may differ, as a language's plural categories do.
 *
 * <p>An adapter also declares, in its {@link Description}, its title, {@code <type>.title}, and its phrases,
 * {@code <type>.phrase.<code>}. A title is plain text, and its translation an ICU message with no argument, not blank, of at
 * most 64 characters and with no control character. A phrase's template is in the phrase syntax, not ICU: its arguments are
 * the names of its {@code {name}} placeholders. A phrase's translation is an ICU message whose argument names are those names,
 * no fewer and no others, each of any type.
 */
final class Translations {

    private static final String ROOT = "META-INF/rail8/texts/";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-zA-Z][a-zA-Z0-9]*)}");
    private static final int MAX_TITLE = 64;
    private static final String APOSTROPHE_HINT = "; in ICU an apostrophe before a brace quotes it; write ’ or „“ or ''";

    private Translations() {}

    /** The English of each text key {@code forms} declare for the adapter of {@code scheme}, the platform's tabs aside. */
    static Map<String, String> english(String scheme, Forms forms) {
        Map<String, Object> json = forms.toJson(scheme);
        Map<String, String> english = new LinkedHashMap<>();
        for (Object each : (List<?>) json.get("tabs")) {
            Map<?, ?> tab = (Map<?, ?>) each;
            if (!Boolean.TRUE.equals(tab.get("common"))) english.put((String) tab.get("labelKey"), (String) tab.get("label"));
        }
        for (String form : List.of("connection", "flow")) {
            for (Object each : (List<?>) json.get(form)) {
                Map<?, ?> field = (Map<?, ?>) each;
                english.put((String) field.get("labelKey"), (String) field.get("label"));
                english.put((String) field.get("helpKey"), (String) field.get("help"));
                if (field.get("choices") instanceof List<?> choices) {
                    for (Object c : choices) english.put((String) ((Map<?, ?>) c).get("labelKey"), (String) ((Map<?, ?>) c).get("label"));
                }
            }
        }
        return english;
    }

    /** What is wrong with the texts of {@code scheme}'s forms and the translations at {@code at}, each naming the scheme, the language and the key. */
    static List<String> problems(String scheme, Forms forms, Optional<Path> at) {
        return problems(scheme, forms, Optional.empty(), Map.of(), at);
    }

    /**
     * What is wrong with the texts the adapter {@code d} declares, its forms', its title's and its phrases', and with the
     * translations at {@code at}, each naming the type, the language and the key.
     */
    static List<String> problems(Description d, Optional<Path> at) {
        Set<String> labels = new TreeSet<>();
        d.send().ifPresent(side -> side.retryConditions().forEach(c -> labels.add(d.type() + ".retry." + c.name())));
        return problems(d.type(), d.forms(), d.title(), d.phrases(), labels, at);
    }

    private static List<String> problems(String scheme, Forms forms, Optional<String> title, Map<String, String> phrases, Optional<Path> at) {
        return problems(scheme, forms, title, phrases, Set.of(), at);
    }

    /** As above, {@code labels} the keys of the labels of the retry conditions, plain text as a title is. */
    private static List<String> problems(String scheme, Forms forms, Optional<String> title, Map<String, String> phrases, Set<String> labels,
                                         Optional<Path> at) {
        Map<String, String> english = english(scheme, forms);
        List<String> problems = new ArrayList<>();
        Map<String, Map<String, String>> arguments = new LinkedHashMap<>();
        english.forEach((key, text) -> {
            try {
                arguments.put(key, IcuArguments.of(text));
            } catch (IllegalArgumentException refused) {
                problems.add("scheme " + scheme + ", English, key " + key + ": " + refused.getMessage());
            }
        });
        String titleKey = scheme + ".title";
        Map<String, Set<String>> placeholders = new LinkedHashMap<>();
        phrases.forEach((code, template) -> placeholders.put(scheme + ".phrase." + code, placeholders(template)));
        Map<String, String> files;
        try {
            files = at.isEmpty() || scheme.isBlank() ? Map.of() : files(at.get(), ROOT + scheme + "/");
        } catch (IOException | UncheckedIOException failed) {
            problems.add("scheme " + scheme + ": the translations in " + at.get() + " cannot be read: " + failed);
            return problems;
        }
        files.forEach((name, content) -> {
            String language = name.endsWith(".json") ? name.substring(0, name.length() - ".json".length()) : name;
            String where = "scheme " + scheme + ", language " + language;
            JsonObject bundle;
            try {
                bundle = new JsonObject(content);
            } catch (DecodeException | ClassCastException notAnObject) {
                problems.add(where + ": " + ROOT + scheme + "/" + name + " is not one flat JSON object of strings");
                return;
            }
            for (Map.Entry<String, Object> e : bundle) {
                String key = e.getKey();
                boolean isTitle = title.isPresent() && key.equals(titleKey) || labels.contains(key);
                if (!english.containsKey(key) && !isTitle && !placeholders.containsKey(key)) {
                    problems.add(where + ", key " + key + ": the component declares no such key");
                } else if (!(e.getValue() instanceof String message)) {
                    problems.add(where + ", key " + key + ": the translation is no string");
                } else {
                    try {
                        Map<String, String> translated = IcuArguments.of(message);
                        Optional<String> wrong = isTitle ? titleProblem(message, translated)
                                : placeholders.containsKey(key) ? phraseProblem(message, translated, placeholders.get(key))
                                : formProblem(translated, arguments.get(key));
                        wrong.ifPresent(w -> problems.add(where + ", key " + key + ": " + w));
                    } catch (IllegalArgumentException refused) {
                        problems.add(where + ", key " + key + ": " + refused.getMessage());
                    }
                }
            }
        });
        return problems;
    }

    /** What is wrong with a form's text translated with {@code translated} arguments, its English's being {@code expected}. */
    private static Optional<String> formProblem(Map<String, String> translated, Map<String, String> expected) {
        if (expected == null || new TreeMap<>(expected).equals(new TreeMap<>(translated))) return Optional.empty();
        return Optional.of("the arguments " + new TreeMap<>(translated) + " are not the English's " + new TreeMap<>(expected));
    }

    /** What is wrong with {@code message}, a title's translation whose arguments are {@code translated}. */
    private static Optional<String> titleProblem(String message, Map<String, String> translated) {
        if (!translated.isEmpty()) return Optional.of("a title takes no arguments, and this one has " + new TreeSet<>(translated.keySet()));
        if (message.strip().isEmpty()) return Optional.of("the title is blank");
        if (message.length() > MAX_TITLE) return Optional.of("the title is over " + MAX_TITLE + " characters");
        if (message.chars().anyMatch(Character::isISOControl)) return Optional.of("the title holds a control character");
        return Optional.empty();
    }

    /** What is wrong with {@code message}, a phrase's translation whose arguments are {@code translated}, the template's being {@code names}. */
    private static Optional<String> phraseProblem(String message, Map<String, String> translated, Set<String> names) {
        if (new TreeSet<>(names).equals(new TreeSet<>(translated.keySet()))) return Optional.empty();
        return Optional.of("the arguments " + new TreeSet<>(translated.keySet()) + " are not the template's " + new TreeSet<>(names)
                + (message.contains("'{") ? APOSTROPHE_HINT : ""));
    }

    /** The names of the placeholders of {@code template}, a phrase's template. */
    static Set<String> placeholders(String template) {
        Set<String> names = new TreeSet<>();
        Matcher m = PLACEHOLDER.matcher(template);
        while (m.find()) names.add(m.group(1));
        return names;
    }

    /** The jar, or the directory of classes, {@code type} was loaded from; empty when that is no file. */
    static Optional<Path> location(Class<?> type) {
        CodeSource source = type.getProtectionDomain().getCodeSource();
        URL url = source == null ? null : source.getLocation();
        if (url == null || !"file".equals(url.getProtocol())) return Optional.empty();
        try {
            return Optional.of(Path.of(url.toURI()));
        } catch (URISyntaxException | IllegalArgumentException noPath) {
            return Optional.empty();
        }
    }

    /** The files directly under {@code prefix} at {@code at}, a jar or a directory of classes, by name, as text. */
    private static Map<String, String> files(Path at, String prefix) throws IOException {
        Map<String, String> files = new TreeMap<>();
        if (Files.isDirectory(at)) {
            Path dir = at.resolve(prefix);
            if (!Files.isDirectory(dir)) return files;
            try (Stream<Path> entries = Files.list(dir)) {
                for (Path file : entries.filter(Files::isRegularFile).toList()) files.put(file.getFileName().toString(), Files.readString(file));
            }
        } else if (Files.isRegularFile(at)) {
            try (JarFile jar = new JarFile(at.toFile(), false)) {
                for (Enumeration<JarEntry> all = jar.entries(); all.hasMoreElements(); ) {
                    JarEntry e = all.nextElement();
                    String rest = e.getName().startsWith(prefix) ? e.getName().substring(prefix.length()) : "";
                    if (e.isDirectory() || rest.isEmpty() || rest.contains("/")) continue;
                    try (InputStream in = jar.getInputStream(e)) {
                        files.put(rest, new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
            }
        }
        return files;
    }
}

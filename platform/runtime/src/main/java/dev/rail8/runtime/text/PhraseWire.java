package dev.rail8.runtime.text;

import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.api.text.Phrase;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

/**
 * Phrases as the admin API sends them, and the {@code names} table a screen shows their references with.
 *
 * <p>A phrase is {@code {namespace, scheme?, code, template, values, refs, cause?}}. {@code scheme} is the adapter a
 * component's phrase came out of, so a screen looks its texts up under it. A reference is
 * {@code {kind, key | keys, field?, scheme?, form?}}; a setting or a choice also names the adapter and the form
 * ({@code connection} or {@code flow}) it belongs to, once both are known.
 *
 * <p>The table {@code names} has one entry per reference key: {@code setting:<scheme>:<form>:<field>} gives
 * {@code {label, labelKey}}, {@code choice:<scheme>:<form>:<field>:<value>} also gives {@code choiceLabel} and
 * {@code choiceLabelKey}, and {@code connection:<key>}, {@code system:<key>}, {@code partner:<key>}, {@code flow:<id>} and
 * {@code package:<name>} give {@code {name}}. A setting or choice the adapter does not describe has no entry.
 *
 * @since 0.5
 */
public final class PhraseWire {

    /** The forms a reference to a setting can be in, in the order a form is looked for when none is given. */
    private static final List<String> FORMS = List.of("connection", "flow");
    private static final Set<String> SETTINGS = Set.of("setting", "settings", "choice", "choices");

    private PhraseWire() {
    }

    /**
     * {@code phrase} on the wire.
     *
     * @param phrase the phrase, already scrubbed where its values must be
     * @param stamp  the scheme of the adapter the phrase came out of, set on a component's phrase only; null when none
     * @param scheme the adapter whose settings a platform or check phrase names; null when unknown. A component's phrase
     *               names those of the adapter it came out of.
     * @param form   the form those settings are in; null to take the first of {@code connection} and {@code flow} that has
     *               the setting
     * @param forms  the forms of an adapter by its scheme; null for one the node does not know
     * @param quotes whether a quoted value is kept; one dropped leaves its placeholder without a value
     * @return the phrase's JSON; empty for a malformed phrase
     */
    public static JsonObject phrase(Phrase phrase, @Nullable String stamp, @Nullable String scheme, @Nullable String form,
                                    Function<String, @Nullable Forms> forms, boolean quotes) {
        return wire(phrase.toJson(), stamp, scheme, form, forms, quotes);
    }

    /**
     * A recorded phrase ({@code {namespace, scheme?, code, template, values, refs, cause?}}, as a failure was recorded with it)
     * on the wire, with its quotes: each setting and choice it names also names its adapter and form.
     *
     * @return the phrase's JSON; empty for an empty phrase
     */
    public static JsonObject recorded(Map<String, Object> phrase, Function<String, @Nullable Forms> forms) {
        return wire(phrase, phrase.get("scheme") instanceof String scheme ? scheme : null, null, null, forms, true);
    }

    /**
     * A check problem on the wire: {@code {path, code, message, text, values, refs}}, where {@code text} is the phrase's
     * code; a problem without a phrase is {@code {path, code, message}}.
     *
     * @param scheme the adapter the checked form is of
     * @param form   the form checked: {@code connection} or {@code flow}
     */
    public static JsonObject problem(Settings.Problem problem, String scheme, String form, Function<String, @Nullable Forms> forms) {
        JsonObject out = new JsonObject().put("path", problem.path()).put("code", problem.code()).put("message", problem.message());
        if (problem.phrase() == null) return out;
        JsonObject phrase = phrase(problem.phrase(), null, scheme, form, forms, true);
        return out.put("text", phrase.getString("code")).put("values", phrase.getJsonObject("values")).put("refs", phrase.getJsonObject("refs"));
    }

    /**
     * The {@code names} of every reference in {@code body}: each object under a key {@code refs}, at any depth, holds
     * references by placeholder.
     */
    public static JsonObject names(JsonObject body, Function<String, @Nullable Forms> forms) {
        JsonObject names = new JsonObject();
        collect(body, forms, names);
        return names;
    }

    private static JsonObject wire(Map<String, Object> json, @Nullable String stamp, @Nullable String scheme, @Nullable String form,
                                   Function<String, @Nullable Forms> forms, boolean quotes) {
        JsonObject out = new JsonObject();
        if (json.isEmpty()) return out;
        String namespace = (String) json.get("namespace");
        boolean component = Phrase.COMPONENT.equals(namespace);
        String of = component ? stamp : scheme;   // the adapter whose settings it names
        out.put("namespace", namespace);
        if (component && stamp != null) out.put("scheme", stamp);
        out.put("code", json.get("code")).put("template", json.get("template"));
        JsonObject values = new JsonObject();
        ((Map<?, ?>) json.get("values")).forEach((name, value) -> {
            if (quotes || !(value instanceof Map<?, ?>)) values.put((String) name, value instanceof List<?> l ? new JsonArray(List.copyOf(l)) : value);
        });
        out.put("values", values);
        JsonObject refs = new JsonObject();
        ((Map<?, ?>) json.get("refs")).forEach((name, ref) -> refs.put((String) name, ref((Map<?, ?>) ref, of, form, forms)));
        out.put("refs", refs);
        @SuppressWarnings("unchecked")
        Map<String, Object> cause = (Map<String, Object>) json.get("cause");
        if (cause != null) out.put("cause", wire(cause, cause.get("scheme") instanceof String own ? own : stamp, scheme, form, forms, quotes));
        return out;
    }

    private static JsonObject ref(Map<?, ?> ref, @Nullable String scheme, @Nullable String form, Function<String, @Nullable Forms> forms) {
        JsonObject out = new JsonObject();
        ref.forEach((k, v) -> out.put((String) k, v instanceof List<?> l ? new JsonArray(List.copyOf(l)) : v));
        String kind = out.getString("kind");
        if (scheme == null || !SETTINGS.contains(kind)) return out;
        out.put("scheme", scheme);
        String setting = kind.startsWith("choice") ? out.getString("field") : kind.equals("setting") ? out.getString("key") : first(out.getJsonArray("keys"));
        String in = form != null ? form : formOf(forms.apply(scheme), setting);
        if (in != null) out.put("form", in);
        return out;
    }

    private static @Nullable String first(JsonArray keys) {
        return keys == null || keys.isEmpty() ? null : keys.getString(0);
    }

    private static @Nullable String formOf(@Nullable Forms forms, @Nullable String setting) {
        if (forms == null || setting == null) return null;
        for (String form : FORMS) if (settings(forms, form).has(setting)) return form;
        return null;
    }

    private static Settings settings(Forms forms, String form) {
        return form.equals("connection") ? forms.connection() : forms.flow();
    }

    private static void collect(Object json, Function<String, @Nullable Forms> forms, JsonObject names) {
        if (json instanceof JsonObject o) {
            o.forEach(e -> {
                if (e.getKey().equals("refs") && e.getValue() instanceof JsonObject refs) {
                    refs.forEach(r -> {
                        if (r.getValue() instanceof JsonObject ref) name(ref, forms, names);
                    });
                } else {
                    collect(e.getValue(), forms, names);
                }
            });
        } else if (json instanceof JsonArray a) {
            a.forEach(v -> collect(v, forms, names));
        }
    }

    private static void name(JsonObject ref, Function<String, @Nullable Forms> forms, JsonObject names) {
        String kind = ref.getString("kind");
        List<String> keys = ref.containsKey("keys") ? ref.getJsonArray("keys").stream().map(String::valueOf).toList() : List.of(ref.getString("key"));
        switch (kind) {
            case "setting", "settings" -> {
                for (String key : keys) setting(ref, key, forms, names);
            }
            case "choice", "choices" -> {
                for (String key : keys) choice(ref, key, forms, names);
            }
            default -> {   // an object: its name waits for the configuration to keep one; none is invented
                for (String key : keys) {
                    String at = kind + ":" + key;
                    if (!names.containsKey(at)) names.put(at, new JsonObject().putNull("name"));
                }
            }
        }
    }

    private static void setting(JsonObject ref, String field, Function<String, @Nullable Forms> forms, JsonObject names) {
        Map<?, ?> described = described(ref, field, forms);
        if (described == null) return;
        String scheme = ref.getString("scheme");
        names.put("setting:" + scheme + ":" + ref.getString("form") + ":" + field,
                new JsonObject().put("label", described.get("label")).put("labelKey", scheme + ".field." + field + ".label"));
    }

    private static void choice(JsonObject ref, String value, Function<String, @Nullable Forms> forms, JsonObject names) {
        String field = ref.getString("field");
        Map<?, ?> described = described(ref, field, forms);
        if (described == null) return;
        String scheme = ref.getString("scheme");
        String choiceLabel = null;
        if (described.get("choices") instanceof List<?> choices) {
            for (Object c : choices) {
                if (c instanceof Map<?, ?> choice && value.equals(String.valueOf(choice.get("value")))) choiceLabel = (String) choice.get("label");
            }
        }
        JsonObject name = new JsonObject().put("label", described.get("label")).put("labelKey", scheme + ".field." + field + ".label");
        if (choiceLabel != null) name.put("choiceLabel", choiceLabel).put("choiceLabelKey", scheme + ".field." + field + ".choice." + value);
        names.put("choice:" + scheme + ":" + ref.getString("form") + ":" + field + ":" + value, name);
    }

    /** The description of {@code field} in the form {@code ref} names; null when the reference names no form or the form has no such field. */
    private static @Nullable Map<?, ?> described(JsonObject ref, @Nullable String field, Function<String, @Nullable Forms> forms) {
        String scheme = ref.getString("scheme");
        String form = ref.getString("form");
        if (scheme == null || form == null || field == null || !FORMS.contains(form)) return null;
        Forms of = forms.apply(scheme);
        if (of == null) return null;
        if (!(settings(of, form).toJson().get("fields") instanceof List<?> fields)) return null;
        for (Object f : fields) {
            if (f instanceof Map<?, ?> described && field.equals(described.get("name"))) return described;
        }
        return null;
    }
}

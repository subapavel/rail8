package dev.rail8.runtime.text;

import dev.rail8.api.StepConfig;
import dev.rail8.core.flow.FlowDefinition;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * A step's labels on the admin API's wire: its chain, from the outermost call of a local process to the step. Each element is
 * {@code {"name": <name or null>, "type": <step type>}}, and a call's element also has {@code "process": <key>}. A way of a
 * router is {@code {"name": <name or null>, "way": "when" | "otherwise"}}, and a {@code when} way without a name also has
 * {@code "when": <its condition cut>}.
 *
 * <p>An element's text is its name, else the process a call calls, else its type; a way's is its name, else its {@code when},
 * else {@value FlowDefinition#OTHERWISE_TEXT}: as {@link StepConfig.Label#text()} reads it.
 */
public final class StepChains {

    private StepChains() {}

    /** {@code step}'s chain. */
    public static JsonArray of(StepConfig step) {
        return of(step.labels());
    }

    /** The chain of {@code labels}, from the outermost call: a step's, or a router's way's ({@link FlowDefinition.Way#labels()}). */
    public static JsonArray of(List<StepConfig.Label> labels) {
        JsonArray chain = new JsonArray();
        for (StepConfig.Label label : labels) {
            JsonObject element = new JsonObject().put("name", label.name().orElse(null));
            if (FlowDefinition.WHEN.equals(label.type()) || FlowDefinition.OTHERWISE.equals(label.type())) {
                element.put("way", label.type());
                if (FlowDefinition.WHEN.equals(label.type()) && label.name().isEmpty()) label.process().ifPresent(cut -> element.put("when", cut));
            } else {
                element.put("type", label.type());
                if (FlowDefinition.PROCESS.equals(label.type())) label.process().ifPresent(process -> element.put("process", process));
            }
            chain.add(element);
        }
        return chain;
    }

    /** The texts of {@code chain}'s elements joined by {@code " › "}, as {@link StepConfig#label()} joins them. */
    public static String label(JsonArray chain) {
        return joined(chain, " › ");
    }

    /** The chain at {@code path} in the step labels document {@code document}; null without a document or without an entry. */
    public static @Nullable JsonArray at(@Nullable JsonObject document, String path) {
        return document == null ? null : document.getJsonArray(path);
    }

    private static String joined(JsonArray chain, String between) {
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < chain.size(); i++) {
            JsonObject element = chain.getJsonObject(i);
            if (i > 0) joined.append(between);
            String name = element.getString("name");
            if (name != null) joined.append(name);
            else if (element.containsKey("way")) joined.append(element.getString("when", FlowDefinition.OTHERWISE_TEXT));
            else joined.append(element.getString("process", element.getString("type")));
        }
        return joined.toString();
    }
}

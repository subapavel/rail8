package dev.rail8.runtime.config;

import io.vertx.core.json.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ObjectNamesTest {

    private static final ConfigStore.Label ACME = new ConfigStore.Label(Ref.partner("acme"), "Acme", Optional.empty(), Optional.empty(), false);
    private static final Map<Ref, ConfigStore.Label> HELD = Map.of(
            Ref.connection("acme/erp/rest"), new ConfigStore.Label(Ref.connection("acme/erp/rest"), "REST API", Optional.empty(), Optional.empty(), false),
            Ref.connection("acme/erp/old"), new ConfigStore.Label(Ref.connection("acme/erp/old"), "Old API", Optional.empty(), Optional.empty(), true),
            Ref.system("acme/erp"), new ConfigStore.Label(Ref.system("acme/erp"), "ERP", Optional.empty(), Optional.of(ACME), false),
            Ref.partner("acme"), ACME);

    /** Each set of objects asked for, one per read. */
    private final List<Set<Ref>> reads = new ArrayList<>();
    private final Function<Set<Ref>, Map<Ref, ConfigStore.Label>> labels = refs -> {
        reads.add(Set.copyOf(refs));
        return Map.copyOf(HELD.entrySet().stream().filter(e -> refs.contains(e.getKey()))
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
    };

    private static JsonObject unnamed(String... keys) {
        JsonObject names = new JsonObject();
        for (String key : keys) names.put(key, new JsonObject().putNull("name"));
        return names;
    }

    private static final ObjectNames.Titles TITLES = new ObjectNames.Titles(
            () -> Map.of("orders/in", "Orders in"), () -> Map.of("orders", Optional.of("Orders"), "broken", Optional.empty()));

    @Test
    void objectsOfTheConfigurationTakeTheirNamesAndStatesInOneRead() {
        JsonObject names = unnamed("connection:acme/erp/rest", "connection:acme/erp/old", "connection:acme/erp/gone", "system:acme/erp", "partner:acme");
        names.put("setting:http:connection:url", new JsonObject().put("label", "URL").put("labelKey", "http.field.url.label"));

        ObjectNames.name(names, labels, TITLES);

        assertEquals(List.of(Set.of(Ref.connection("acme/erp/rest"), Ref.connection("acme/erp/old"), Ref.connection("acme/erp/gone"),
                Ref.system("acme/erp"), Ref.partner("acme"))), reads);
        assertEquals(new JsonObject().put("name", "REST API"), names.getJsonObject("connection:acme/erp/rest"));
        assertEquals(new JsonObject().put("name", "Old API").put("state", "removed"), names.getJsonObject("connection:acme/erp/old"));
        assertEquals(new JsonObject().putNull("name").put("state", "missing"), names.getJsonObject("connection:acme/erp/gone"));
        assertEquals(new JsonObject().put("name", "ERP").put("partner", "Acme"), names.getJsonObject("system:acme/erp"));
        assertEquals(new JsonObject().put("name", "Acme"), names.getJsonObject("partner:acme"));
        assertEquals(new JsonObject().put("label", "URL").put("labelKey", "http.field.url.label"), names.getJsonObject("setting:http:connection:url"));
    }

    @Test
    void flowsAndPackagesTakeTheTitlesTheNodeKeeps() {
        JsonObject names = unnamed("flow:orders/in", "flow:orders/gone", "package:orders", "package:broken", "package:gone");

        ObjectNames.name(names, labels, TITLES);

        assertTrue(reads.isEmpty());
        assertEquals(new JsonObject().put("name", "Orders in"), names.getJsonObject("flow:orders/in"));
        assertEquals(new JsonObject().putNull("name").put("state", "removed"), names.getJsonObject("flow:orders/gone"));
        assertEquals(new JsonObject().put("name", "Orders"), names.getJsonObject("package:orders"));
        assertEquals(new JsonObject().putNull("name"), names.getJsonObject("package:broken"));
        assertEquals(new JsonObject().putNull("name").put("state", "removed"), names.getJsonObject("package:gone"));
    }

    @Test
    void aKeyThatIsNoKeyIsLeftWithoutANameAndIsNotRead() {
        JsonObject names = unnamed("connection:acme/erp/re…");

        ObjectNames.name(names, labels, TITLES);

        assertTrue(reads.isEmpty());
        assertEquals(new JsonObject().putNull("name"), names.getJsonObject("connection:acme/erp/re…"));
    }

    @Test
    void anEntryAlreadyNamedOrGivenAStateIsLeftAsItIs() {
        JsonObject names = new JsonObject().put("flow:orders/in", new JsonObject().putNull("name").put("state", "removed"))
                .put("connection:acme/erp/rest", new JsonObject().putNull("name").put("state", "missing"))
                .put("connection:acme/erp/old", new JsonObject().put("name", "Kept"));

        ObjectNames.name(names, labels, TITLES);

        assertTrue(reads.isEmpty());
        assertEquals(new JsonObject().putNull("name").put("state", "removed"), names.getJsonObject("flow:orders/in"));
        assertEquals(new JsonObject().putNull("name").put("state", "missing"), names.getJsonObject("connection:acme/erp/rest"));
        assertEquals(new JsonObject().put("name", "Kept"), names.getJsonObject("connection:acme/erp/old"));
    }

    @Test
    void withoutAConfigurationNoObjectIsCalledMissing() {
        JsonObject names = unnamed("connection:acme/erp/rest");

        ObjectNames.name(names, null, TITLES);

        assertEquals(new JsonObject().putNull("name"), names.getJsonObject("connection:acme/erp/rest"));
    }

    @Test
    void theObjectsOfTwoTablesAreReadTogether() {
        JsonObject names = unnamed("connection:acme/erp/rest");
        Set<Ref> more = Set.of(Ref.system("acme/erp"));

        Map<Ref, ConfigStore.Label> read = ObjectNames.read(names, more, labels);
        ObjectNames.fill(names, read, TITLES);

        assertEquals(List.of(Set.of(Ref.connection("acme/erp/rest"), Ref.system("acme/erp"))), reads);
        assertTrue(read.containsKey(Ref.system("acme/erp")));
        assertEquals(new JsonObject().put("name", "REST API"), names.getJsonObject("connection:acme/erp/rest"));
    }
}

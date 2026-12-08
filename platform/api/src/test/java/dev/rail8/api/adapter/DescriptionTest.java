package dev.rail8.api.adapter;

import dev.rail8.api.CredentialKind;
import dev.rail8.api.Secret;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DescriptionTest {

    static final Field<String> URL = Field.text("url", "URL", "Where to send.").required().out().server();
    static final Field<Long> TIMEOUT = Field.integer("timeoutMs", "Timeout", "How long.").byDefault(30_000).out();
    static final Field<String> DIR = Field.text("directory", "Directory", "What to hold.").required().in();
    static final Field<String> HOST = Field.text("host", "Host", "Where to listen.").byDefault("0.0.0.0").in();
    static final Field<Long> PORT = Field.integer("port", "Port", "Which port.").required().in();

    static final Forms BOTH_WAYS = new Forms(Settings.of(URL, TIMEOUT), Settings.of(HttpIngress.ADDRESS),
            Map.of(Direction.IN, Forms.Reach.NO_CONNECTION, Direction.OUT, Forms.Reach.CONNECTION));

    static Description.Builder webhook() {
        return Description.of("webhook", Adapter.API).forms(BOTH_WAYS)
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).onNodePort().presents(CredentialKind.BASIC))
                .send(SendSide.of(Exchange.REQUEST_REPLY).target(URL).logins(Login.NONE));
    }

    @Test
    void aDescriptionKeepsWhatItWasGiven() {
        Description d = webhook().build();
        assertEquals("webhook", d.type());
        assertEquals("0.5", d.api());
        assertEquals(BOTH_WAYS, d.forms());
        ReceiveSide in = d.receive().orElseThrow();
        assertEquals(Mode.LISTENS, in.mode());
        assertEquals(Exchange.BOTH, in.exchange());
        assertTrue(in.isOnNodePort());
        assertEquals(Set.of(CredentialKind.BASIC), in.presentedKinds());
        SendSide out = d.send().orElseThrow();
        assertEquals(Exchange.REQUEST_REPLY, out.exchange());
        assertEquals(URL, out.targetUrl().orElseThrow());
        assertEquals(Set.of(Login.NONE), out.loginMethods());
    }

    @Test
    void aSendSideKeepsTheRetryConditionsItOffers() {
        RetryCondition down = RetryCondition.of("down", "Partner down").byDefault();
        RetryCondition status = RetryCondition.coded("status", "Status code", 100, 599).byDefault("429,500-599");
        RetryCondition refused = RetryCondition.coded("refused", "Refused", 0, 9);
        SendSide out = webhook().send(SendSide.of(Exchange.REQUEST_REPLY).target(URL).retryOn(down, status, refused)).build().send().orElseThrow();
        assertEquals(List.of(down, status, refused), out.retryConditions());
        assertTrue(down.isDefault());
        assertFalse(down.coded());
        assertEquals(Optional.of("429,500-599"), status.defaultCodes());
        assertEquals(100, status.min());
        assertEquals(599, status.max());
        assertFalse(refused.isDefault());
        assertEquals(List.of(), SendSide.of(Exchange.ONE_WAY).retryConditions(), "a side offers none unless it says so");
    }

    @Test
    void aBadRetryConditionIsRefusedAtTheBuild() {
        Map<String, RetryCondition[]> bad = new LinkedHashMap<>();
        bad.put("is not lower-case letters", new RetryCondition[] {RetryCondition.of("Down", "Down")});
        bad.put("is not lower-case letters ", new RetryCondition[] {RetryCondition.of("a".repeat(33), "Long")});
        bad.put("is given twice", new RetryCondition[] {RetryCondition.of("down", "Down"), RetryCondition.of("down", "Down again")});
        bad.put("more than 16 retry conditions", IntStream.rangeClosed(1, 17).mapToObj(i -> RetryCondition.of("c" + i, "C" + i)).toArray(RetryCondition[]::new));
        bad.put("the bounds are from 0 to", new RetryCondition[] {RetryCondition.coded("status", "Status", 600, 100)});
        bad.put("the bounds are from 0 to ", new RetryCondition[] {RetryCondition.coded("status", "Status", -1, 100)});
        bad.put("the default codes '99'", new RetryCondition[] {RetryCondition.coded("status", "Status", 100, 599).byDefault("99")});
        bad.put("the default codes '500-400'", new RetryCondition[] {RetryCondition.coded("status", "Status", 100, 599).byDefault("500-400")});
        bad.put("the default codes 'all'", new RetryCondition[] {RetryCondition.coded("status", "Status", 100, 599).byDefault("all")});
        bad.put("takes no codes, but its default names some", new RetryCondition[] {RetryCondition.of("down", "Down").byDefault("1")});
        bad.put("on the default list without its codes", new RetryCondition[] {RetryCondition.coded("status", "Status", 100, 599).byDefault()});
        bad.put("is blank", new RetryCondition[] {RetryCondition.of("down", " ")});
        bad.put("holds a brace", new RetryCondition[] {RetryCondition.of("down", "Down {x}")});
        bad.put("holds a control character", new RetryCondition[] {RetryCondition.of("down", "Down\n")});
        bad.put("is over 64 characters", new RetryCondition[] {RetryCondition.of("down", "D".repeat(65))});
        List<String> notRefused = new ArrayList<>();
        bad.forEach((says, conditions) -> {
            try {
                webhook().send(SendSide.of(Exchange.REQUEST_REPLY).target(URL).retryOn(conditions)).build();
                notRefused.add(says + ": built");
            } catch (IllegalArgumentException e) {
                if (!e.getMessage().contains(says.strip())) notRefused.add(says + ": " + e.getMessage());
            }
        });
        assertEquals(List.of(), notRefused);
        assertEquals(16, webhook().send(SendSide.of(Exchange.REQUEST_REPLY).target(URL).retryOn(IntStream.rangeClosed(1, 16)
                .mapToObj(i -> RetryCondition.coded("c" + i, "C" + i, 0, 999_999_999L).byDefault("0,7-9,999999999")).toArray(RetryCondition[]::new)))
                .build().send().orElseThrow().retryConditions().size(), "sixteen conditions within their bounds are taken");
    }

    @Test
    void aSideIsImmutable() {
        ReceiveSide plain = ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY);
        plain.presents(CredentialKind.API_KEY).onNodePort();
        assertEquals(Set.of(), plain.presentedKinds());
        assertFalse(plain.isOnNodePort());
        SendSide send = SendSide.of(Exchange.ONE_WAY);
        send.logins(Login.BASIC).target(URL);
        assertEquals(Set.of(), send.loginMethods());
        assertTrue(send.targetUrl().isEmpty());
    }

    @Test
    void theTypeAndTheApiHaveTheirForms() {
        for (String type : List.of("Web", "1web", "web_hook", "a".repeat(33), "mock", "rail8", "step")) {
            assertThrows(IllegalArgumentException.class, () -> Description.of(type, Adapter.API).forms(BOTH_WAYS)
                    .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).onNodePort())
                    .send(SendSide.of(Exchange.ONE_WAY)).build(), type);
        }
        assertThrows(IllegalArgumentException.class, () -> Description.of("webhook", "five").forms(BOTH_WAYS)
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH)).send(SendSide.of(Exchange.ONE_WAY)).build());
    }

    @Test
    void everyProblemIsNamedAtOnce() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Description.of("Bad", "x").build());
        assertTrue(e.getMessage().contains("the type 'Bad'"), e.getMessage());
        assertTrue(e.getMessage().contains("the api version 'x'"), e.getMessage());
        assertTrue(e.getMessage().contains("no side"), e.getMessage());
        assertTrue(e.getMessage().contains("no forms"), e.getMessage());
    }

    @Test
    void theSidesMatchTheDirectionsTheFormsServe() {
        IllegalArgumentException noSend = assertThrows(IllegalArgumentException.class, () -> Description.of("webhook", Adapter.API)
                .forms(BOTH_WAYS).receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).onNodePort()).build());
        assertTrue(noSend.getMessage().contains("no send side"), noSend.getMessage());
        Forms inOnly = new Forms(Settings.NONE, Settings.of(HttpIngress.ADDRESS), Map.of(Direction.IN, Forms.Reach.NO_CONNECTION));
        IllegalArgumentException noOut = assertThrows(IllegalArgumentException.class, () -> Description.of("webhook", Adapter.API)
                .forms(inOnly).receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).onNodePort()).send(SendSide.of(Exchange.ONE_WAY)).build());
        assertTrue(noOut.getMessage().contains("do not serve the out direction"), noOut.getMessage());
    }

    @Test
    void aFieldASideNamesIsInItsFormAndServesItsDirection() {
        Field<String> stray = Field.text("elsewhere", "Elsewhere", "Not in a form.").out();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> webhook().send(SendSide.of(Exchange.ONE_WAY).target(stray)).build());
        assertTrue(e.getMessage().contains("target: field 'elsewhere' is not in the connection form"), e.getMessage());
        IllegalArgumentException wrongForm = assertThrows(IllegalArgumentException.class,
                () -> webhook().send(SendSide.of(Exchange.ONE_WAY).internal(URL)).build());
        assertTrue(wrongForm.getMessage().contains("internal: field 'url' is not in the flow form"), wrongForm.getMessage());
        Forms listening = new Forms(Settings.NONE, Settings.of(HOST, PORT, Field.text("other", "Other", "Out only.").out()),
                Map.of(Direction.IN, Forms.Reach.NO_CONNECTION, Direction.OUT, Forms.Reach.NO_CONNECTION));
        Description own = Description.of("tcp", Adapter.API).forms(listening)
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY).listensOn(HOST, PORT)).send(SendSide.of(Exchange.ONE_WAY)).build();
        assertEquals(PORT, own.receive().orElseThrow().listenPort().orElseThrow());
        Field<String> outOnly = Field.text("other", "Other", "Out only.").out();
        IllegalArgumentException wrongWay = assertThrows(IllegalArgumentException.class, () -> Description.of("tcp", Adapter.API).forms(listening)
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY).internal(outOnly)).send(SendSide.of(Exchange.ONE_WAY)).build());
        assertTrue(wrongWay.getMessage().contains("internal: field 'other' does not serve the in direction"), wrongWay.getMessage());
    }

    @Test
    void aPlaceBelongsToASideThatHoldsOne() {
        Field<Secret> password = Field.secret("password", "Password", "The login.").in();
        Field<String> server = Field.text("server", "Server", "Where.").required().server().in();
        Forms held = new Forms(Settings.of(server, password), Settings.of(DIR),
                Map.of(Direction.IN, Forms.Reach.CONNECTION));
        Description ok = Description.of("queue", Adapter.API).forms(held)
                .receive(ReceiveSide.of(Mode.CONNECTION, Exchange.ONE_WAY).place(server, DIR)).build();
        assertEquals(List.of(server, DIR), ok.receive().orElseThrow().placeFields());
        IllegalArgumentException none = assertThrows(IllegalArgumentException.class, () -> Description.of("queue", Adapter.API).forms(held)
                .receive(ReceiveSide.of(Mode.CONNECTION, Exchange.ONE_WAY)).build());
        assertTrue(none.getMessage().contains("a CONNECTION receive side names its place"), none.getMessage());
        IllegalArgumentException listening = assertThrows(IllegalArgumentException.class, () -> Description.of("queue", Adapter.API).forms(held)
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY).place(DIR)).build());
        assertTrue(listening.getMessage().contains("a receive side that listens holds no place"), listening.getMessage());
        IllegalArgumentException port = assertThrows(IllegalArgumentException.class, () -> Description.of("queue", Adapter.API).forms(held)
                .receive(ReceiveSide.of(Mode.CONNECTION, Exchange.ONE_WAY).place(DIR).onNodePort()).build());
        assertTrue(port.getMessage().contains("its mode is CONNECTION"), port.getMessage());
    }

    @Test
    void aSideListensOnOnePortOnly() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> webhook()
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH).onNodePort().listensOn(HOST, PORT)).build());
        assertTrue(e.getMessage().contains("both on the node's HTTP port and on a port of its own"), e.getMessage());
    }

    @Test
    void aFieldIsTypedByItsValueAndKnowsWhetherItIsAlwaysSet() {
        assertTrue(URL.alwaysSet(), "required and always shown");
        assertTrue(TIMEOUT.alwaysSet(), "a default");
        assertFalse(Field.text("note", "Note", "Optional.").alwaysSet());
        Field<String> mode = Field.choice("mode", "Mode", "Which.", new dev.rail8.api.settings.Choice("a", "A"), new dev.rail8.api.settings.Choice("b", "B"))
                .byDefault("a");
        assertFalse(Field.text("hidden", "Hidden", "Shown sometimes.").required().visibleWhen("mode", "b").alwaysSet(),
                "a required field that is hidden is unset");
        assertTrue(mode.alwaysSet());
        assertTrue(TIMEOUT.serves(Direction.OUT));
        assertFalse(TIMEOUT.serves(Direction.IN));
        Field<Boolean> flag = Field.bool("flag", "Flag", "Yes or no.");
        assertFalse(flag.alwaysSet());
    }
}

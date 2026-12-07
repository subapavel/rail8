package dev.rail8.testkit;

import dev.rail8.api.Envelope;
import dev.rail8.api.NackException;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Dispatch;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.adapter.Use;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Ref;
import io.vertx.core.Future;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.testkit.engine.EngineTestKit;
import org.junit.platform.testkit.engine.Events;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectMethod;

/**
 * The suite checks each phrase an adapter says against what its description declares: the outermost phrase of a failure the
 * suite receives, when it is the component's own and well formed, must be declared under its code with the same template.
 * Its cause is another's and is not checked.
 */
class DeclaredPhrasesTest {

    static final String TEMPLATE = "HTTP {status} from {connection}";

    static Description declaring(Map<String, String> phrases) {
        Description.Builder b = Description.of("memory", Adapter.API).title("In memory").forms(FORMS)
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH)).send(SendSide.of(Exchange.BOTH));
        phrases.forEach(b::phrase);
        return b.build();
    }

    static final Forms FORMS = new Forms(Settings.of(InMemoryAdapter.PARTNER), Settings.of(InMemoryAdapter.QUEUE),
            Map.of(Direction.IN, Forms.Reach.NO_CONNECTION, Direction.OUT, Forms.Reach.CONNECTION));

    static Phrase statusFrom(String template) {
        return Phrase.of("status-from", template, "status", 503, "connection", Ref.connection("partner"));
    }

    @Test
    void aDeclaredPhraseSaidWithItsTemplatePasses() {
        assertDoesNotThrow(() -> DeclaredPhrases.check(declaring(Map.of("status-from", TEMPLATE)), statusFrom(TEMPLATE)));
    }

    @Test
    void aPhraseTheAdapterDoesNotDeclareFailsNamingItsCode() {
        assertEquals("adapter memory said phrase 'status-from' it does not declare", assertThrows(AssertionError.class,
                () -> DeclaredPhrases.check(declaring(Map.of()), statusFrom(TEMPLATE))).getMessage());
    }

    @Test
    void aPhraseSaidWithAnotherTemplateFailsNamingBoth() {
        assertEquals("adapter memory said phrase 'status-from' with the template 'HTTP {status} via {connection}', not the declared "
                + "'" + TEMPLATE + "'", assertThrows(AssertionError.class, () -> DeclaredPhrases.check(
                        declaring(Map.of("status-from", TEMPLATE)), statusFrom("HTTP {status} via {connection}"))).getMessage());
    }

    @Test
    void nothingIsCheckedOfNoPhraseAMalformedOneOrOneOfThePlatform() {
        Description none = declaring(Map.of());
        assertDoesNotThrow(() -> DeclaredPhrases.check(none, null));
        assertDoesNotThrow(() -> DeclaredPhrases.check(none, Phrase.of("status-from", "{missing}")));
        Phrase required = Settings.of(InMemoryAdapter.QUEUE).check(Map.of(), Direction.IN).getFirst().phrase();
        assertEquals(Phrase.CHECK, required.namespace(), "fixture: a phrase of the settings check");
        assertDoesNotThrow(() -> DeclaredPhrases.check(none, required));
    }

    @Test
    void theOutermostPhraseOfAFailureIsTheOneSaidAndItsCauseIsNot() {
        NackException inner = new NackException(statusFrom(TEMPLATE), true);
        NackException outer = new NackException(Phrase.of("call-failed", "the call failed").because(inner.phrase()), false);
        assertSame(outer.phrase(), DeclaredPhrases.said(outer));
        assertSame(outer.phrase(), DeclaredPhrases.said(new CompletionException(new IllegalStateException("wrapped", outer))),
                "a wrapper that says no phrase is looked through");
        assertNull(DeclaredPhrases.said(new NackException("words alone", true)), "a failure of words alone says no phrase");
        assertNull(DeclaredPhrases.said(new IllegalStateException("no phrase anywhere")));
        assertNull(DeclaredPhrases.said(null));
    }

    /** An in-memory adapter of {@link #declaring} whose send, when it fails, fails with {@code said}. */
    static final class Saying implements Sends {
        final InMemoryAdapter adapter;
        final Phrase said;

        Saying(Description description, Phrase said) {
            this.adapter = new InMemoryAdapter(description, InMemoryAdapter.QUEUE, InMemoryAdapter.PARTNER);
            this.said = said;
        }

        @Override public Description describe() { return adapter.describe(); }

        @Override public void begin(AdapterScope scope) { adapter.begin(scope); }

        @Override public Future<Void> end() { return adapter.end(); }

        @Override
        public Send send(ConnectionScope connection) {
            Send part = adapter.send(connection);
            return new Send() {
                @Override public Future<Envelope> send(Envelope out, Use use, Dispatch message) {
                    return part.send(out, use, message).recover(late -> Future.failedFuture(new NackException(said, true)));
                }

                @Override public Future<Void> prepare() { return part.prepare(); }

                @Override public Future<Void> close() { return part.close(); }
            };
        }
    }

    /** The suite's send cases over {@link Saying}. */
    abstract static class SayingSuite extends AdapterContract {
        abstract Saying saying();

        @Override protected Adapter adapter() { return saying(); }

        @Override protected Map<String, Object> connectionValues() { return Map.of(InMemoryAdapter.PARTNER.name(), "billing"); }

        @Override protected SendPartner partner(Sends adapter) { return ((Saying) adapter).adapter.partner("billing"); }
    }

    static class SaysWhatItDeclares extends SayingSuite {
        @Override Saying saying() { return new Saying(declaring(Map.of("status-from", TEMPLATE)), statusFrom(TEMPLATE)); }
    }

    static class SaysWhatItDoesNotDeclare extends SayingSuite {
        @Override Saying saying() { return new Saying(declaring(Map.of()), statusFrom(TEMPLATE)); }
    }

    static class SaysAnotherTemplate extends SayingSuite {
        @Override Saying saying() { return new Saying(declaring(Map.of("status-from", "HTTP {status} via {connection}")), statusFrom(TEMPLATE)); }
    }

    static class HasNoTitle extends SayingSuite {
        @Override Saying saying() {
            return new Saying(Description.of("memory", Adapter.API).forms(FORMS).receive(ReceiveSide.of(Mode.LISTENS, Exchange.BOTH))
                    .send(SendSide.of(Exchange.BOTH)).build(), statusFrom(TEMPLATE));
        }
    }

    /** What the case {@code name} of {@code suite} failed with; empty when it passed. */
    static List<String> failures(Class<?> suite, String name) {
        Events cases = EngineTestKit.engine("junit-jupiter").selectors(selectMethod(suite, name)).execute().testEvents();
        assertEquals(1, cases.started().count(), name + " ran");
        return cases.failed().stream().map(e -> e.getPayload(TestExecutionResult.class).flatMap(TestExecutionResult::getThrowable)
                .orElseThrow().getMessage()).toList();
    }

    @Test
    void theSuiteFailsACaseInWhichTheAdapterSaysAPhraseItDoesNotDeclare() {
        assertEquals(List.of(), failures(SaysWhatItDeclares.class, "aSendStillOpenAtItsDeadlineIsCutAndFailsRetryably"));
        assertEquals(List.of("adapter memory said phrase 'status-from' it does not declare"),
                failures(SaysWhatItDoesNotDeclare.class, "aSendStillOpenAtItsDeadlineIsCutAndFailsRetryably"));
        assertEquals(List.of("adapter memory said phrase 'status-from' with the template '" + TEMPLATE + "', not the declared "
                + "'HTTP {status} via {connection}'"), failures(SaysAnotherTemplate.class, "aSendStillOpenAtItsDeadlineIsCutAndFailsRetryably"));
    }

    @Test
    void theSuiteFailsAnAdapterWithoutATitle() {
        assertEquals(List.of(), failures(SaysWhatItDeclares.class, "theAdapterHasATitle"));
        assertEquals(List.of("adapter memory declares no title"), failures(HasNoTitle.class, "theAdapterHasATitle"));
    }
}

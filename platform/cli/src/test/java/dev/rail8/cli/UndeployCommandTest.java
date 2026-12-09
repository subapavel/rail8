package dev.rail8.cli;

import dev.rail8.cli.CliRuns.Ran;
import dev.rail8.testkit.Ports;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static dev.rail8.cli.CliRuns.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code rail8 undeploy <package> --expect <commit|any> [--admin URL]} sends {@code DELETE <admin>/admin/packages/<package>?expect=<state>}
 * with no body; the bearer token and the admin URL are read as {@code rail8 deploy} reads them. It prints the node's answer body
 * and exits 0 on a 2xx, 1 on any other status or an unreachable node, 2 on a usage error (nothing sent then). The node is a
 * {@link StubAdmin} on an ephemeral loopback port.
 */
class UndeployCommandTest {

    static final String TOKEN = "undeploy-test-token-5c1e";
    static final String RECORDED = "89abcdef0123456789abcdef0123456789abcdef";
    static final String ANSWER = "{\"name\":\"demo\",\"version\":\"1.0.0\",\"flowsRemoved\":[\"demo/invoice-sync\"]}";

    final List<StubAdmin> stubs = new ArrayList<>();

    @AfterEach
    void stopStubs() {
        stubs.forEach(StubAdmin::close);
    }

    StubAdmin stub() throws IOException {
        StubAdmin s = new StubAdmin();
        stubs.add(s);
        return s;
    }

    /**
     * The token in the environment: one DELETE of the package, the expected state its one query parameter, no body,
     * {@code Authorization: Bearer <token>}; the answer's body is printed, the token never.
     */
    @Test
    void deletesThePackageExpectingTheGivenStateAndPrintsTheAnswer() throws Exception {
        StubAdmin admin = stub().answer(200, ANSWER);

        Ran ran = run(Map.of("RAIL8_TOKEN", TOKEN), "undeploy", "demo", "--expect", RECORDED, "--admin", admin.url());

        assertEquals(0, ran.exit(), ran.toString());
        StubAdmin.Request delete = admin.only();
        assertEquals("DELETE", delete.method());
        assertEquals("/admin/packages/demo", delete.path());
        assertEquals("expect=" + RECORDED, delete.query());
        assertEquals(0, delete.body().length, "no body");
        assertEquals(List.of("Bearer " + TOKEN), delete.header("authorization"));
        assertTrue(ran.out().contains(ANSWER), "the answer's body is printed: " + ran);
        assertFalse(ran.out().contains(TOKEN) || ran.err().contains(TOKEN), "the token is never printed: " + ran);
    }

    /**
     * {@code --expect}, before or after the package, goes as it is given, {@code any} as well as a commit, and so does a value of
     * another shape, encoded for the query: the node judges it. Without RAIL8_ADMIN or a token, the URL is RAIL8_ADMIN's
     * default and no header is sent.
     */
    @Test
    void theExpectedStateGoesAsGiven() throws Exception {
        StubAdmin admin = stub();
        List<String> given = List.of("any", RECORDED, "none", "a b&c");

        for (String expect : given) {
            Ran ran = run(Map.of("RAIL8_ADMIN", admin.url()), "undeploy", "--expect", expect, "demo");
            assertEquals(0, ran.exit(), expect + ": " + ran);
        }

        assertEquals(List.of("expect=any", "expect=" + RECORDED, "expect=none", "expect=a+b%26c"),
                admin.requests().stream().map(StubAdmin.Request::query).toList(), "one DELETE per run, and no read of the state before it");
        assertEquals(List.of(), admin.requests().getFirst().header("authorization"), "no token, no Authorization header");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(ints = {302, 400, 401, 403, 404, 409, 412, 500, 503})
    void non2xxExit1(int status) throws Exception {
        String body = "{\"error\":\"refused with " + status + "\"}";
        StubAdmin admin = stub().answer(status, body);

        Ran ran = run(Map.of(), "undeploy", "demo", "--expect", "any", "--admin", admin.url());

        assertEquals(1, ran.exit(), status + ": " + ran);
        assertTrue(ran.out().contains(body), "the answer's body is printed: " + ran);
        assertEquals(1, admin.requests().size(), "sent once, never retried");
    }

    @Test
    void unreachableExit1() throws Exception {
        Ran ran = run(Map.of(), "undeploy", "demo", "--expect", "any", "--admin", "http://127.0.0.1:" + Ports.free());

        assertEquals(1, ran.exit(), ran.toString());
        assertFalse(ran.err().isBlank(), "stderr says the node could not be reached: " + ran);
    }

    static Stream<List<String>> usageErrors() {
        return Stream.of(List.of("undeploy"), List.of("undeploy", "--expect", "any"), List.of("undeploy", "demo"),
                List.of("undeploy", "demo", "shop", "--expect", "any"), List.of("undeploy", "demo", "--expect"),
                List.of("undeploy", "demo", "--expect", " "), List.of("undeploy", "demo", "--expect", "any", "--expect", "any"),
                List.of("undeploy", "demo", "--expect", "any", "--admin"), List.of("undeploy", "demo", "--expect", "any", "--check"),
                List.of("undeploy", " ", "--expect", "any"), List.of("undeploy", "demo", "--expect", "any", "--token", TOKEN));
    }

    /**
     * A usage error — no package, a second one, no {@code --expect}, an option without its value or given twice, an unknown option
     * ({@code --check} and {@code --token} among them), a blank argument — sends nothing.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("usageErrors")
    void usageErrorsExit2AndSendNothing(List<String> args) throws Exception {
        StubAdmin admin = stub();

        Ran ran = run(Map.of("RAIL8_ADMIN", admin.url()), args.toArray(String[]::new));

        assertEquals(2, ran.exit(), ran.toString());
        assertEquals("", ran.out(), ran.toString());
        assertFalse(ran.err().isBlank(), "usage on stderr: " + ran);
        assertEquals(List.of(), admin.requests(), "nothing sent");
    }
}

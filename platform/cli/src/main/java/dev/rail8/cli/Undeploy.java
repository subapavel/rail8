package dev.rail8.cli;

import java.io.PrintStream;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * {@code rail8 undeploy <package> --expect <commit|any> [--admin URL]}: {@code DELETE <admin>/admin/packages/<package>?expect=<state>}
 * through {@link AdminApi}, the admin URL and the bearer token read as {@link Deploy} reads them. The expected state is what the
 * caller wrote: the commit the pool records for the package, or {@code any} to undeploy whatever it records; the command fills in
 * no default and never reads the state itself, and the node judges it. Prints the node's answer body; exit 0 on a 2xx, 1 on any
 * other status (a 412 for another state is one) or a node that cannot be reached, 2 on a usage error (nothing sent).
 */
final class Undeploy {

    /** An undeploy answers once its flows stopped; the node bounds that by its stop deadline, this bounds the wait. */
    private static final Duration ANSWER = Duration.ofMinutes(5);

    private Undeploy() {}

    /**
     * The arguments of {@code rail8 undeploy} after its name ({@code args[0]}).
     *
     * @param name the package's name
     * @param expect {@code --expect}: the state the undeploy expects, as the caller wrote it
     * @param admin {@code --admin}, when given
     */
    record Arguments(String name, String expect, Optional<String> admin) {}

    /** The arguments {@code args} give; a {@link Cli.Usage} unless they are one package and {@code --expect}, each option at most once. */
    static Arguments arguments(String[] args) {
        String name = null;
        String expect = null;
        String admin = null;
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            if (arg.equals("--expect")) {
                if (i + 1 == args.length || args[i + 1].isBlank()) throw new Cli.Usage("undeploy: --expect needs a value: the commit the pool records, or any");
                if (expect != null) throw new Cli.Usage("undeploy: --expect is given twice");
                expect = args[++i];
            } else if (arg.equals("--admin")) {
                if (i + 1 == args.length || args[i + 1].isBlank()) throw new Cli.Usage("undeploy: --admin needs a value");
                if (admin != null) throw new Cli.Usage("undeploy: --admin is given twice");
                admin = args[++i];
            } else if (arg.startsWith("--")) {
                throw new Cli.Usage("undeploy: unknown option " + arg);
            } else if (arg.isBlank()) {
                throw new Cli.Usage("undeploy: a blank argument");
            } else if (name != null) {
                throw new Cli.Usage("undeploy: one package, not also '" + arg + "'");
            } else {
                name = arg;
            }
        }
        if (name == null) throw new Cli.Usage("undeploy: the package is needed");
        if (expect == null) {
            throw new Cli.Usage("undeploy: --expect names the state the undeploy expects: the commit the pool records for the package, "
                    + "or any to undeploy whatever it records");
        }
        return new Arguments(name, expect, Optional.ofNullable(admin));
    }

    static int run(Arguments arguments, Map<String, String> env, PrintStream out, PrintStream err) {
        Optional<String> token = AdminApi.token("undeploy", env);
        AdminApi admin = AdminApi.of("undeploy", arguments.admin(), env);
        String path = "/admin/packages/" + URLEncoder.encode(arguments.name(), StandardCharsets.UTF_8).replace("+", "%20")
                + "?expect=" + URLEncoder.encode(arguments.expect(), StandardCharsets.UTF_8);
        HttpResponse<String> answer;
        try {
            answer = admin.delete(path, token, ANSWER);
        } catch (AdminApi.NoAnswer unreachable) {
            err.println("rail8 undeploy: " + unreachable.getMessage());
            return 1;
        }
        out.println(answer.body());
        return answer.statusCode() / 100 == 2 ? 0 : 1;
    }
}

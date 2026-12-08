package dev.rail8.bench;

import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Tuple;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The callers of the access bench, written straight into Postgres: a technical account each, with a token that lives a day, and
 * what its authentication statement reads.
 * <ul>
 *   <li>{@code whole}: the developer and the operator held directly, over the whole installation;</li>
 *   <li>{@code prefix-few}: the developer over {@code package:ben*}, which matches the bench's one package;</li>
 *   <li>{@code prefix-none}: the developer over {@code package:zz-*}, which matches nothing;</li>
 *   <li>{@code many-groups}: a member by hand of 32 groups that each hold the same three assignments;</li>
 *   <li>{@code at-limit}: every limit of the access model at once: 100 assignments of its own, 32 groups of 100 assignments
 *       each, the assignments naming 200 roles of one's own of 256 actions each and 200 teams of 100 owner marks each, the
 *       administrator of all 200 teams, and 500 protected objects.</li>
 * </ul>
 */
final class AccessCallers {

    /** The callers' names, as the bench's states name them. */
    static final List<String> NAMES = List.of("whole", "prefix-few", "prefix-none", "many-groups", "at-limit");

    static final int GROUPS = 32;
    static final int ASSIGNMENTS = 100;
    static final int ROLES = 200;
    static final int ROLE_ACTIONS = 256;
    static final int TEAMS = 200;
    static final int MARKS = 100;
    static final int PROTECTED = 500;

    /** The action ids a role of one's own may hold, cycled to fill a role to {@link #ROLE_ACTIONS}. */
    private static final List<String> OWN_ROLE_ACTIONS = List.of("message.read", "message.body", "message.retry", "message.cancel",
            "work.release", "work.discard", "deployment.read", "deployment.uses", "package.deploy", "package.undeploy", "secret.list",
            "config.read", "config.run", "package.use", "connection.use", "secret.use", "address.serve", "address.call", "git.read",
            "module.call", "feed.repair", "access.read");

    private AccessCallers() {}

    /** The account of {@code caller}. */
    static String account(String caller) {
        return "bench-" + caller;
    }

    /**
     * Writes every caller into the database of {@code pool}, which holds no user, group, role, team or mark yet: the token of
     * each caller by name.
     */
    static Map<String, String> seed(Pool pool) {
        Map<String, String> tokens = new LinkedHashMap<>();
        SecureRandom random = new SecureRandom();
        for (String caller : NAMES) {
            long user = pool.preparedQuery("insert into users (name, kind, source, created_at, created_by) values ($1, 'technical', 'rail8', now(), 'bench')"
                    + " returning id").execute(Tuple.of(account(caller))).await().iterator().next().getLong(0);
            tokens.put(caller, token(pool, user, random));
            switch (caller) {
                case "whole" -> run(pool, "insert into direct_roles (user_id, role, scope, granted_at, granted_by, granted_via)"
                        + " select $1, r, 'installation', now(), 'bench', 'session' from unnest(array['developer', 'operator']) r", Tuple.of(user));
                case "prefix-few" -> assign(pool, user, "ben*");
                case "prefix-none" -> assign(pool, user, "zz-*");
                case "many-groups" -> manyGroups(pool, user);
                case "at-limit" -> atLimit(pool, user);
                default -> throw new IllegalStateException(caller);
            }
        }
        return tokens;
    }

    private static void assign(Pool pool, long user, String pattern) {
        run(pool, "insert into assignments (user_id, role, kind, pattern, granted_at, granted_by) values ($1, 'developer', 'package', $2, now(), 'bench')",
                Tuple.of(user, pattern));
    }

    private static void manyGroups(Pool pool, long user) {
        run(pool, "insert into groups (name, created_at, created_by) select 'mg-' || g, now(), 'bench' from generate_series(1, $1) g", Tuple.of(GROUPS));
        run(pool, "insert into group_members (group_id, user_id, source, added_at, added_by) select id, $1, 'rail8', now(), 'bench' from groups"
                + " where name like 'mg-%'", Tuple.of(user));
        run(pool, "insert into assignments (group_id, role, kind, pattern, granted_at, granted_by)"
                + " select g.id, a.role, a.kind, a.pattern, now(), 'bench' from groups g,"
                + " (values ('developer', 'package', 'ben*'), ('operator', 'flow', 'bench/*'), ('message-bodies', null, 'ben*')) a(role, kind, pattern)"
                + " where g.name like 'mg-%'", Tuple.tuple());
    }

    private static void atLimit(Pool pool, long user) {
        List<String> actions = new ArrayList<>();
        for (int i = 0; i < ROLE_ACTIONS; i++) {
            actions.add(i < OWN_ROLE_ACTIONS.size() ? OWN_ROLE_ACTIONS.get(i) : "module-" + i + ".act");
        }
        run(pool, "insert into roles (id, title, actions, changed_at, changed_by) select 'role-' || r, 'role ' || r, $2, now(), 'bench'"
                + " from generate_series(1, $1) r", Tuple.tuple().addInteger(ROLES).addArrayOfString(actions.toArray(String[]::new)));
        run(pool, "insert into teams (name, created_at, created_by) select 'team-' || t, now(), 'bench' from generate_series(1, $1) t", Tuple.of(TEAMS));
        run(pool, "insert into owner_marks (kind, pattern, team, set_at, set_by) select case when m % 2 = 0 then 'package' else 'secret' end,"
                + " 't' || t || '-m' || m || '-*', 'team-' || t, now(), 'bench' from generate_series(1, $1) t, generate_series(1, $2) m",
                Tuple.of(TEAMS, MARKS));
        run(pool, "insert into team_administrators (team, user_id, set_at, set_by) select name, $1, now(), 'bench' from teams", Tuple.of(user));
        run(pool, "insert into protected_objects (kind, name, marked_at, marked_by) select 'package', 'protected-' || p, now(), 'bench'"
                + " from generate_series(1, $1) p", Tuple.of(PROTECTED));
        run(pool, "insert into groups (name, created_at, created_by) select 'limit-' || g, now(), 'bench' from generate_series(1, $1) g", Tuple.of(GROUPS));
        run(pool, "insert into group_members (group_id, user_id, source, added_at, added_by) select id, $1, 'rail8', now(), 'bench' from groups"
                + " where name like 'limit-%'", Tuple.of(user));
        String parts = " case when a %% 2 = 0 then 'developer' end, case when a %% 2 = 1 then 'role-' || (1 + (a + %1$s) %% " + ROLES + ") end,"
                + " 'team-' || (1 + (a + %1$s) %% " + TEAMS + "), 'package', 'p' || %1$s || '-' || a || '-*', now(), 'bench'";
        run(pool, "insert into assignments (user_id, role, own_role, team, kind, pattern, granted_at, granted_by) select $1,"
                + parts.formatted("0") + " from generate_series(1, " + ASSIGNMENTS + ") a", Tuple.of(user));
        run(pool, "insert into assignments (group_id, role, own_role, team, kind, pattern, granted_at, granted_by) select g.id,"
                + parts.formatted("g.id") + " from groups g, generate_series(1, " + ASSIGNMENTS + ") a where g.name like 'limit-%'", Tuple.tuple());
    }

    /** A token of {@code user} that lives a day: its credential. */
    private static String token(Pool pool, long user, SecureRandom random) {
        byte[] id = new byte[8];
        byte[] secret = new byte[32];
        random.nextBytes(id);
        random.nextBytes(secret);
        String tokenId = HexFormat.of().formatHex(id);
        String credential = "rail8t_" + tokenId + "_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        run(pool, "insert into tokens (id, user_id, name, fingerprint, created_at, created_by, expires_at)"
                + " values ($1, $2, 'bench', $3, now(), 'bench', now() + interval '1 day')",
                Tuple.of(tokenId, user, io.vertx.core.buffer.Buffer.buffer(sha256(credential))));
        return credential;
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException absent) {
            throw new IllegalStateException("every Java runtime has SHA-256", absent);
        }
    }

    private static void run(Pool pool, String sql, Tuple args) {
        pool.preparedQuery(sql).execute(args).await();
    }
}

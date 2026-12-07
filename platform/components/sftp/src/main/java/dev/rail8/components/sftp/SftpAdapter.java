package dev.rail8.components.sftp;

import dev.rail8.api.Ack;
import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.Headers;
import dev.rail8.api.Key;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.Refused;
import dev.rail8.api.Secret;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.adapter.Arrival;
import dev.rail8.api.adapter.BodyNotTaken;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.settings.Choice;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.api.settings.Tab;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.Phrased;
import dev.rail8.api.text.Ref;
import io.vertx.core.Future;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The {@code sftp} adapter: an input that reads a directory of an SFTP server in rounds ({@link Mode#ROUNDS}), on the Apache
 * MINA SSHD client. The platform owns the schedule and runs a round only on the node that holds the input, never two at once.
 *
 * <p>Its connection says where the server is and how to log in: {@code host} (required), {@code port} (1–65535, 22),
 * {@code user}, exactly one of the secrets {@code password} (a plain value, or credentials that also give the user, and then
 * {@code user} is left out) and {@code privateKey} (an OpenSSH private key as text, or a key pair), the secret
 * {@code hostKey} (the server key's {@code SHA256:} fingerprint: a session with any other key is refused, there is no
 * accept-all), {@code connectTimeoutMs} (10 000) and {@code ioTimeoutMs} (30 000). The flow says which files a round takes
 * and what becomes of them: {@code dir} (none: the login directory), {@code glob} ({@code *}), {@code maxFilesPerPoll}
 * (100), {@code minAgeMs} (0), {@code afterSuccess} ({@code delete} | {@code move}, then {@code moveTo}) and an optional
 * {@code errorDir}. {@code dir} and {@code glob} name the input's place within its connection. The secrets are read once at
 * each login, never when a part is built, so a changed secret is used from the next login on; a {@code hostKey} that is no
 * {@code SHA256:} fingerprint fails that login, naming the field and never its value.
 *
 * <p>A round lists the directory, keeps the regular files whose name matches the glob and whose server modification time
 * is at least {@code minAgeMs} behind the platform's clock, and takes the oldest (time, then name) first, at most
 * {@code maxFilesPerPoll}, one at a time. Each file is one arrival: a refused arrival ends the round and leaves the file for
 * the next. A file listed above the input's largest body is refused finally without being read. Any other streams in as
 * the message's body, with the props {@code sftp.file}, {@code sftp.path} and {@code sftp.mtime}, and the round waits for
 * the flow's answer. {@link Ack.Accepted} or {@link Ack.Reply}, which an at-least-once flow gives only once the message is
 * committed, deletes the file or renames it into {@code moveTo} ({@code <name>.<id>} when the name is taken there, the id
 * being the message's); a file already gone counts as done, while a {@code moveTo} or {@code errorDir} that does not exist
 * fails the round and keeps the file. Nothing is kept to recognise a file delivered before: a file
 * whose delete or move failed after it was accepted is delivered again in a later round as a new message, and so is a file
 * uploaded again. A retryable Nack, a delivery refused or failed by the flow, keeps the file and ends the round. A final
 * Nack, or a body that grew above the limit while it was read, moves the file into {@code errorDir} if set, else leaves it
 * and never takes it again in this part's life. A round that cannot connect, log in, list or read throws, closing the
 * session; the file stays, and the next round connects anew.
 *
 * <p>One SSH session per part, opened by its first round and kept across rounds; one MINA client per part, its NIO2 pool one
 * thread. The stop closes both.
 *
 * @since 0.5
 */
public final class SftpAdapter implements Receives {

    /** The file's name. */
    public static final Key<String> FILE = new Key<>("sftp.file");
    /** The file's full remote path. */
    public static final Key<String> PATH = new Key<>("sftp.path");
    /** The file's server modification time, ISO-8601. */
    public static final Key<String> MTIME = new Key<>("sftp.mtime");

    static final int DEFAULT_PORT = 22;
    /** What a {@code hostKey} is: a server key's SHA256 fingerprint as OpenSSH prints it. */
    static final Pattern FINGERPRINT = Pattern.compile("SHA256:[A-Za-z0-9+/]+=*");
    /** The tab of the settings that say which files a round takes and what becomes of them. */
    static final Tab POLLING = Tab.of("polling", "Polling");

    static final Field<String> HOST = Field.text("host", "Host", "The server's name or address.").required().in().server();
    static final Field<Long> PORT = Field.integer("port", "Port", "The server's port.").range(1, 65535).byDefault(DEFAULT_PORT).in().server();
    static final Field<String> USER = Field.text("user", "User", "The user to log in as; none when the password is credentials, which name it.")
            .tab(Tab.SECURITY).in();
    static final Field<Secret> PASSWORD = Field.secret("password", "Password",
            "The user's password, or credentials of the user and the password; or set a private key instead.",
            Secret.Kind.VALUE, Secret.Kind.CREDENTIALS).tab(Tab.SECURITY).in();
    static final Field<Secret> PRIVATE_KEY = Field.secret("privateKey", "Private key",
            "The user's private key in OpenSSH form, or a key pair; or set a password instead.",
            Secret.Kind.VALUE, Secret.Kind.KEY_PAIR).tab(Tab.SECURITY).in();
    static final Field<Secret> HOST_KEY = Field.secret("hostKey", "Host key", "The server key's fingerprint as OpenSSH prints it, SHA256: and its base64; a "
            + "session with any other key is refused.").required().tab(Tab.SECURITY).in();
    static final Field<Long> CONNECT_TIMEOUT = Field.integer("connectTimeoutMs", "Connect timeout (ms)",
            "How long connecting and logging in may take, in milliseconds.").min(1).byDefault(10_000).in();
    static final Field<Long> IO_TIMEOUT = Field.integer("ioTimeoutMs", "Idle timeout (ms)", "How long the session may sit idle, in milliseconds.")
            .min(1).byDefault(30_000).in();

    static final Field<String> DIR = Field.text("dir", "Directory", "The directory polled; none: the login directory.").tab(POLLING).in();
    static final Field<String> GLOB = Field.text("glob", "File names", "Which file names a round takes, as a glob such as *.xml.")
            .byDefault("*").tab(POLLING).in();
    static final Field<Long> MAX_FILES = Field.integer("maxFilesPerPoll", "Files per round", "The most files one round takes.")
            .min(1).byDefault(100).tab(POLLING).in();
    static final Field<Long> MIN_AGE = Field.integer("minAgeMs", "Minimum age (ms)", "How old a file must be before it is taken, in milliseconds: one still "
            + "being written is left.").min(0).byDefault(0).tab(POLLING).in();
    static final Field<String> AFTER_SUCCESS = Field.choice("afterSuccess", "After success", "What becomes of a file once it is taken in.",
            Choice.of("delete", "Delete"), Choice.of("move", "Move")).byDefault("delete").tab(POLLING).in();
    static final Field<String> MOVE_TO = Field.text("moveTo", "Move to", "The directory a file taken in is moved to.").required()
            .visibleWhen("afterSuccess", "move").tab(POLLING).in();
    static final Field<String> ERROR_DIR = Field.text("errorDir", "Error directory", "The directory a refused file is moved to; none: it stays and is not "
            + "taken again.").tab(POLLING).in();

    /** The start of every phrase that refuses an input's start, naming the input. */
    static final String REFUSED_INPUT = "input {input}: ";

    /**
     * The adapter's description: its title; its connection holds the server, the login and the timeouts; its flow which files a
     * round takes; and every phrase it says.
     */
    public static final Description DESCRIPTION = Description.of("sftp", Adapter.API)
            .title("SFTP")
            .forms(new Forms(Settings.of(HOST, PORT, USER, PASSWORD, PRIVATE_KEY, HOST_KEY, CONNECT_TIMEOUT, IO_TIMEOUT).exactlyOne("password", "privateKey"),
                    Settings.of(DIR, GLOB, MAX_FILES, MIN_AGE, AFTER_SUCCESS, MOVE_TO, ERROR_DIR),
                    Map.of(Direction.IN, Forms.Reach.CONNECTION)))
            .receive(ReceiveSide.of(Mode.ROUNDS, Exchange.ONE_WAY).place(DIR, GLOB))
            .phrase("user-beside-credentials", REFUSED_INPUT + "the setting '{setting}' is given by the credentials of '{secret}'; leave it out")
            .phrase("user-required", REFUSED_INPUT + "the setting '{setting}' is required")
            .phrase("move-to-required", REFUSED_INPUT + "the setting '{setting}' is required when {field} is {value}")
            .build();

    static {
        // SSHD registers Bouncy Castle with the JVM when that jar is on the classpath, and then makes its ciphers, keys and
        // signatures there; it stays on the JDK's providers instead. This runs before any SSHD client of this class exists.
        SecurityUtils.setAPrioriDisabledProvider(SecurityUtils.BOUNCY_CASTLE, true);
    }

    /** The MINA client's NIO2 I/O threads: the minimum; a round blocks on its own virtual thread. */
    static final int NIO_WORKERS = 1;

    private @Nullable AdapterScope scope;

    @Override public Description describe() { return DESCRIPTION; }

    @Override public void begin(AdapterScope scope) { this.scope = Objects.requireNonNull(scope, "scope"); }

    @Override
    public Receive receive(InputScope input) {
        return new Part(Objects.requireNonNull(scope, "the adapter has not begun"), input);
    }

    /** {@code name} in the remote directory {@code dir}. */
    private static String join(String dir, String name) {
        return dir.endsWith("/") ? dir + name : dir + "/" + name;
    }

    private static boolean noSuchFile(SftpException e) {
        return e.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE;
    }

    /** A listed file. */
    private record Remote(String name, String path, long size, Instant mtime) {
        /** What a final refusal without an error directory skips: this path at this time and size. */
        String refusedAs() { return path + "@" + mtime + "/" + size; }
    }

    /** One input's rounds. The platform never runs two of its rounds at once, nor one after its stop. */
    private static final class Part implements Receive.Rounds {
        private final AdapterScope scope;
        private final InputScope input;
        private final String host;
        private final int port;
        private final @Nullable String user;          // null when the password is credentials, which give the user
        private final @Nullable Secret password;      // null when the connection logs in with a private key; read at each login
        private final @Nullable Secret privateKey;    // null when it logs in with a password; read at each login
        private final Secret hostKey;                 // read at each login
        private final @Nullable String dir;           // null: the login directory
        private final PathMatcher glob;
        private final long maxFiles;
        private final Duration minAge;
        private final @Nullable String moveTo;        // null: delete after success
        private final @Nullable String errorDir;      // null: a final refusal leaves the file and skips it
        private final Duration connectTimeout;
        private final Duration ioTimeout;
        private final Presented presented;
        private final Set<String> refused = new HashSet<>();
        // opened by the first round, closed by the stop
        private @Nullable SshClient client;
        private @Nullable ClientSession session;
        private @Nullable SftpClient sftp;
        private @Nullable String polled;              // the directory listed: dir, or the session's login directory

        Part(AdapterScope scope, InputScope input) {
            this.scope = scope;
            this.input = input;
            this.host = input.get(HOST);
            this.port = Math.toIntExact(input.get(PORT));
            this.password = input.find(PASSWORD);
            boolean credentials = password != null && password.kind() == Secret.Kind.CREDENTIALS;   // its kind, which is no read
            String named = input.find(USER);
            if (credentials && named != null) {
                throw refused("user-beside-credentials",
                        "setting", Ref.setting(USER.name()), "secret", Ref.setting(PASSWORD.name()));
            }
            if (!credentials && named == null) throw refused("user-required", "setting", Ref.setting(USER.name()));
            this.user = named;
            this.privateKey = input.find(PRIVATE_KEY);
            this.hostKey = input.get(HOST_KEY);
            this.dir = input.find(DIR);
            this.glob = FileSystems.getDefault().getPathMatcher("glob:" + input.get(GLOB));
            this.maxFiles = input.get(MAX_FILES);
            this.minAge = Duration.ofMillis(input.get(MIN_AGE));
            boolean move = "move".equals(input.get(AFTER_SUCCESS));
            this.moveTo = move ? input.find(MOVE_TO) : null;
            if (move && moveTo == null) {
                throw refused("move-to-required", "setting", Ref.setting(MOVE_TO.name()),
                        "field", Ref.setting(AFTER_SUCCESS.name()), "value", Ref.choice(AFTER_SUCCESS.name(), "move"));
            }
            this.errorDir = input.find(ERROR_DIR);
            this.connectTimeout = Duration.ofMillis(input.get(CONNECT_TIMEOUT));
            this.ioTimeout = Duration.ofMillis(input.get(IO_TIMEOUT));
            this.presented = new Presented.Nothing(Presented.Via.of(host, true));
        }

        /** The start refused: the phrase {@code code} said of this input, with the arguments of its own placeholders as pairs. */
        private StartRefused refused(String code, Object... pairs) {
            Object[] args = Arrays.copyOf(new Object[] {"input", input.key()}, 2 + pairs.length);
            System.arraycopy(pairs, 0, args, 2, pairs.length);
            return new StartRefused(DESCRIPTION.say(code, args));
        }

        @Override
        public void round() throws Exception {
            try {
                for (Remote file : due()) {
                    if (!take(file)) return;
                }
            } catch (IOException | RuntimeException failed) {
                drop();   // the file stays; the next round opens a new session
                throw failed;
            }
        }

        /** Closes the session and the client, if a round opened them. */
        @Override
        public Future<Void> stop() {
            drop();
            if (client != null) client.stop();
            return Future.succeededFuture();
        }

        /** The files this round takes, oldest first. */
        private List<Remote> due() throws IOException {
            SftpClient remote = sftp();
            String where = Objects.requireNonNull(polled);
            List<Remote> listed = new ArrayList<>();
            for (SftpClient.DirEntry entry : remote.readDir(where)) {
                SftpClient.Attributes a = entry.getAttributes();
                if (a.isRegularFile()) listed.add(new Remote(entry.getFilename(), join(where, entry.getFilename()), a.getSize(), a.getModifyTime().toInstant()));
            }
            Instant oldEnough = scope.clock().instant().minus(minAge);
            return listed.stream()
                    .filter(f -> glob.matches(Path.of(f.name())) && !f.mtime().isAfter(oldEnough) && !refused.contains(f.refusedAs()))
                    .sorted(Comparator.comparing(Remote::mtime).thenComparing(Remote::name))
                    .limit(maxFiles)
                    .toList();
        }

        /** Takes one file; whether the round goes on. */
        private boolean take(Remote file) throws IOException {
            Future<Arrival> arrived = input.arrive(presented);
            arrived.otherwiseEmpty().await();
            if (arrived.failed()) {
                if (arrived.cause() instanceof Refused) return false;   // the round's window closed: the file waits for the next
                throw new IllegalStateException("the arrival of " + file.path() + " failed", arrived.cause());
            }
            Arrival arrival = arrived.result();
            if (file.size() > input.maxBodyBytes()) return refuse(file, arrival.messageId());   // never read; the arrival lapses
            SftpClient remote = sftp();
            Download download = new Download(() -> remote.read(file.path()));
            Props props = Props.empty().with(FILE, file.name()).with(PATH, file.path())
                    .with(MTIME, file.mtime().toString());
            Future<Ack> answer = arrival.deliver(Headers.empty(), props, download);
            answer.otherwiseEmpty().await();
            download.settle(answer.failed());
            if (answer.failed()) {
                Throwable cause = answer.cause();
                if (cause instanceof BodyNotTaken && cause.getCause() instanceof BodyTooLargeException) return refuse(file, arrival.messageId());   // grew past the limit
                if (cause instanceof BodyNotTaken) throw new IOException("reading " + file.path() + " failed", cause);
                return false;   // refused, or failed by the flow: the file stays, the round ends
            }
            return switch (answer.result()) {
                case Ack.Accepted accepted -> done(file, arrival.messageId());
                case Ack.Reply reply -> done(file, arrival.messageId());
                case Ack.Nack nack when nack.retryable() -> false;   // the flow is full: the file waits for the next round
                case Ack.Nack nack -> refuse(file, arrival.messageId());
            };
        }

        /** After the flow's Accepted or Reply: delete, or move into {@code moveTo}. */
        private boolean done(Remote file, String id) throws IOException {
            if (moveTo == null) {
                try {
                    sftp().remove(file.path());
                } catch (SftpException e) {
                    if (!noSuchFile(e)) throw e;   // gone already: done
                }
            } else {
                move(file, moveTo, id);
            }
            return true;
        }

        /** A final refusal: into {@code errorDir}, else left where it is and skipped from now on. */
        private boolean refuse(Remote file, String id) throws IOException {
            if (errorDir == null) refused.add(file.refusedAs());
            else move(file, errorDir, id);
            return true;
        }

        /** Renames {@code file} into the existing directory {@code to}, under {@code <name>.<id>} when its name is taken there. */
        private void move(Remote file, String to, String id) throws IOException {
            SftpClient remote = sftp();
            String target = join(to, file.name());
            try {
                remote.lstat(target);
                target = target + "." + id;   // taken
            } catch (SftpException absent) {
                // not there (or not to be known): the rename below never overwrites, so a name taken after all refuses it
            }
            try {
                remote.rename(file.path(), target);
            } catch (SftpException e) {
                // the same status says the file is gone (done) or the directory 'to' is missing (the file stays: not done)
                if (!noSuchFile(e) || exists(remote, file.path())) throw e;
            }
        }

        /** Whether {@code path} is on the server. */
        private static boolean exists(SftpClient remote, String path) throws IOException {
            try {
                remote.lstat(path);
                return true;
            } catch (SftpException e) {
                if (noSuchFile(e)) return false;
                throw e;
            }
        }

        /**
         * The session's SFTP channel, connected and logged in when there is none or the session is closed (the partner went
         * away, or it sat idle for {@code ioTimeoutMs} while the flow worked). Set and dropped together with the session and
         * the directory listed: {@code dir}, else the login directory the server names. Each login reads each secret once,
         * anew: the user and the password of credentials, a key pair presented as the session's only key; a {@code hostKey}
         * that is no {@code SHA256:} fingerprint fails it before anything is sent.
         */
        private SftpClient sftp() throws IOException {
            if (sftp != null && session != null && session.isOpen()) return sftp;
            drop();
            String expected = hostKey.value();
            if (!FINGERPRINT.matcher(expected).matches()) {
                throw new IOException("input " + input.key() + ": the setting 'hostKey' must be a SHA256: fingerprint as OpenSSH prints it");
            }
            SshClient ssh = client();
            ssh.setServerKeyVerifier((s, address, key) -> expected.equals(KeyUtils.getFingerPrint(key)));
            String login = user;
            String secret = null;
            if (password != null && password.kind() == Secret.Kind.CREDENTIALS) {
                Secret.Credentials credentials = password.credentials();
                login = credentials.user();
                secret = credentials.password();
            } else if (password != null) {
                secret = password.value();
            }
            KeyPair pair = privateKey != null && privateKey.kind() == Secret.Kind.KEY_PAIR ? privateKey.keyPair().pair() : null;
            String pem = privateKey != null && pair == null ? privateKey.value() : null;
            ClientSession opened = ssh.connect(login, host, port).verify(connectTimeout).getSession();
            session = opened;
            if (secret != null) opened.addPasswordIdentity(secret);
            if (pair != null) opened.setKeyIdentityProvider(KeyIdentityProvider.wrapKeyPairs(pair));
            if (pem != null) {
                for (KeyPair key : keys(opened, pem)) opened.addPublicKeyIdentity(key);
            }
            opened.auth().verify(connectTimeout);   // a host key other than hostKey fails here, before any credential is sent
            SftpClient channel = SftpClientFactory.instance().createSftpClient(opened);
            sftp = channel;
            polled = dir != null ? dir : channel.canonicalPath(".");
            return channel;
        }

        /** The part's MINA client, made and started at the first login. */
        private SshClient client() {
            if (client != null) return client;
            SshClient made = SshClient.setUpDefaultClient();
            CoreModuleProperties.NIO_WORKERS.set(made, NIO_WORKERS);
            CoreModuleProperties.IO_CONNECT_TIMEOUT.set(made, connectTimeout);
            // bounds every SFTP answer; a session idle that long (a slow flow) is closed and reopened for the delete
            CoreModuleProperties.IDLE_TIMEOUT.set(made, ioTimeout);
            made.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);    // never ~/.ssh/config
            made.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);   // never ~/.ssh/id_*
            made.start();
            client = made;
            return made;
        }

        /** The key pairs of {@code pem}; a text that holds none, or that cannot be parsed, fails naming the setting, never its value. */
        private Iterable<KeyPair> keys(ClientSession on, String pem) throws IOException {
            Iterable<KeyPair> keys;
            try {
                keys = SecurityUtils.loadKeyPairIdentities(on, NamedResource.ofName("privateKey of input " + input.key()),
                        new ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8)), FilePasswordProvider.EMPTY);
            } catch (GeneralSecurityException | IOException e) {   // the text is in memory: every failure is of its parse
                throw new IOException("input " + input.key() + ": privateKey cannot be read", e);
            }
            if (keys == null || !keys.iterator().hasNext()) throw new IOException("input " + input.key() + ": privateKey cannot be read");
            return keys;
        }

        /** Closes the session at once, if any: after a failed round, and at the stop. */
        private void drop() {
            ClientSession s = session;
            session = null;
            sftp = null;
            polled = null;
            if (s != null) s.close(true);
        }
    }

    /** An input's settings refuse its start: its message is its phrase's English. */
    static final class StartRefused extends IllegalArgumentException implements Phrased {
        private static final long serialVersionUID = 1L;
        private final transient @Nullable Phrase phrase;

        StartRefused(Phrase phrase) {
            super(phrase.english());
            this.phrase = phrase.malformed() ? null : phrase;
        }

        @Override public @Nullable Phrase phrase() { return phrase; }
    }
}

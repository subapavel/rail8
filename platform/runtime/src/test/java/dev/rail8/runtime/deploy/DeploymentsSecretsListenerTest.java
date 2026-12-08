package dev.rail8.runtime.deploy;

import dev.rail8.api.Component;
import dev.rail8.api.Runtime;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.runtime.deploy.DeployRefusedException.Kind;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.testkit.FakeRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static dev.rail8.runtime.deploy.DeploymentsListenerTest.flowOf;
import static dev.rail8.runtime.deploy.DeploymentsListenerTest.line;
import static dev.rail8.runtime.deploy.DeploymentsListenerTest.listening;
import static dev.rail8.runtime.deploy.DeploymentsListenerTest.on;
import static dev.rail8.runtime.deploy.DeploymentsListenerTest.pkg;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * P2-04 (D-081): a component never sees a reference — {@code listensOn} is asked on the in endpoint's config with its
 * {@code secret://} references resolved, so the one-listener-per-port check (D-072) compares the addresses the consumers would
 * really listen on.
 */
class DeploymentsSecretsListenerTest {

    @TempDir Path tmp;
    final FakeRuntime rt = FakeRuntime.create();
    final Doors doors = new Doors();
    Deployments deployments;

    @AfterEach
    void close() throws Exception {
        doors.releaseAll();
        if (deployments != null) OnVirtualThread.call(() -> { deployments.close(); return null; });
    }

    /**
     * A dev node whose admin API is on 127.0.0.1:8181, its store holding {@code listen-host} 10.0.0.5, imported from its variable,
     * unless {@code host} is false.
     */
    Deployments node(boolean host) {
        Map<String, String> env = new HashMap<>();
        env.put("RAIL8_ENV", "dev");
        env.put("RAIL8_INSTALLATION", "test");
        env.put("RAIL8_NODE_ID", "node-1");
        env.put("RAIL8_DATA_DIR", tmp.resolve("node-1").toString());
        env.put("RAIL8_ADMIN_PORT", "8181");
        if (host) env.put("RAIL8_SECRET_LISTEN_HOST", "10.0.0.5");
        Map<String, Component> components = Map.of(Doors.SCHEME, doors);
        deployments = new Deployments(dev.rail8.runtime.secret.MemorySecretStores.imported(NodeConfig.from(env), env, rt.clock(), rt.timer()), new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), components),
                components, rt.clock(), rt.timer(), List.of(), List.of(), new InMemoryMessageStore(), new InMemoryDlq(),
                new InMemoryWorkQueue(rt.clock()), () -> 0L);
        return deployments;
    }

    DeployRefusedException refused(Deployments d, PackageDraft p) {
        Path folder = p.folderIn(tmp.resolve("uploads"));
        String name = p.manifest().getString("name");
        DeployRefusedException refused = assertThrows(DeployRefusedException.class,
                () -> OnVirtualThread.call(() -> d.deploy(name, folder)), "the deploy is refused");
        assertEquals(Kind.INVALID, refused.kind(), refused.problems().toString());
        return refused;
    }

    /**
     * {@code a-in}'s host is a reference to 10.0.0.5, {@code b-in}'s is 10.0.0.5 as written, both on 9100: they overlap. The
     * problem shows the host as the reference, as every text the node writes shows a secret's value.
     */
    @Test
    void listensOnIsAskedOnTheResolvedConfig() {
        PackageDraft p = listening(listening(pkg("hosts"), "a", on("secret://listen-host", 9100)), "b", on("10.0.0.5", 9100));

        DeployRefusedException refused = refused(node(true), p);

        assertEquals(List.of(line("b", "b-in", "secret://listen-host:9100", "secret://listen-host:9100", flowOf("a", "a-in"))), refused.problems());
    }

    /**
     * An in endpoint whose reference is not set is not asked where it listens: its config lacks that value. Here the host would
     * fall back to 127.0.0.1 on the admin API's port 8181: the one problem is the missing secret, no overlap is made up.
     */
    @Test
    void anUnresolvedEndpointIsNotAskedWhereItListens() {
        PackageDraft p = listening(pkg("unset"), "a", on("secret://listen-host", 8181));

        DeployRefusedException refused = refused(node(false), p);

        assertEquals(List.of("endpoint 'a-in': secret 'secret://listen-host' is not set: enter it in the secret store"), refused.problems());
        assertEquals(List.of(), doors.listensOnAsked(), "the component was not asked");
    }
}

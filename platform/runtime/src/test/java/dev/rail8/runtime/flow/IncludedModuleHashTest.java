package dev.rail8.runtime.flow;

import dev.rail8.api.Runtime;
import dev.rail8.core.dlq.InMemoryDlq;
import dev.rail8.core.queue.InMemoryWorkQueue;
import dev.rail8.core.record.InMemoryMessageStore;
import dev.rail8.runtime.deploy.DeployResult;
import dev.rail8.runtime.deploy.Deployments;
import dev.rail8.runtime.deploy.Doors;
import dev.rail8.runtime.deploy.PackageDraft;
import dev.rail8.runtime.node.NodeConfig;
import dev.rail8.runtime.node.OnVirtualThread;
import dev.rail8.steps.xslt.SaxonXml;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A flow's hash covers the modules its stylesheet's build read and no other file: a package deployed again with one byte
 * changed in a module a stylesheet includes swaps that flow and keeps its sibling; one deployed again with a byte changed in a
 * file no build read keeps both.
 */
class IncludedModuleHashTest {

    static final String XSL = "<xsl:stylesheet xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\" version=\"3.0\">";

    @TempDir Path tmp;
    final FakeRuntime rt = FakeRuntime.create();
    Deployments node;

    @AfterEach
    void close() throws Exception {
        if (node != null) OnVirtualThread.call(() -> { node.close(); return null; });
    }

    Deployments node() {
        Map<String, String> env = new HashMap<>();
        env.put("RAIL8_ENV", "dev");
        env.put("RAIL8_INSTALLATION", "test");
        env.put("RAIL8_NODE_ID", "node-a");
        env.put("RAIL8_DATA_DIR", tmp.resolve("data").toString());
        env.put("RAIL8_STOP_DEADLINE", "PT5S");
        Doors doors = new Doors();
        Runtime runtime = new Runtime(rt.clock(), rt.timer(), rt.ids(), rt.blobs(), rt.hasher(), Map.of(Doors.SCHEME, doors));
        SaxonXml xml = new SaxonXml();
        return new Deployments(NodeConfig.from(env), runtime, Map.of(Doors.SCHEME, doors), rt.clock(), rt.timer(), xml.steps(), xml.languages(),
                new InMemoryMessageStore(), new InMemoryDlq(), new InMemoryWorkQueue(rt.clock()), () -> 0L);
    }

    static JsonObject xslt(String stylesheet) {
        return new JsonObject().put("type", "xslt").put("name", "map").put("stylesheet", stylesheet);
    }

    /** {@code orders} maps with {@code flows/main.xsl}, which includes {@code flows/xsl/lib.xsl}; {@code ping} maps with {@code flows/ping.xsl}. */
    static PackageDraft shop(String lib, String notes) {
        return PackageDraft.of("shop", "1.0.0")
                .endpoint("orders-in", "in", new JsonObject().put("path", "/orders"))
                .endpoint("ping-in", "in", new JsonObject().put("path", "/ping"))
                .flow("orders", "1.0.0", "sync", "orders-in", 4096, new JsonArray().add(xslt("flows/main.xsl")))
                .flow("ping", "1.0.0", "sync", "ping-in", 4096, new JsonArray().add(xslt("flows/ping.xsl")))
                .file("flows/main.xsl", XSL + "<xsl:include href=\"xsl/lib.xsl\"/><xsl:output method=\"text\"/>"
                        + "<xsl:template match=\"/\"><xsl:call-template name=\"lib\"/></xsl:template></xsl:stylesheet>")
                .file("flows/xsl/lib.xsl", XSL + "<xsl:template name=\"lib\">" + lib + "</xsl:template></xsl:stylesheet>")
                .file("flows/ping.xsl", XSL + "<xsl:output method=\"text\"/><xsl:template match=\"/\">ping</xsl:template></xsl:stylesheet>")
                .file("notes/readme.txt", notes);
    }

    DeployResult deploy(PackageDraft p) throws Exception {
        Path folder = p.folderIn(tmp.resolve("folders"));
        return OnVirtualThread.call(() -> node.deploy("shop", folder));
    }

    @Test
    void aByteChangedInAnIncludedModuleSwapsItsFlowAndAByteChangedInAFileNoBuildReadSwapsNone() throws Exception {
        node = node();
        assertEquals(List.of("shop/orders", "shop/ping"), deploy(shop("lib v1", "notes v1")).added(), "fixture: both flows start");
        assertEquals(List.of("shop/orders"), deploy(shop("lib v2", "notes v1")).swapped(), "one byte of the included module");
        assertEquals(List.of(), deploy(shop("lib v2", "notes v2")).swapped(), "one byte of a file no build read");
    }
}

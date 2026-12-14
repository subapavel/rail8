package dev.rail8.xslt.bench;

import dev.rail8.steps.xslt.SaxonXml;
import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.Serializer;
import net.sf.saxon.s9api.XdmDestination;
import net.sf.saxon.s9api.XdmNode;
import net.sf.saxon.s9api.XsltExecutable;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.util.concurrent.TimeUnit;
import javax.xml.transform.stream.StreamSource;

/**
 * Where S1's time goes inside the step, phase by phase, on the step's own Saxon processor: parsing the 100 KB body into a
 * tree, transforming the tree into a result tree, serializing the result, and transforming straight into the serializer as
 * the step does.
 */
@Fork(value = 2, jvmArgsAppend = {"-Xms2g", "-Xmx2g"})
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@State(Scope.Thread)
public class PhaseBench {

    private Processor processor;
    private XsltExecutable invoice;
    private byte[] body;
    private XdmNode tree;
    private XdmNode result;

    @Setup(Level.Trial)
    public void compile() throws SaxonApiException {
        processor = new SaxonXml().processor();
        invoice = processor.newXsltCompiler().compile(new StreamSource(new StringReader(Inputs.INVOICE_TO_PARTNER)));
        body = Inputs.invoice(100_000);
        tree = parse();
        result = transform();
    }

    /** The body parsed into Saxon's tree, as the step's first touch of a message does. */
    @Benchmark
    public XdmNode parse() throws SaxonApiException {
        return processor.newDocumentBuilder().build(new StreamSource(new ByteArrayInputStream(body)));
    }

    /** The stylesheet over the parsed tree, into a result tree. */
    @Benchmark
    public XdmNode transform() throws SaxonApiException {
        XdmDestination out = new XdmDestination();
        invoice.load30().applyTemplates(tree, out);
        return out.getXdmNode();
    }

    /** The result tree written as bytes. */
    @Benchmark
    public byte[] serialize() throws SaxonApiException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        processor.newSerializer(buffer).serializeNode(result);
        return buffer.toByteArray();
    }

    /** The stylesheet over the parsed tree straight into bytes, as the step runs it. */
    @Benchmark
    public byte[] transformSerialize() throws SaxonApiException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        var t = invoice.load30();
        Serializer serializer = t.newSerializer(buffer);
        t.transform(tree.asSource(), serializer);
        return buffer.toByteArray();
    }
}

# Profile of today's step

Where the time of S1 goes: today's `xslt` step applying the invoice-to-partner stylesheet to a 100 KB invoice
on Saxon-HE. Written by `Reports` in this module from one run on the machine below.

## Machine

- CPU: Intel(R) Xeon(R) Processor @ 2.10GHz, 4 logical processors as the OS reports them
- Memory: 16473224 kB
- OS: Linux 6.18.44-fc-v1607 amd64
- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20, the JVM's default garbage collector; each benchmark's heap is set by its `@Fork`
- JVM options from the environment: `-XX:+UnlockDiagnosticVMOptions -XX:DisableIntrinsic=_base64_encodeBlock,_base64_decodeBlock`
- Saxon: 12.4, the version the platform's `xslt` step pins
- JMH: 1.37
- Run started: 2026-12-14T13:13:41.538104811Z

## Phases

Each phase timed on its own on the step's processor (`PhaseBench`), then the whole step (`StepBench`). The
step does parse, then transform and serialize in one pass; the ingress row is writing the body to the blob store,
which every step operation here includes.

| Phase | Benchmark | Time per op | Allocation per op |
| --- | --- | --- | --- |
| parse | `PhaseBench.parse` | 1806.328 ± 181.112 us/op | 433.1 KiB |
| transform | `PhaseBench.transform` | 1230.813 ± 128.465 us/op | 3.5 MiB |
| serialize | `PhaseBench.serialize` | 387.207 ± 15.735 us/op | 822.2 KiB |
| transform and serialize | `PhaseBench.transformSerialize` | 1275.765 ± 92.373 us/op | 3.7 MiB |
| ingress | `StepBench.ingressOnly` | 94.665 ± 3.746 us/op | 196.1 KiB |
| step | `StepBench.s1Invoice` | 3412.662 ± 126.851 us/op | 4.6 MiB |

## Hot methods

Flight Recorder's execution samples of `StepBench.s1Invoice`, one fork of 3 warm-up and 5 measured iterations, configuration `profile`: 859 samples. Self is the share of samples whose top frame is the method; total, of samples with the method anywhere on the stack.

| Method | Self | Total |
| --- | --- | --- |
| `com.sun.org.apache.xerces.internal.util.NamespaceSupport.getURI` | 14.2% | 14.4% |
| `java.util.Stack.peek` | 11.2% | 11.2% |
| `java.util.Stack.pop` | 8.8% | 9.0% |
| `java.lang.String.<init>` | 6.4% | 6.4% |
| `java.util.Vector.addElement` | 5.9% | 5.9% |
| `net.sf.saxon.str.UnicodeBuilder.getActivePart` | 2.3% | 2.3% |
| `net.sf.saxon.serialize.UTF8Writer.write` | 2.1% | 3.0% |
| `java.security.MessageDigest$Delegate.engineUpdate` | 1.7% | 1.7% |
| `net.sf.saxon.type.StringToDouble.stringToNumber` | 1.7% | 1.9% |
| `java.util.Vector.isEmpty` | 1.6% | 1.6% |
| `net.sf.saxon.str.UnicodeBuilder.<init>` | 1.4% | 1.4% |
| `net.sf.saxon.str.StringTool.compress` | 1.3% | 1.3% |
| `com.sun.org.apache.xerces.internal.impl.XMLDocumentFragmentScannerImpl$FragmentContentDriver.next` | 1.2% | 54.5% |
| `net.sf.saxon.value.FloatingPointConverter.fppfpp` | 1.2% | 1.4% |
| `com.sun.org.apache.xerces.internal.util.SymbolTable.addSymbol` | 1.0% | 1.9% |
| `com.sun.org.apache.xerces.internal.impl.XMLEntityScanner.scanContent` | 0.9% | 1.2% |
| `net.sf.saxon.tree.tiny.NamedChildIterator.next` | 0.8% | 1.9% |
| `com.sun.org.apache.xerces.internal.util.SymbolTable.hash` | 0.8% | 0.8% |
| `java.util.Arrays.copyOf` | 0.7% | 0.7% |
| `java.io.ByteArrayOutputStream.toByteArray` | 0.7% | 0.7% |
| `net.sf.saxon.event.ProxyReceiver.endElement` | 0.7% | 1.7% |
| `net.sf.saxon.str.LargeTextBuffer.length` | 0.7% | 0.7% |
| `net.sf.saxon.expr.instruct.FixedElement$FixedElementElaborator$$Lambda.0x00000000252b4d20.processLeavingTail` | 0.7% | 36.3% |
| `com.sun.org.apache.xerces.internal.impl.XMLEntityScanner.scanQName` | 0.7% | 3.5% |
| `com.sun.org.apache.xerces.internal.impl.XMLEntityScanner.skipString` | 0.7% | 2.1% |

By package, self time:

| Package | Self |
| --- | --- |
| `java.util` | 29.9% |
| `com.sun.org.apache.xerces.internal.util` | 16.8% |
| `net.sf.saxon.str` | 9.4% |
| `java.lang` | 8.8% |
| `com.sun.org.apache.xerces.internal.impl` | 7.8% |
| `net.sf.saxon.tree.tiny` | 5.2% |
| `net.sf.saxon.serialize` | 3.4% |
| `net.sf.saxon.event` | 2.4% |
| `net.sf.saxon.type` | 2.1% |
| `net.sf.saxon.value` | 2.0% |
| `java.security` | 1.9% |
| `net.sf.saxon.expr` | 1.9% |

## Not measured

- Samples in native code and in the garbage collector's threads: Flight Recorder's execution samples cover Java
  frames of running Java threads only; the GC's share shows as allocation per op above.
- The node around the step (HTTP, journal, Postgres): see the node bench.
- Other inputs and stylesheets: S2 to S8 in `BASELINES.md` time them, without a profile.

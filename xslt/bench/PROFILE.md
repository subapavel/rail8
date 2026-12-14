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
- Run started: 2026-12-14T13:41:43.010906369Z

## Phases

Each phase timed on its own on the step's processor (`PhaseBench`), then the whole step (`StepBench`). The
step does parse, then transform and serialize in one pass; the ingress row is writing the body to the blob store,
which every step operation here includes.

| Phase | Benchmark | Time per op | Allocation per op |
| --- | --- | --- | --- |
| parse | `PhaseBench.parse` | 2022.938 ± 327.047 us/op | 433.2 KiB |
| transform | `PhaseBench.transform` | 1196.401 ± 132.697 us/op | 3.5 MiB |
| serialize | `PhaseBench.serialize` | 393.171 ± 13.205 us/op | 822.2 KiB |
| transform and serialize | `PhaseBench.transformSerialize` | 1395.115 ± 87.699 us/op | 3.7 MiB |
| ingress | `StepBench.ingressOnly` | 97.477 ± 7.861 us/op | 196.2 KiB |
| step | `StepBench.s1Invoice` | 3528.447 ± 213.851 us/op | 4.7 MiB |

## Hot methods

Flight Recorder's execution samples of `StepBench.s1Invoice`, one fork of 3 warm-up and 5 measured iterations, configuration `profile`: 836 samples. Self is the share of samples whose top frame is the method; total, of samples with the method anywhere on the stack.

| Method | Self | Total |
| --- | --- | --- |
| `com.sun.org.apache.xerces.internal.util.NamespaceSupport.getURI` | 11.4% | 11.4% |
| `java.util.Stack.peek` | 7.1% | 7.1% |
| `java.lang.String.<init>` | 6.8% | 6.8% |
| `java.util.Stack.pop` | 6.3% | 6.7% |
| `java.util.Vector.addElement` | 5.4% | 5.6% |
| `net.sf.saxon.str.UnicodeBuilder.<init>` | 4.9% | 4.9% |
| `net.sf.saxon.str.UnicodeBuilder.getActivePart` | 2.8% | 2.8% |
| `java.util.Vector.isEmpty` | 2.5% | 2.5% |
| `java.security.MessageDigest$Delegate.engineUpdate` | 1.8% | 1.9% |
| `net.sf.saxon.value.FloatingPointConverter.fppfpp` | 1.8% | 1.9% |
| `net.sf.saxon.tree.tiny.NamedChildIterator.next` | 1.6% | 3.0% |
| `net.sf.saxon.tree.tiny.TinyTree.getNode` | 1.3% | 1.3% |
| `net.sf.saxon.str.StringTool.compress` | 1.3% | 1.6% |
| `java.lang.StringLatin1.charAt` | 1.2% | 1.3% |
| `net.sf.saxon.serialize.UTF8Writer.write` | 1.1% | 3.0% |
| `java.io.ByteArrayOutputStream.toByteArray` | 1.1% | 1.1% |
| `net.sf.saxon.tree.tiny.TinyBuilder.endElement` | 1.1% | 3.7% |
| `net.sf.saxon.str.LargeTextBuffer.length` | 1.1% | 1.1% |
| `com.sun.org.apache.xerces.internal.util.SymbolTable.addSymbol` | 1.1% | 1.6% |
| `com.sun.org.apache.xerces.internal.impl.XMLNSDocumentScannerImpl.next` | 1.0% | 46.2% |
| `com.sun.org.apache.xerces.internal.impl.XMLDocumentFragmentScannerImpl$FragmentContentDriver.next` | 1.0% | 44.7% |
| `net.sf.saxon.type.StringToDouble.stringToNumber` | 1.0% | 1.0% |
| `net.sf.saxon.value.AtomicValue.<init>` | 1.0% | 1.0% |
| `com.sun.org.apache.xerces.internal.impl.XMLEntityScanner.scanQName` | 0.8% | 3.7% |
| `java.util.Arrays.copyOf` | 0.7% | 0.7% |

By package, self time:

| Package | Self |
| --- | --- |
| `java.util` | 23.2% |
| `com.sun.org.apache.xerces.internal.util` | 13.4% |
| `net.sf.saxon.str` | 13.3% |
| `java.lang` | 9.7% |
| `net.sf.saxon.tree.tiny` | 7.7% |
| `com.sun.org.apache.xerces.internal.impl` | 7.4% |
| `net.sf.saxon.value` | 3.5% |
| `net.sf.saxon.event` | 3.0% |
| `net.sf.saxon.expr` | 2.3% |
| `net.sf.saxon.serialize` | 2.2% |
| `java.security` | 1.8% |
| `java.io` | 1.8% |

## Not measured

- Samples in native code and in the garbage collector's threads: Flight Recorder's execution samples cover Java
  frames of running Java threads only; the GC's share shows as allocation per op above.
- The node around the step (HTTP, journal, Postgres): see the node bench.
- Other inputs and stylesheets: S2 to S8 in `BASELINES.md` time them, without a profile.

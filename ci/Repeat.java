import com.sun.management.HotSpotDiagnosticMXBean;
import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.TagFilter;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

/**
 * Runs each test class it is given again and again in this JVM, through the JUnit Platform, to find tests that pass once
 * and fail or hang on a later run.
 *
 * <p>{@code java -cp <the module's test class path> ci/Repeat.java <budget s> <stall s> <class>...}, from the module's
 * folder. Each class runs until it has used its budget; a run started within the budget runs to its end. Tests that
 * carry a tag are left out, as the areas' builds leave them out by default.
 *
 * <p>Prints one line for each class: its runs and their time. Exits 1 at the first run that fails, after printing its
 * failures, and at the first run that has not ended after the stall time, after printing a dump of every thread,
 * virtual threads included. Exits 0 when every run of every class passed.
 */
public final class Repeat {

    public static void main(String[] args) throws Exception {
        long budget = TimeUnit.SECONDS.toNanos(Long.parseLong(args[0]));
        long stall = Long.parseLong(args[1]);
        Launcher launcher = LauncherFactory.create();
        ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> Thread.ofPlatform().daemon().unstarted(r));
        for (int i = 2; i < args.length; i++) {
            String name = args[i];
            LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
                    .selectors(DiscoverySelectors.selectClass(name))
                    .filters(TagFilter.includeTags("none()"))
                    .build();
            long start = System.nanoTime();
            int runs = 0;
            boolean found = true;
            do {
                int run = ++runs;
                ScheduledFuture<?> alarm = watchdog.schedule(() -> stalled(name, run, stall), stall, TimeUnit.SECONDS);
                SummaryGeneratingListener listener = new SummaryGeneratingListener();
                launcher.execute(request, listener);
                alarm.cancel(false);
                TestExecutionSummary summary = listener.getSummary();
                if (summary.getTestsFoundCount() == 0) {
                    System.out.println("repeat: " + name + ": no test to run");
                    found = false;
                    break;
                }
                if (summary.getTotalFailureCount() > 0) {
                    PrintWriter out = new PrintWriter(System.out, true);
                    summary.printFailuresTo(out, 40);
                    System.out.println("repeat: " + name + ": FAILED on run " + run);
                    System.exit(1);
                }
            } while (System.nanoTime() - start < budget);
            if (found) System.out.printf("repeat: %s: %d runs in %.1f s, all passed%n", name, runs, (System.nanoTime() - start) / 1e9);
        }
        System.exit(0);
    }

    /** Prints which run stalled and every thread of this JVM, then ends the JVM with 1. */
    private static void stalled(String name, int run, long stall) {
        try {
            System.out.println("repeat: " + name + ": run " + run + " has not ended after " + stall + " s; the threads:");
            Path dump = Files.createTempDirectory("repeat").resolve("threads.txt");
            ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
                    .dumpThreads(dump.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.TEXT_PLAIN);
            System.out.write(Files.readAllBytes(dump));
            System.out.println("repeat: " + name + ": STALLED on run " + run);
        } catch (Exception | Error e) {
            e.printStackTrace();
        } finally {
            System.out.flush();
            Runtime.getRuntime().halt(1);
        }
    }
}

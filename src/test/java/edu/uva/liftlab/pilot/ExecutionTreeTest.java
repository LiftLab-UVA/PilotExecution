package edu.uva.liftlab.pilot;

import io.opentelemetry.context.Scope;
import org.junit.Test;
import org.pilot.Constants;
import org.pilot.PilotUtil;
import org.pilot.trace.ExecutionTree;
import org.pilot.trace.Recording;
import org.pilot.trace.TraceRecorder;
import org.pilot.trace.TreeComparison;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** The execution tree of a recorded recovery is equal to that of the pilot run before it. */
public class ExecutionTreeTest extends SampleTest {
    private static List<String> trace() throws IOException {
        TraceRecorder.flushQueue();
        return Files.readAllLines(Paths.get(System.getProperty("pilot.trace.file")));
    }

    private static ExecutionTree ofPilotRun(Callable<?> body) throws Exception {
        AtomicInteger id = new AtomicInteger();
        pilot(() -> {
            id.set(PilotUtil.getPilotID());
            return body.call();
        });
        return ExecutionTree.of(trace(), Constants.pilotTraceId(id.get()));
    }

    private static ExecutionTree ofRecovery(Callable<?> body) throws Exception {
        int id;
        try (Scope ignored = Recording.start()) {
            id = Integer.parseInt(Recording.header());
            body.call();
        }
        return ExecutionTree.of(trace(), Constants.recoveryTraceId(id));
    }

    private static TreeComparison compare(Callable<?> body) throws Exception {
        ExecutionTree pilot = ofPilotRun(body);
        ExecutionTree recovery = ofRecovery(body);
        assertNotNull(pilot);
        assertNotNull(recovery);
        return new TreeComparison(pilot, recovery);
    }

    /**
     * The ways in the last list are not recorded in production: periodic tasks, tasks of library
     * classes, and changes of variables.
     */
    @Test(timeout = 300_000)
    @SuppressWarnings("unchecked")
    public void jobsOfOtherThreads() throws Exception {
        Object o = create("Handovers");
        Thread.sleep(300); // the threads are waiting now
        List<String> different = new ArrayList<>();
        for (int round = 1; round <= 2; round++) {
            for (String way : (List<String>) call(o, "ways")) {
                TreeComparison c = compare(() -> {
                    List<Object> results = (List<Object>) call(o, "results"); // this call is also a step
                    int before = results.size();
                    call(o, "give", way);
                    for (int i = 0; i < 200 && results.size() == before; i++) {
                        Thread.sleep(10);
                    }
                    Thread.sleep(50); // until the thread is waiting again
                    return null;
                });
                if (c.distance != 0 && round == 2) {
                    different.add(way);
                } else if (c.distance == 0) {
                    assertTrue(way + "\n" + c, c.recoverySteps >= 3);
                }
            }
        }
        assertEquals(Arrays.asList("scheduleAtFixedRate", "Timer", "ForkJoinPool", "fork",
                "ConcurrentLinkedQueue", "volatile field"), different);
    }

    @Test
    public void reusedResults() throws Exception {
        loader.loadClass(SAMPLES + "Fetcher").getField("remote").set(null, "tree".getBytes());
        Class<?> f = loader.loadClass(SAMPLES + "Fetcher");
        TreeComparison c = compare(() -> call(f, "fetch", 77L));
        assertEquals(c.toString(), 0, c.distance);
        c = new TreeComparison(ofPilotRun(() -> call(f, "fetch", 78L)), ofRecovery(() -> call(f, "fetch", 79L)));
        assertEquals(c.toString(), 0, c.distance);
    }

    @Test
    public void productionIsNotRecorded() throws Exception {
        ofRecovery(() -> call(create("Sample"), "locked", 1));
        int before = trace().size();
        call(create("Sample"), "locked", 1);
        assertEquals(before, trace().size());
    }
}

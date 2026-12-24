package edu.uva.liftlab.pilot;

import org.junit.Test;
import org.pilot.PilotUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * Jobs that a run hands to other threads in different ways are executed once, with the id of the
 * run, and have no effect on production.
 */
public class ContextPropagationTest extends SampleTest {
    @Test(timeout = 300_000)
    @SuppressWarnings("unchecked")
    public void everyWayToGiveAJobToAnotherThread() throws Exception {
        Object o = create("Handovers");
        List<String> ways = (List<String>) call(o, "ways");
        Thread.sleep(300); // the threads are waiting now
        List<String> wrong = new ArrayList<>();
        for (int round = 1; round <= 2; round++) {
            for (String way : ways) {
                List<Object> ids = new ArrayList<>();
                try {
                    pilot(() -> {
                        ids.add(PilotUtil.getPilotID());
                        call(o, "give", way);
                        waitFor(o, Collections.singletonList(PilotUtil.getPilotID()));
                        Thread.sleep(20);
                        return ids.addAll((List<Object>) call(o, "results"));
                    });
                } catch (AssertionError e) {
                    wrong.add(way + ", round " + round + ": " + e.getMessage());
                }
                if (ids.size() == 2 && !ids.get(0).equals(ids.get(1)) || ids.size() > 2) {
                    wrong.add(way + ": run and executions " + ids);
                }
                assertEquals("production after " + way, Collections.emptyList(), call(o, "results"));
            }
        }
        assertEquals(String.join("\n", wrong), 0, wrong.size());
        for (int i = 0; i < ways.size(); i++) { // the threads of production still work
            call(o, "give", ways.get(i));
            waitFor(o, Collections.nCopies(i + 1, 0));
        }
    }
}

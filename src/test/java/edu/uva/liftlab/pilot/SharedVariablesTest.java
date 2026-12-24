package edu.uva.liftlab.pilot;

import org.junit.Test;
import org.pilot.EntryPoint;
import org.pilot.Observation;
import org.pilot.Pilot;
import org.pilot.Policy;
import org.pilot.RunId;
import org.pilot.STATUS;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

/** Production threads that poll variables are forked when a run changes these variables (paper, B.3). */
public class SharedVariablesTest extends SampleTest {
    private static void follows(String cls, String suffix) throws Exception {
        Thread service = (Thread) create("SharedVars$" + cls);
        service.start();
        call(service, "put", "a");
        waitFor(service, Collections.singletonList("0a" + suffix));
        Thread.sleep(50);
        for (int run = 0; run < 3; run++) {
            pilotAgain(() -> {
                call(service, "put", "b");
                waitFor(service, Arrays.asList("0a" + suffix, "1b" + suffix));
                call(service, "put", "c"); // received by the fork
                waitFor(service, Arrays.asList("0a" + suffix, "1b" + suffix, "2c" + suffix));
            });
        }
        assertEquals("production has not seen it", Collections.singletonList("0a" + suffix), call(service, "results"));
        call(service, "put", "d");
        waitFor(service, Arrays.asList("0a" + suffix, "1d" + suffix));
        call(service, "shutdown");
        service.join(5000);
        assertFalse(service.isAlive());
    }

    /** Production uses the same locks all the time here, so a run may be aborted. */
    private static void pilotAgain(EntryPoint body) {
        for (int i = 0; ; i++) {
            RunId run = Pilot.start(body, Policy.defaults());
            STATUS s = Pilot.waitFinishOrAbort(run);
            if (s != STATUS.ABORTED || i == 20) {
                assertEquals(Pilot.report(run).toString(), STATUS.SUCCESS, s);
                return;
            }
        }
    }

    @Test(timeout = 60_000)
    public void inAnotherObject() throws Exception {
        follows("OtherObject", "");
    }

    @Test(timeout = 60_000)
    public void staticField() throws Exception {
        follows("Static", "");
    }

    @Test(timeout = 60_000)
    public void atomic() throws Exception {
        follows("Atomic", "");
    }

    @Test(timeout = 60_000)
    public void mapFromGetter() throws Exception {
        follows("MapFromGetter", "");
    }

    @Test(timeout = 60_000)
    public void mapAsArgument() throws Exception {
        follows("MapAsArgument", "");
    }

    @Test(timeout = 60_000)
    public void listInMap() throws Exception {
        follows("ListInMap", "");
    }

    @Test(timeout = 60_000)
    public void array() throws Exception {
        follows("Array", "");
    }

    @Test(timeout = 60_000)
    public void capturedByALambda() throws Exception {
        follows("Captured", "");
    }

    @Test(timeout = 60_000)
    public void timedConditionWithItsLock() throws Exception {
        follows("TimedCondition", "true");
    }

    @Test(timeout = 60_000)
    public void replacedByTheRun() throws Exception {
        follows("Replaced", "");
    }

    @Test(timeout = 60_000)
    public void inTheElementsOfACollection() throws Exception {
        follows("Elements", "");
    }

    /** A run that ends with the change of a variable waits for the effects of this change. */
    @Test(timeout = 60_000)
    public void theConsequencesOfTheLastChangeBelongToTheRun() throws Exception {
        Thread service = (Thread) create("SharedVars$Failing");
        service.start();
        Thread.sleep(100);
        for (int run = 0; run < 3; run++) {
            pilot(STATUS.FAIL, () -> {
                call(service, "put", "bad"); // received by the production thread
                return null;
            });
            pilot(STATUS.FAIL, () -> {
                call(service, "put", "good");
                waitFor(service, Collections.singletonList("0good"));
                Thread.sleep(100); // the fork is idle now
                call(service, "put", "bad");
                return null;
            });
        }
        assertEquals(Collections.emptyList(), call(service, "results"));
        assertTrue(service.isAlive());
        call(service, "shutdown");
        service.join(5000);
    }

    /** The thread is forked when it returns to its loop. */
    @Test(timeout = 60_000)
    public void aBusyThread() throws Exception {
        Thread service = (Thread) create("SharedVars$Busy");
        service.start();
        Thread.sleep(100); // the thread has entered its loop
        for (int run = 0; run < 3; run++) {
            call(service, "work");
            Thread.sleep(100);
            RunId id = Pilot.start(() -> call(service, "put", "b"), Policy.defaults());
            // the run waits for the thread without a call
            assertEquals(STATUS.SUCCESS, Pilot.waitFinishOrAbort(id));
            assertEquals(1, forks(id));
            assertEquals(Collections.emptyList(), call(service, "results"));
        }
        call(service, "shutdown");
        service.join(5000);
    }

    private static long forks(RunId id) {
        return Pilot.report(id).events.stream().filter(o -> o.kind == Observation.Kind.FORK).count();
    }

    @Test(timeout = 60_000)
    public void onlyTheThreadThatReadsTheVariableIsForked() throws Exception {
        Thread one = (Thread) create("SharedVars$Bystander");
        Thread other = (Thread) create("SharedVars$Bystander");
        one.start();
        other.start();
        Thread.sleep(100);
        RunId run = Pilot.start(() -> {
            call(one, "put", "a");
            waitFor(one, Collections.singletonList("0a"));
        }, Policy.defaults());
        assertEquals(STATUS.SUCCESS, Pilot.waitFinishOrAbort(run));
        assertEquals(1, forks(run));
        for (Thread t : Arrays.asList(one, other)) {
            assertEquals(Collections.emptyList(), call(t, "results"));
            call(t, "shutdown");
            t.join(5000);
        }
    }
}

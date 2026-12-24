package edu.uva.liftlab.pilot;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

import static org.junit.Assert.*;

/** Production threads that a run needs are found and forked without configuration. */
public class ServiceThreadsTest extends SampleTest {
    private static void forks(String cls, String suffix) throws Exception {
        Thread service = (Thread) create("Services$" + cls);
        service.start();
        call(service, "put", "a");
        waitFor(service, Collections.singletonList("0a" + suffix));
        Thread.sleep(50); // the thread is waiting again
        for (int run = 0; run < 3; run++) {
            pilot(() -> {
                call(service, "put", "b");
                waitFor(service, Arrays.asList("0a" + suffix, "1b" + suffix));
                call(service, "put", "c");
                waitFor(service, Arrays.asList("0a" + suffix, "1b" + suffix, "2c" + suffix));
                return null;
            });
        }
        assertEquals("production has not seen the work", Collections.singletonList("0a" + suffix),
                call(service, "results"));
        call(service, "put", "d");
        waitFor(service, Arrays.asList("0a" + suffix, "1d" + suffix));
        call(service, "shutdown");
        service.join(5000);
        assertFalse(service.isAlive());
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            assertFalse("left behind: " + t, t != service && t.isAlive() && service.getClass().isInstance(t));
        }
    }

    @Test(timeout = 60_000)
    public void sharedVariable() throws Exception {
        forks("Polling", "");
    }

    @Test(timeout = 60_000)
    public void blockingQueue() throws Exception {
        forks("Taking", "");
    }

    @Test(timeout = 60_000)
    public void semaphore() throws Exception {
        forks("Permits", "");
    }

    @Test(timeout = 60_000)
    public void monitorsAroundTheWait() throws Exception {
        forks("Nested", "truefalse");
    }

    @Test(timeout = 60_000)
    public void stagesLatchesAndIterators() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Object s = create("Services");
        for (int run = 0; run < 2; run++) {
            assertEquals("x2[b, x2]0", pilot(() -> call(s, "stages", pool)));
        }
        assertEquals("x2[b, x2]0", call(s, "stages", pool));
        pool.shutdown();
    }

    @Test(timeout = 60_000)
    public void aRunWaitsForTheLastCallback() throws Exception {
        LinkedBlockingQueue<Runnable> io = new LinkedBlockingQueue<>();
        Thread client = new Thread(() -> { // a library thread, which is always in production mode
            try {
                while (true) {
                    Runnable r = io.take();
                    Thread.sleep(300);
                    r.run();
                }
            } catch (InterruptedException e) {
                // end of the test
            }
        });
        client.start();
        Object s = create("Services");
        Consumer<Runnable> send = io::add;
        long start = System.nanoTime();
        pilot(() -> {
            call(s, "ask", send);
            return null;
        });
        assertTrue("the run is not over before the answer", System.nanoTime() - start > 250_000_000L);
        assertEquals("", call(s, "answer"));
        call(s, "ask", send);
        for (int i = 0; i < 200 && !"content!".equals(call(s, "answer")); i++) {
            Thread.sleep(10);
        }
        assertEquals("content!", call(s, "answer"));
        client.interrupt();
    }
}

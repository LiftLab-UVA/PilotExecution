package edu.uva.liftlab.pilot;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.junit.Assert.*;

/** Locks that a thread holds, or gets back, at the point where it is micro-forked. */
public class MicroForkLocksTest extends SampleTest {
    private static final List<String> NOTHING = Collections.emptyList();
    private Thread service;

    private Thread start(String cls) throws Exception {
        service = (Thread) create("LockServices$" + cls);
        service.start();
        for (int i = 0; i < 500 && service.getState() != Thread.State.WAITING; i++) {
            Thread.sleep(10);
        }
        assertEquals(Thread.State.WAITING, service.getState());
        return service;
    }

    @After
    public void productionStillWorks() throws Exception {
        assertEquals("the original still waits", Thread.State.WAITING, service.getState());
        assertEquals("no real lock was touched", true, call(service, "isFree"));
        int before = ((List<?>) call(service, "results")).size();
        call(service, "put", "p");
        for (int i = 0; i < 500 && ((List<?>) call(service, "results")).size() == before; i++) {
            Thread.sleep(10);
        }
        assertTrue(call(service, "results").toString(), ((List<?>) call(service, "results")).size() > before);
        call(service, "shutdown");
        service.join(5000);
        assertFalse(service.isAlive());
    }

    @Test(timeout = 60_000)
    public void theForkHoldsTheLockAsOftenAsTheOriginal() throws Exception {
        start("Reentrant");
        for (int run = 0; run < 3; run++) {
            pilot(() -> {
                call(service, "put", "a");
                waitFor(service, Collections.singletonList("a20"));
                call(service, "put", "b"); // needs the lock, so the fork has released it completely
                waitFor(service, Arrays.asList("a20", "b20"));
                return null;
            });
        }
        assertEquals(NOTHING, call(service, "results"));
    }

    /** The original holds the outer lock during the whole run. In the run, the fork has released it. */
    private void outer(String cls, String results) throws Exception {
        start(cls);
        for (int run = 0; run < 3; run++) {
            assertEquals("used after " + results, pilot(() -> {
                call(service, "put", "a");
                return call(service, "useOuter"); // waits for the fork, as in production
            }));
        }
        assertEquals(NOTHING, call(service, "results"));
    }

    @Test(timeout = 60_000)
    public void anOuterLockPassesToTheFork() throws Exception {
        outer("OuterLock", "[atrue]");
    }

    @Test(timeout = 60_000)
    public void anOuterMonitorPassesToTheFork() throws Exception {
        outer("OuterMonitor", "[atrue]");
    }

    @Test(timeout = 60_000)
    public void aLockForReadingPassesToTheFork() throws Exception {
        outer("OuterRead", "[a2, inside]");
    }

    @Test(timeout = 60_000)
    public void aLockForWritingPassesToTheFork() throws Exception {
        outer("OuterWrite", "[a2, inside]");
    }

    @Test(timeout = 60_000)
    public void aMonitorEnteredTwiceIsReleasedAtTheEndOfTheOuterBlock() throws Exception {
        start("ReentrantMonitor");
        for (int run = 0; run < 3; run++) {
            assertEquals("used after [atrue, inside]", pilot(() -> {
                call(service, "put", "a");
                waitFor(service, Collections.singletonList("atrue"));
                return call(service, "useOuter");
            }));
        }
    }

    @Test(timeout = 60_000)
    public void theForkAndOtherPhantomThreadsExcludeEachOther() throws Exception {
        start("Counting");
        assertEquals(200, pilot(() -> {
            call(service, "put", "a");
            for (int i = 0; i < 100; i++) {
                call(service, "increment");
            }
            waitFor(service, Collections.singletonList("a"));
            return call(service, "count");
        }));
        assertEquals(0, call(service, "count"));
    }

    @Test(timeout = 60_000)
    public void productionDoesNotWaitForTheFork() throws Exception {
        start("Slow");
        CountDownLatch inside = new CountDownLatch(1);
        List<Long> millis = new ArrayList<>();
        Thread production = new Thread(() -> {
            try {
                inside.await();
                for (int i = 0; i < 20; i++) {
                    long start = System.nanoTime();
                    call(service, "isFree");
                    ((java.util.concurrent.locks.ReentrantLock) lock()).lock();
                    ((java.util.concurrent.locks.ReentrantLock) lock()).unlock();
                    millis.add((System.nanoTime() - start) / 1_000_000);
                    Thread.sleep(10);
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        production.start();
        assertEquals(Arrays.asList("begin a", "end a"), pilot(() -> {
            call(service, "put", "a");
            waitFor(service, Collections.singletonList("begin a"));
            inside.countDown();
            waitFor(service, Arrays.asList("begin a", "end a"));
            return call(service, "results");
        }));
        production.join();
        assertEquals(20, millis.size());
        assertTrue(millis.toString(), Collections.max(millis) < 100);
        assertEquals(NOTHING, call(service, "results"));
    }

    private Object lock() throws Exception {
        java.lang.reflect.Field f = service.getClass().getSuperclass().getDeclaredField("lock");
        f.setAccessible(true);
        return f.get(service);
    }
}

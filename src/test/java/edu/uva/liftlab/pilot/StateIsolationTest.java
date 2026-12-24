package edu.uva.liftlab.pilot;

import org.junit.Test;
import org.pilot.PilotUtil;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** A run has no effect on the state of production, including the content of library objects. */
public class StateIsolationTest extends SampleTest {
    private final File f;
    private final File g;
    private final Object storage;

    public StateIsolationTest() throws Exception {
        f = File.createTempFile("storage", ".f");
        g = File.createTempFile("storage", ".g");
        storage = create("Storage", f, g);
    }

    private static String text(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()));
    }

    @Test
    public void openFilesAndBuffers() throws Exception {
        call(storage, "write", "aa");
        Object before = call(storage, "state");
        Object pilot = pilot(() -> {
            assertEquals("the run starts from the state of production", before, call(storage, "state"));
            call(storage, "write", "bbb");
            call(storage, "close");
            return call(storage, "state");
        });
        assertEquals(before, call(storage, "state"));
        assertEquals("production has not flushed yet", "", text(f));
        assertEquals("aa", text(g));
        call(storage, "write", "bbb");
        call(storage, "close");
        assertEquals("the streams are still open", "aabbb", text(f));
        assertEquals("aabbb", text(g));
        assertEquals("pilot and production compute the same", call(storage, "state"), pilot);
    }

    @Test
    public void garbageCollectionOfObjectsOfTheRun() throws Exception {
        Class<?> c = loader.loadClass(SAMPLES + "Storage");
        int before = (int) call(c, "finalized");
        pilot(() -> call(c, "useResource"));
        for (int i = 0; i < 5; i++) {
            System.gc();
            System.runFinalization();
        }
        assertEquals("the run has closed it", before, call(c, "finalized"));
    }

    @Test
    public void productionReleasesMemoryAfterTheRun() throws Exception {
        Object released = field(storage, "released");
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Object> during = new AtomicReference<>();
        Thread production = new Thread(() -> {
            try {
                reading.await();
                call(storage, "release");
                during.set(released.toString());
            } catch (Exception e) {
                during.set(e);
            }
            go.countDown();
        });
        production.start();
        pilot(() -> {
            reading.countDown();
            return go.await(5, java.util.concurrent.TimeUnit.SECONDS);
        });
        assertEquals("a run may still read it", "0", during.get());
        for (int i = 0; i < 300 && released.toString().equals("0"); i++) {
            Thread.sleep(10);
        }
        assertEquals("1", released.toString());
        call(storage, "release");
        assertEquals("at once without a run", "2", released.toString());
    }

    @Test
    public void workOfProductionIsDetached() throws Exception {
        call(storage, "startWork", "production");
        assertEquals("the run does not wait for it", 1, pilot(() -> call(storage, "startWork", "pilot")));
        assertEquals(2, call(storage, "startWork", "more"));
    }

    @Test
    public void objectsThatBelongTogetherAreCopiedTogether() throws Exception {
        call(storage, "append", "a");
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch changed = new CountDownLatch(1);
        Thread production = new Thread(() -> {
            try {
                read.await();
                call(storage, "append", "b");
                changed.countDown();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        production.start();
        pilot(() -> {
            assertEquals(1L, call(storage, "logEnd"));
            read.countDown();
            changed.await();
            assertEquals("as of the first access", 1, call(storage, "logSize"));
            return null;
        });
        assertEquals(2, call(storage, "logSize"));
    }

    /** Constructors have no pilot version, but a run does not use the locks of production there either. */
    @Test
    public void aLockInAConstructorDoesNotDelayProduction() throws Exception {
        call(storage, "append", "a");
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch appended = new CountDownLatch(1);
        Thread production = new Thread(() -> {
            try {
                reading.await();
                call(storage, "append", "b");
                appended.countDown();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        production.start();
        assertEquals(1L, (long) pilot(() -> (Long) call(storage, "read", (Runnable) () -> {
            reading.countDown();
            try {
                assertTrue("production waits for the run", appended.await(5, java.util.concurrent.TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        })));
        assertEquals(2L, call(storage, "read", (Runnable) () -> { }));
        Object log = field(storage, "log");
        synchronized (log) {
            Thread run = new Thread(() -> pilot(() -> call(storage, "read", (Runnable) () -> { })));
            run.start();
            run.join(300);
            assertTrue("the run waits for production", run.isAlive());
        }
    }

    @Test
    public void aThreadOfAFinishedRunCannotChangeTheNextOne() throws Exception {
        Object s = create("Sample");
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Throwable> end = new AtomicReference<>();
        io.opentelemetry.context.Context first = PilotUtil.start(() -> {
            try {
                while (true) {
                    call(s, "locked", 0); // this code never waits, so it is not interrupted
                    started.countDown();
                }
            } catch (Throwable t) {
                end.set(t);
            }
        });
        started.await();
        org.pilot.concurrency.ThreadManager.registry()
                .finish(PilotUtil.getPilotID(first), org.pilot.STATUS.FAIL, "over");
        assertEquals(3, pilot(() -> {
            for (int i = 1; i < 3; i++) {
                assertEquals(i, call(s, "locked", 0));
            }
            return call(s, "locked", 0);
        }));
        for (int i = 0; i < 300 && end.get() == null; i++) {
            Thread.sleep(10);
        }
        assertTrue(String.valueOf(end.get()), end.get() instanceof org.pilot.concurrency.PilotAbortedError);
        assertEquals(1, call(s, "locked", 0));
    }

    @Test
    public void productionDoesNotKeepObjectsOfTheRunAlive() throws Exception {
        Object s = create("Sample");
        java.lang.ref.WeakReference<?>[] refs = pilot(() -> {
            call(s, "objectsCreatedInTheRun");
            call(s, "change");
            return new java.lang.ref.WeakReference<?>[]{
                    new java.lang.ref.WeakReference<>(field(s, "peer$shadow")),
                    new java.lang.ref.WeakReference<>(field(s, "list$shadow")),
                    new java.lang.ref.WeakReference<>(field(s, "REGISTRY$shadow"))};
        });
        for (java.lang.ref.WeakReference<?> r : refs) {
            for (int i = 0; i < 100 && r.get() != null; i++) {
                System.gc();
                Thread.sleep(10);
            }
            assertNull("still in memory after the run", r.get());
        }
        assertNotNull(pilot(() -> call(s, "state")));
    }

    /** Calls a method in two runs and then in production, and checks that all three return the same state. */
    private static void sameInEveryRun(String method) throws Exception {
        Object o = create("Isolation");
        Object first = pilot(() -> call(o, method));
        assertEquals("the next run", first, pilot(() -> call(o, method)));
        assertEquals("production", first, call(o, method));
        assertNotEquals("the method does change something", first, call(o, method));
    }

    @Test
    public void fieldUpdaters() throws Exception {
        sameInEveryRun("updaters");
    }

    @Test
    public void systemProperties() throws Exception {
        Object o = create("Isolation");
        assertEquals("nonefalse nonefalse1true null", pilot(() -> call(o, "properties")));
        assertNull(System.getProperty("isolation.flag"));
        assertEquals("nonefalse nonefalse1true null", pilot(() -> call(o, "properties")));
        assertNull(System.getProperty("isolation.test"));
        System.setProperty("isolation.test", "p");
        assertEquals("pfalse pfalse1true null", pilot(() -> call(o, "properties")));
        assertEquals("p", System.getProperty("isolation.test"));
        assertEquals("pfalse pfalse1true null", call(o, "properties"));
        assertEquals("true", System.clearProperty("isolation.flag"));
    }

    @Test
    public void mutableConstantsOfInterfaces() throws Exception {
        sameInEveryRun("constants");
    }

    @Test
    public void stateInheritedFromTheJavaLibrary() throws Exception {
        sameInEveryRun("inherited");
    }

    @Test
    public void collectionsOfTheTargetSystem() throws Exception {
        sameInEveryRun("collections");
    }

    @Test
    public void keysWithStateOfTheirOwn() throws Exception {
        sameInEveryRun("keys");
    }

    @Test
    public void classesThatARunInitializes() throws Exception {
        sameInEveryRun("late");
    }

    @Test
    public void reflection() throws Exception {
        sameInEveryRun("reflection");
    }

    @Test
    public void clonesOfObjects() throws Exception {
        sameInEveryRun("copies");
    }

    /** The use of objects that cannot be isolated ends the run with an error. */
    @Test
    public void settingsOfTheProcessAndOtherPrograms() throws Exception {
        Object o = create("Isolation");
        java.util.Locale locale = java.util.Locale.getDefault();
        java.io.PrintStream out = System.out;
        for (String what : new String[]{"locale", "handler", "out", f + ".touched"}) {
            pilot(org.pilot.STATUS.FAIL, () -> call(o, "changesTheProcess", what));
        }
        assertEquals(locale, java.util.Locale.getDefault());
        assertNull(Thread.getDefaultUncaughtExceptionHandler());
        assertSame(out, System.out);
        assertFalse(new File(f + ".touched").exists());
    }

    private static Object field(Object o, String name) throws Exception {
        java.lang.reflect.Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }
}

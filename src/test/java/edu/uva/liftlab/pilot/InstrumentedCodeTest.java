package edu.uva.liftlab.pilot;

import org.junit.Test;
import org.pilot.PilotUtil;
import org.pilot.STATUS;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/** Tests of the code that the engine generates. */
public class InstrumentedCodeTest extends SampleTest {
    @Test
    public void stateOfProductionIsUntouched() throws Exception {
        Object s = create("Sample");
        String before = (String) call(s, "state");
        String pilot = pilot(() -> {
            assertEquals("the run starts from the state of production", before, call(s, "state"));
            call(s, "change");
            return (String) call(s, "state");
        });
        assertEquals(before, call(s, "state"));
        String second = pilot(() -> {
            assertEquals("a new run starts afresh", before, call(s, "state"));
            call(s, "change");
            return (String) call(s, "state");
        });
        assertEquals(pilot, second);
        call(s, "change");
        assertEquals("pilot and production compute the same", call(s, "state"), pilot);
    }

    @Test
    public void objectsCreatedInTheRun() throws Exception {
        Object s = create("Sample");
        assertEquals("[later] [first, x] hello bob11", pilot(() -> call(s, "objectsCreatedInTheRun")));
        assertEquals("[later] [first, x] hello bob11", call(s, "objectsCreatedInTheRun"));
    }

    @Test
    public void controlFlow() throws Exception {
        Class<?> c = loader.loadClass(SAMPLES + "Sample");
        Object s = create("Sample");
        List<Object> pilot = pilot(() -> Arrays.asList(call(c, "startsWithLoop"), call(c, "startsWithTry"),
                call(s, "locked", 3), call(s, "locked", 0), call(s, "lockedFailure")));
        assertEquals(Arrays.asList(5, 6, 1, 2, 7), pilot);
        assertEquals(pilot, Arrays.asList(call(c, "startsWithLoop"), call(c, "startsWithTry"),
                call(s, "locked", 3), call(s, "locked", 0), call(s, "lockedFailure")));
    }

    @Test
    public void handlersReadLocalsOfTheirBlock() throws Exception {
        Class<?> c = loader.loadClass(SAMPLES + "Sample");
        assertEquals(-1, call(c, "handlerReadsLocal", (Object) new String[]{"x"}));
        assertEquals(-1, pilot(() -> call(c, "handlerReadsLocal", (Object) new String[]{"x"})));
    }

    @Test
    public void aPhantomNeverBlocksProductionAtAMonitor() throws Exception {
        Object s = create("Sample");
        synchronized (s) { // production holds the lock for a long time; the run neither blocks forever nor fails
            Thread run = new Thread(() -> PilotUtil.waitUntilPilotExecutionFinished(PilotUtil.start(() -> {
                try {
                    call(s, "locked", 1);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            })));
            run.start();
            Thread.sleep(300);
            long start = System.nanoTime();
            call(s, "locked", 1);
            assertTrue(System.nanoTime() - start < 100_000_000);
        }
    }

    @Test
    public void files() throws Exception {
        Object s = create("Sample");
        File f = File.createTempFile("sample", "");
        File g = new File(f.getPath() + ".new");
        call(s, "write", f, "a");
        pilot(() -> {
            call(s, "write", f, "b");
            assertEquals(true, call(s, "replace", f, g));
            return null;
        });
        assertEquals("a", new String(Files.readAllBytes(f.toPath())));
        assertFalse(g.exists());
        assertEquals(true, call(s, "replace", f, g));
    }

    @Test
    public void threadsAndExecutorsStayInTheRun() throws Exception {
        Object s = create("Sample");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        assertEquals(1112, pilot(() -> call(s, "threads", pool)));
        assertEquals(1112, call(s, "threads", pool));
        pool.shutdown();
    }

    @Test
    public void microForkOfAWaitingServiceThread() throws Exception {
        Object service = create("Sample$Service");
        Thread t = new Thread((Runnable) service);
        t.start();
        call(service, "add", "a");
        waitFor(service, Collections.singletonList("0a!3.01"));
        for (int round = 0; round < 3; round++) {
            assertEquals("the forked thread has the locals of the original",
                    Arrays.asList("0a!3.01", "1b!6.02", "2c!12.03"), pilot(() -> {
                        call(service, "add", "b");
                        waitFor(service, Arrays.asList("0a!3.01", "1b!6.02"));
                        call(service, "add", "c"); // for the same forked thread, which is in its loop now
                        waitFor(service, Arrays.asList("0a!3.01", "1b!6.02", "2c!12.03"));
                        return call(service, "results");
                    }));
        }
        assertEquals(Collections.singletonList("0a!3.01"), call(service, "results"));
        call(service, "add", "d");
        waitFor(service, Arrays.asList("0a!3.01", "1d!6.02"));
        call(service, "stop");
        t.join(5000);
        assertFalse(t.isAlive());
    }

    @Test
    public void microForkAtAMonitor() throws Exception {
        Object service = create("Sample$MonitorService");
        ((Thread) service).start();
        call(service, "put", "a");
        waitFor(service, Collections.singletonList("a"));
        Thread.sleep(50);
        pilot(() -> {
            call(service, "put", "b");
            waitFor(service, Arrays.asList("a", "b"));
            return null;
        });
        assertEquals(Collections.singletonList("a"), call(service, "results"));
        call(service, "put", "stop");
        ((Thread) service).join(5000);
        assertFalse(((Thread) service).isAlive());
    }

    @Test
    public void configuredBehaviour() throws Exception {
        Class<?> c = loader.loadClass(SAMPLES + "Sample");
        Object s = create("Sample");
        assertEquals(0, pilot(() -> call(c, "sideEffect")));
        assertEquals(1, call(c, "sideEffect"));
        pilot(STATUS.FAIL, () -> call(s, "failsQuietly"));
        call(s, "failsQuietly");
        pilot(STATUS.FAIL, () -> call(s, "exits")); // the JVM has not ended
    }

    @Test
    public void executionTree() throws IOException, Exception {
        Object s = create("Sample");
        pilot(() -> call(s, "locked", 1));
        List<String> trace = new ArrayList<>(Files.readAllLines(Paths.get(System.getProperty("pilot.trace.file"))));
        assertTrue(trace.toString(), trace.toString().contains("Sample.locked"));
    }

    private static Object field(Class<?> c, String name) throws Exception {
        return c.getField(name).get(null);
    }

    @Test
    public void productionReusesTransfersOfPilotRuns() throws Exception {
        Class<?> f = loader.loadClass(SAMPLES + "Fetcher");
        java.util.Queue<?> requests = (java.util.Queue<?>) field(f, "REQUESTS");
        f.getField("remote").set(null, "abcdefgh".getBytes());

        assertEquals("f:abcdefgh", pilot(() -> call(f, "fetch", 1L)));
        assertEquals("a pilot run does the transfer", "f:abcdefgh", pilot(() -> call(f, "fetch", 1L)));
        requests.clear();
        assertEquals("f:abcdefgh", call(f, "fetch", 1L));
        assertEquals("production takes the data of the pilot run", 0, requests.size());
        assertEquals("f:abcdefgh", call(f, "fetch", 1L));
        assertEquals("but only once", 1, requests.size());

        pilot(() -> call(f, "fetch", 1L));
        requests.clear();
        f.getField("remote").set(null, "ABCDEFGH".getBytes());
        assertEquals("the file has changed", "f:ABCDEFGH", call(f, "fetch", 2L));
        assertEquals(1, requests.size());

        pilot(() -> call(f, "fetch", new Object[]{null}));
        requests.clear();
        assertEquals("f:ABCDEFGH", call(f, "fetch", new Object[]{null}));
        assertEquals("without a checksum nothing is reused", 1, requests.size());

        assertEquals((int) 'A', pilot(() -> call(f, "range", 5L)));
        requests.clear();
        assertEquals((int) 'A', call(f, "range", 5L));
        assertEquals("inner class", 0, requests.size());
    }

    /** The files of a run are available shortly after its result. */
    private static void waitForFile(String name) throws Exception {
        java.lang.reflect.Method has = Class.forName("org.pilot.filesystem.WrittenFiles")
                .getDeclaredMethod("has", Path.class);
        has.setAccessible(true);
        for (int i = 0; i < 500 && !(Boolean) has.invoke(null, Paths.get(name)); i++) {
            Thread.sleep(10);
        }
    }

    @Test
    public void productionTakesOverFilesOfPilotRuns() throws Exception {
        Class<?> f = loader.loadClass(SAMPLES + "Fetcher");
        Path dir = Files.createTempDirectory("stored");
        byte[] content = new byte[200_000];
        new java.util.Random(2).nextBytes(content);
        for (boolean plain : new boolean[]{true, false}) {
            f.getField("remote").set(null, content);
            pilot(() -> call(f, "store", dir.resolve("index.1").toFile(), plain));
            waitForFile("stored");
            assertFalse(Files.exists(dir.resolve("index.1")));
            Path real = dir.resolve("index." + plain);
            String expected = plain ? "ReusedFileStream" : "ReusedFile";
            assertEquals(expected, call(f, "store", real.toFile(), plain));
            assertArrayEquals(content, Files.readAllBytes(real.resolve("stored")));

            pilot(() -> call(f, "store", dir.resolve("index.1").toFile(), plain));
            waitForFile("stored");
            byte[] changed = content.clone();
            changed[150_000]++;
            f.getField("remote").set(null, changed);
            assertEquals(expected, call(f, "store", real.resolve("new").toFile(), plain));
            assertArrayEquals(changed, Files.readAllBytes(real.resolve("new/stored")));
        }
    }

    /** Waits until the results of the last run are available. */
    private static void waitForResults() throws Exception {
        waitForFile("received");
        java.lang.reflect.Field files = Class.forName("org.pilot.PilotCache").getDeclaredField("FILES");
        files.setAccessible(true);
        for (int i = 0; i < 500 && !((java.util.Map<?, ?>) files.get(null)).isEmpty(); i++) {
            Thread.sleep(10);
        }
    }

    @Test
    public void productionSkipsAMethodThatWritesAFile() throws Exception {
        Class<?> f = loader.loadClass(SAMPLES + "Fetcher");
        java.util.Queue<?> requests = (java.util.Queue<?>) field(f, "REQUESTS");
        Path dir = Files.createTempDirectory("received");
        byte[] content = new byte[200_500];
        new java.util.Random(3).nextBytes(content);
        f.getField("remote").set(null, content);
        int n = 0;
        for (String footer : new String[]{"", "end"}) {
            byte[] expected = Arrays.copyOf(content, content.length + footer.length());
            System.arraycopy(footer.getBytes(), 0, expected, content.length, footer.length());
            for (boolean modified : new boolean[]{false, true}) {
                long checksum = 100 + n;
                java.io.File real = dir.resolve("index." + n++).toFile();
                assertEquals("7 200500 received",
                        pilot(() -> call(f, "download", dir.resolve("index").toFile(), checksum, footer)));
                waitForResults();
                if (modified) {
                    Path run = Paths.get(System.getProperty("pilot.shadow.dir"));
                    try (Stream<Path> files = Files.walk(run)) {
                        for (Path p : (Iterable<Path>) files.filter(p -> p.endsWith("received"))::iterator) {
                            byte[] b = Files.readAllBytes(p);
                            b[10]++;
                            Files.write(p, b);
                        }
                    }
                }
                requests.clear();
                assertEquals("7 200500 received", call(f, "download", real, checksum, footer));
                assertEquals("skipped if the file is still that of the run", modified ? 1 : 0, requests.size());
                assertArrayEquals(expected, Files.readAllBytes(real.toPath().resolve("received")));
            }
        }
    }

    @Test
    public void damagedTransferIsRepeated() throws Exception {
        Class<?> f = loader.loadClass(SAMPLES + "Fetcher");
        java.util.Queue<?> requests = (java.util.Queue<?>) field(f, "REQUESTS");
        f.getField("remote").set(null, "abcdefgh".getBytes());
        pilot(() -> call(f, "fetch", 7L));
        Path entry;
        try (Stream<Path> files = Files.list(Paths.get(System.getProperty("pilot.cache.dir")))) {
            entry = files.max(java.util.Comparator.comparing(p -> p.toFile().lastModified())).get();
        }
        try (Stream<Path> files = Files.list(entry.getParent())) {
            for (Path p : (Iterable<Path>) files::iterator) {
                Files.write(p, "abc".getBytes()); // incomplete transfer
            }
        }
        requests.clear();
        assertEquals("f:abcdefgh", call(f, "fetch", 7L));
        assertEquals("[3]", requests.toString());
    }

    @Test
    public void productionReusesValuesOfPilotRuns() throws Exception {
        Class<?> f = loader.loadClass(SAMPLES + "Fetcher");
        java.util.concurrent.atomic.AtomicInteger plans =
                (java.util.concurrent.atomic.AtomicInteger) field(f, "PLANS");
        List<String> racks = new ArrayList<>(Arrays.asList("a", "b"));
        assertEquals(502L, pilot(() -> call(f, "plan", 5, racks)));
        assertEquals("[n1]", pilot(() -> call(f, "names", "n").toString()));
        plans.set(0);
        assertEquals(502L, call(f, "plan", 5, racks));
        assertEquals("[n1]", call(f, "names", "n").toString());
        assertEquals(0, plans.get());
        racks.add("c");
        assertEquals("the input has changed", 503L, call(f, "plan", 5, racks));
        assertEquals(1, plans.get());
    }
}

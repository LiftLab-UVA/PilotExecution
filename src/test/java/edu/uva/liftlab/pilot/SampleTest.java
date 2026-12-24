package edu.uva.liftlab.pilot;

import org.junit.BeforeClass;
import org.pilot.PilotUtil;
import org.pilot.STATUS;
import org.pilot.concurrency.LocalRegistry;
import org.pilot.concurrency.ThreadManager;

import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

/** Instruments the classes in samples, and runs them in production and in pilot mode. */
public abstract class SampleTest {
    static final String SAMPLES = "edu.uva.liftlab.pilot.samples.";
    static ClassLoader loader;

    @BeforeClass
    public static void instrument() throws Exception {
        if (loader != null) {
            return; // for all test classes in this JVM
        }
        Path dir = Files.createTempDirectory("engine");
        System.setProperty("pilot.trace.file", dir.resolve("trace").toString());
        System.setProperty("pilot.shadow.dir", dir.resolve("shadow").toString());
        System.setProperty("pilot.cache.dir", dir.resolve("cache").toString());
        System.setProperty("pilot.timeout.ms", "10000");
        System.setProperty("pilot.error.grace.ms", "200");
        ThreadManager.setRegistry(new LocalRegistry());

        Path classes = Paths.get("target/test-classes");
        Path jar = dir.resolve("samples.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar));
             Stream<Path> files = Files.walk(classes.resolve("edu/uva/liftlab/pilot/samples"))) {
            for (Path p : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                zip.putNextEntry(new ZipEntry(classes.relativize(p).toString()));
                Files.copy(p, zip);
                zip.closeEntry();
            }
        }
        Properties p = new Properties();
        p.setProperty("include", SAMPLES + "*");
        p.setProperty("trace_classes", SAMPLES + "Sample, " + SAMPLES + "Handovers, " + SAMPLES + "Fetcher");
        p.setProperty("error_report_calls", SAMPLES + "Sample#report:1");
        p.setProperty("pilot_noop_methods", SAMPLES + "Sample#sideEffect");
        p.setProperty("reusable_results", SAMPLES + "Fetcher#open:new.1.name+new.1.checksum+offset, "
                + SAMPLES + "Fetcher$Range#read:new.1.checksum+length, " + SAMPLES + "Fetcher#plan:0+1, "
                + SAMPLES + "Fetcher#names:0, " + SAMPLES + "Fetcher$Download#receive:checksum+done");
        p.setProperty("callback_calls", SAMPLES + "Services#request:1:onComplete");
        p.setProperty("snapshot_types", SAMPLES + "Storage$Log");
        p.setProperty("detached_fields", SAMPLES + "Storage#running");
        p.setProperty("deferred_methods", SAMPLES + "Storage#release");
        p.setProperty("shared_types", "org.junit.*");
        Path conf = dir.resolve("engine.conf");
        try (java.io.Writer w = Files.newBufferedWriter(conf)) {
            p.store(w, null);
        }
        System.setProperty("pilot.engine.conf", conf.toString());
        Path out = dir.resolve("out");
        int broken = new RCMain(new Config(p), RCMain.expand(System.getProperty("java.class.path")),
                Collections.singletonList(jar), out).run();
        assertEquals("classes rejected by the JVM", 0, broken);
        // Child first, because the uninstrumented classes are on the class path of the test.
        loader = new URLClassLoader(new URL[]{out.resolve("samples.jar").toUri().toURL()},
                InstrumentedCodeTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.startsWith(SAMPLES)) {
                    return super.loadClass(name, resolve);
                }
                synchronized (getClassLoadingLock(name)) {
                    Class<?> c = findLoadedClass(name);
                    return c != null ? c : findClass(name);
                }
            }
        };
    }

    static Object create(String cls, Object... args) throws Exception {
        for (java.lang.reflect.Constructor<?> c : loader.loadClass(SAMPLES + cls).getConstructors()) {
            if (c.getParameterCount() == args.length) {
                return c.newInstance(args);
            }
        }
        throw new NoSuchMethodException(cls);
    }

    static Object call(Object o, String name, Object... args) throws Exception {
        for (Class<?> c = o instanceof Class ? (Class<?>) o : o.getClass(); c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == args.length && !m.isBridge()) {
                    m.setAccessible(true);
                    try {
                        return m.invoke(o instanceof Class ? null : o, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        if (e.getCause() instanceof Error) {
                            throw (Error) e.getCause();
                        }
                        throw (Exception) e.getCause();
                    }
                }
            }
        }
        throw new NoSuchMethodException(name);
    }

    static <T> T pilot(STATUS expected, Callable<T> body) {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        STATUS s = PilotUtil.waitUntilPilotExecutionFinished(PilotUtil.start(() -> {
            try {
                result.set(body.call());
            } catch (Throwable t) {
                failure.set(t);
            }
        }));
        if (failure.get() != null && expected == STATUS.SUCCESS) {
            throw new AssertionError(failure.get());
        }
        assertEquals(expected, s);
        return result.get();
    }

    static <T> T pilot(Callable<T> body) {
        return pilot(STATUS.SUCCESS, body);
    }

    static void waitFor(Object service, Object expected) throws Exception {
        for (int i = 0; i < 200 && !call(service, "results").equals(expected); i++) {
            Thread.sleep(10);
        }
        assertEquals(expected, call(service, "results"));
    }
}

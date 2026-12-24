package edu.uva.liftlab.pilot;

import soot.G;
import soot.PackManager;
import soot.Scene;
import soot.SootClass;
import soot.baf.BafASMBackend;
import soot.options.Options;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * The PILOT engine: reads the jars of the target system and writes instrumented jars.
 *
 * <pre>
 * RCMain -c CONFIG -x CLASSPATH -o OUTPUT_DIR JAR...
 * </pre>
 *
 * CLASSPATH holds the libraries of the target system and the pilot runtime; an entry DIR/* stands
 * for all jars in DIR. The engine runs on the JDK of the target system, which must be 8.
 */
public final class RCMain {
    private final Config config;
    private final List<String> classPath;
    private final List<Path> jars;
    private final Path out;

    RCMain(Config config, List<String> classPath, List<Path> jars, Path out) {
        this.config = config;
        this.classPath = classPath;
        this.jars = jars;
        this.out = out;
    }

    public static void main(String[] args) throws Exception {
        String conf = null;
        String cp = null;
        String out = null;
        List<Path> jars = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("-c") && i + 1 < args.length) {
                conf = args[++i];
            } else if (args[i].equals("-x") && i + 1 < args.length) {
                cp = args[++i];
            } else if (args[i].equals("-o") && i + 1 < args.length) {
                out = args[++i];
            } else if (args[i].startsWith("-")) {
                conf = null;
                break;
            } else {
                jars.add(Paths.get(args[i]));
            }
        }
        if (conf == null || cp == null || out == null || jars.isEmpty()) {
            System.err.println("usage: RCMain -c CONFIG -x CLASSPATH -o OUTPUT_DIR JAR...");
            System.exit(2);
        }
        if (!System.getProperty("java.specification.version").equals("1.8")) {
            System.err.println("The engine needs JDK 8, but runs on " + System.getProperty("java.version"));
            System.exit(2);
        }
        int broken = new RCMain(Config.load(conf), expand(cp), jars, Paths.get(out)).run();
        if (broken > 0) {
            System.err.println(broken + " instrumented classes are invalid");
            System.exit(1);
        }
    }

    static List<String> expand(String classPath) {
        List<String> l = new ArrayList<>();
        for (String e : classPath.split(File.pathSeparator)) {
            if (e.endsWith("/*")) {
                File[] files = new File(e.substring(0, e.length() - 2)).listFiles((d, n) -> n.endsWith(".jar"));
                if (files == null) {
                    throw new IllegalArgumentException("not a directory: " + e);
                }
                Arrays.sort(files);
                for (File f : files) {
                    l.add(f.getPath());
                }
            } else if (!e.isEmpty()) {
                if (!new File(e).exists()) {
                    throw new IllegalArgumentException("not found: " + e);
                }
                l.add(e);
            }
        }
        return l;
    }

    /** @return the number of classes that the JVM rejects */
    int run() throws IOException {
        long start = System.currentTimeMillis();
        Map<String, SootClass> classes = load();
        Instrumenter instrumenter = new Instrumenter(config, classes.values());
        instrumenter.run();

        Map<String, byte[]> code = new HashMap<>();
        classes.forEach((name, c) -> {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            new BafASMBackend(c, Options.v().java_version()).generateClassFile(bytes);
            code.put(name.replace('.', '/') + ".class", bytes.toByteArray());
        });
        Files.createDirectories(out);
        for (Path jar : jars) {
            write(jar, out.resolve(jar.getFileName()), code);
        }
        report(instrumenter, classes.size());
        int broken = verify(classes.keySet());
        System.out.printf("Finished in %d s%n", (System.currentTimeMillis() - start) / 1000);
        return broken;
    }

    private Map<String, SootClass> load() throws IOException {
        G.reset();
        List<String> names = new ArrayList<>();
        for (Path jar : jars) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                    String n = e.nextElement().getName();
                    if (n.endsWith(".class") && !n.startsWith("META-INF/") && !n.endsWith("-info.class")) {
                        String cls = n.substring(0, n.length() - ".class".length()).replace('/', '.');
                        if (config.instruments(cls)) {
                            names.add(cls);
                        }
                    }
                }
            }
        }
        if (names.isEmpty()) {
            throw new IllegalArgumentException("The setting include matches no class in " + jars);
        }
        List<String> path = new ArrayList<>();
        jars.forEach(j -> path.add(j.toString()));
        path.addAll(classPath);
        String jre = System.getProperty("java.home") + "/lib/";
        path.addAll(Arrays.asList(jre + "rt.jar", jre + "jce.jar", jre + "jsse.jar"));

        Options.v().set_soot_classpath(String.join(File.pathSeparator, path));
        Options.v().set_allow_phantom_refs(true); // optional dependencies of the target system
        Options.v().set_java_version(Options.java_version_8);
        Options.v().set_keep_line_number(true);
        Options.v().set_whole_program(false);
        // Keep invokedynamic; Soot would otherwise turn lambdas into classes of its own.
        Options.v().setPhaseOption("jb", "model-lambdametafactory:false");
        // The JVM verifies handlers against every instruction in their range, Soot only against those
        // that can throw; without this it leaves locals undefined for the verifier.
        Options.v().setPhaseOption("jb.tt", "enabled:true");
        Scene.v().loadBasicClasses();
        Map<String, SootClass> classes = new LinkedHashMap<>();
        for (String n : names) {
            SootClass c = Scene.v().loadClass(n, SootClass.BODIES);
            c.setApplicationClass();
            classes.put(n, c);
        }
        Scene.v().loadNecessaryClasses();
        PackManager.v(); // registers the phases that turn bodies into bytecode
        return classes;
    }

    private static void write(Path from, Path to, Map<String, byte[]> code) throws IOException {
        Path tmp = to.resolveSibling(to.getFileName() + ".tmp");
        try (ZipFile in = new ZipFile(from.toFile());
             ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(tmp))) {
            byte[] buffer = new byte[1 << 16];
            for (Enumeration<? extends ZipEntry> e = in.entries(); e.hasMoreElements(); ) {
                String name = e.nextElement().getName();
                zip.putNextEntry(new ZipEntry(name));
                byte[] replaced = code.get(name);
                if (replaced != null) {
                    zip.write(replaced);
                } else {
                    try (InputStream s = in.getInputStream(in.getEntry(name))) {
                        for (int n; (n = s.read(buffer)) > 0; ) {
                            zip.write(buffer, 0, n);
                        }
                    }
                }
                zip.closeEntry();
            }
        }
        Files.move(tmp, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private void report(Instrumenter i, int classes) {
        System.out.printf("%d classes, %d pilot methods, %d redirected calls, %d micro-fork sites, "
                        + "%d shared variables%n",
                classes, i.twins, i.calls.redirected, i.microFork.sites, i.shared.variables());
        i.calls.uncovered.forEach((call, places) ->
                System.out.println("NOT ISOLATED " + call + " in " + new java.util.TreeSet<>(places)));
        i.fields.undeclared.forEach((type, fields) -> System.out.println("SHARED STATE " + type + " in " + fields));
        i.microFork.skipped.forEach(s -> System.out.println("NOT FORKABLE " + s));
        config.unusedEntries().forEach(s -> System.out.println("UNUSED CONFIGURATION " + s));
    }

    /** Lets the JVM link every class, which runs its verifier. */
    private int verify(Iterable<String> names) throws MalformedURLException {
        List<URL> urls = new ArrayList<>();
        for (Path jar : jars) {
            urls.add(out.resolve(jar.getFileName()).toUri().toURL());
        }
        for (String e : classPath) {
            urls.add(new File(e).toURI().toURL());
        }
        int broken = 0;
        URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getSystemClassLoader().getParent());
        for (String n : names) {
            try {
                Class.forName(n, false, loader).getDeclaredMethods();
            } catch (NoClassDefFoundError | ClassNotFoundException e) {
                // An optional dependency is missing, as in the original.
            } catch (LinkageError e) {
                broken++;
                System.err.println("INVALID " + n + ": " + e);
            }
        }
        return broken;
    }
}

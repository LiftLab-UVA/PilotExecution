package edu.uva.liftlab.pilot.samples;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Phaser;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/** Ways to keep and change state, other than the fields of ordinary objects. */
public class Isolation implements Cloneable {
    interface Constants {
        List<String> LIST = new ArrayList<>();
        int[] ARRAY = {0};
    }

    static class Counter extends AtomicLong {
        int calls;

        long next() {
            calls++;
            return incrementAndGet();
        }
    }

    static class Flags extends BitSet {
    }

    static class Permits extends Semaphore {
        Permits() {
            super(9);
        }

        void remove() {
            reducePermits(1);
        }
    }

    static class Ref extends WeakReference<Map<String, String>> {
        final String name;

        Ref(String name, Map<String, String> m) {
            super(m);
            this.name = name;
        }
    }

    /** Collections that store the elements in their own fields. */
    static class Words extends AbstractSet<String> {
        static final Words ALL = new Words();
        private final String[] words = new String[100];
        private int size;

        @Override
        public boolean add(String s) {
            words[size++] = s;
            return true;
        }

        @Override
        public Iterator<String> iterator() {
            return Arrays.asList(words).subList(0, size).iterator();
        }

        @Override
        public int size() {
            return size;
        }
    }

    static class Lines extends AbstractList<String> {
        static final Lines ALL = new Lines();
        private String text = "";

        @Override
        public void add(int i, String s) {
            text += s;
            modCount++;
        }

        @Override
        public String get(int i) {
            return text.substring(i, i + 1);
        }

        @Override
        public int size() {
            return text.length();
        }

        int changes() {
            return modCount;
        }
    }

    static class Lengths extends AbstractMap<String, Integer> {
        static final Lengths ALL = new Lengths();
        private final Words keys = new Words();

        @Override
        public Integer put(String k, Integer v) {
            keys.add(k);
            return null;
        }

        @Override
        public Set<Map.Entry<String, Integer>> entrySet() {
            Map<String, Integer> m = new HashMap<>();
            keys.forEach(k -> m.put(k, k.length()));
            return m.entrySet();
        }
    }

    static class Table extends ConcurrentHashMap<String, String> {
        int writes;

        void store(String k, String v) {
            writes++;
            put(k, v);
        }
    }

    /** Its hash code depends on a field that a run copies. */
    static class Key {
        final List<String> parts = new ArrayList<>();

        Key(String s) {
            parts.add(s);
        }

        @Override
        public int hashCode() {
            return parts.hashCode();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Key && ((Key) o).parts.equals(parts);
        }
    }

    /** Not used before a run does so. */
    static class Late {
        static final List<String> LIST = new ArrayList<>();
        static int count = 5;
    }

    private static final AtomicIntegerFieldUpdater<Isolation> STATE =
            AtomicIntegerFieldUpdater.newUpdater(Isolation.class, "state");
    private static final AtomicLongFieldUpdater<Isolation> TOTAL =
            AtomicLongFieldUpdater.newUpdater(Isolation.class, "total");
    private static final AtomicReferenceFieldUpdater<Isolation, String> NAME =
            AtomicReferenceFieldUpdater.newUpdater(Isolation.class, String.class, "name");

    private volatile int state;
    private volatile long total;
    private volatile String name = "";
    private int plain;
    private final Counter counter = new Counter();
    private final Flags flags = new Flags();
    private final Map<String, String> content = new HashMap<>();
    private final Ref ref = new Ref("ref", content);
    private final Table table = new Table();
    private final Permits permits = new Permits();
    private final Phaser phaser = new Phaser() {
        @Override
        protected boolean onAdvance(int phase, int registeredParties) {
            return false;
        }
    };
    private final Map<Key, String> keyed = new ConcurrentHashMap<>();
    private final Map<Key, String> ordered = new LinkedHashMap<>();
    private final Key key = new Key("k");
    private int[] cloned = {0};

    public Isolation() {
        keyed.put(key, "v");
        ordered.put(key, "v");
    }

    public String updaters() {
        STATE.incrementAndGet(this);
        STATE.compareAndSet(this, state, state + 1);
        TOTAL.addAndGet(this, 5);
        TOTAL.updateAndGet(this, x -> x * 2);
        NAME.set(this, name + "x");
        NAME.accumulateAndGet(this, "y", String::concat);
        return state + " " + STATE.get(this) + " " + total + " " + name;
    }

    public String properties() {
        String before = System.getProperty("isolation.test", "none") + Boolean.getBoolean("isolation.flag");
        System.setProperty("isolation.test", before + "1");
        System.getProperties().setProperty("isolation.flag", "true");
        String after = System.getProperty("isolation.test") + Boolean.getBoolean("isolation.flag");
        System.clearProperty("isolation.test");
        return before + " " + after + " " + System.getProperty("isolation.test");
    }

    public String constants() {
        Constants.LIST.add("x");
        Constants.ARRAY[0]++;
        return Constants.LIST + " " + Constants.ARRAY[0];
    }

    public String inherited() {
        counter.next();
        flags.set(flags.cardinality());
        ref.get().put("a" + ref.get().size(), ref.name);
        table.store("k" + table.size(), "v");
        phaser.register();
        permits.remove();
        permits.tryAcquire();
        return phaser.getRegisteredParties() + " " + permits.availablePermits() + " " + counter + " " + counter.calls + " " + flags + " " + content + " " + table.size() + " " + table.writes;
    }

    public String collections() {
        Words.ALL.add("w" + Words.ALL.size());
        Lines.ALL.add("l");
        Lengths.ALL.put("k" + Lengths.ALL.size(), 1);
        return Words.ALL + " " + Lines.ALL + Lines.ALL.changes() + " " + Lengths.ALL + Lengths.ALL.keySet().size();
    }

    public String keys() {
        String s = keyed.get(key) + ordered.get(key) + keyed.get(new Key("k"));
        keyed.put(new Key("k" + keyed.size()), "w");
        return s + keyed.size();
    }

    public int late() {
        Late.LIST.add("x");
        Late.count++;
        return Late.LIST.size() * 100 + Late.count;
    }

    public int reflection() throws Exception {
        Field f = Isolation.class.getDeclaredField("plain");
        f.setAccessible(true);
        f.setInt(this, f.getInt(this) + 1);
        f.set(this, (Integer) f.get(this) + 1);
        return plain;
    }

    public String copies() throws CloneNotSupportedException {
        plain += 10;
        Isolation c = (Isolation) clone();
        c.cloned[0]++; // the clone shares the array
        c.plain++;
        return plain + " " + c.plain + " " + Arrays.toString(cloned);
    }

    public void changesTheProcess(String what) throws Exception {
        switch (what) {
            case "locale":
                java.util.Locale.setDefault(java.util.Locale.KOREA);
                break;
            case "handler":
                Thread.setDefaultUncaughtExceptionHandler((t, e) -> { });
                break;
            case "out":
                System.setOut(null);
                break;
            default:
                new ProcessBuilder("touch", what).start().waitFor();
        }
    }
}

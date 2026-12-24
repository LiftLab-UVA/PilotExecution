package edu.uva.liftlab.pilot.samples;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** Sample code of a target system. The tests run an instrumented copy of it. */
public class Sample extends Base {
    public interface Greeter {
        List<String> SEEN = new ArrayList<>();

        String name();

        default String greet() {
            return "hello " + name();
        }
    }

    public enum Level {
        LOW, HIGH;
        int uses;

        int use() {
            return ++uses;
        }
    }

    static int counter;
    static final Map<String, Integer> REGISTRY = new HashMap<>();

    int number = 1;
    long big = 1L << 40;
    boolean flag;
    byte small = 3;
    double fraction = 0.5;
    int[] array = {1, 2, 3};
    volatile String text = "production";
    final List<String> list = new ArrayList<>();
    final Map<String, List<Integer>> nested = new LinkedHashMap<>();
    private Sample peer;

    public Sample() {
        list.add("first");
    }

    /** Assigns a captured local before super(), like every anonymous class. */
    Greeter greeter(String who) {
        return new Greeter() {
            private int calls;

            @Override
            public String name() {
                calls++;
                return who + calls + number;
            }
        };
    }

    public void change() {
        counter++;
        number += 41;
        big *= 2;
        flag = !flag;
        small++;
        fraction /= 2;
        array[0] = 99;
        text = "changed";
        list.add("second");
        nested.computeIfAbsent("k", k -> new ArrayList<>()).add(number);
        REGISTRY.put("k", number);
        Level.HIGH.use();
        inherited++;
        hidden();
        Runnable r = () -> number++;
        r.run();
    }

    public String state() {
        return counter + " " + number + " " + big + " " + flag + " " + small + " " + fraction + " "
                + Arrays.toString(array) + " " + text + " " + list + " " + nested + " " + REGISTRY + " "
                + Level.HIGH.uses + " " + inherited + " " + hiddenCalls();
    }

    @Override
    protected void hidden() {
        super.hidden();
        fromSuper++;
    }

    public String objectsCreatedInTheRun() {
        List<String> mine = new ArrayList<>();
        Holder h = new Holder(mine);
        mine.add("later");
        peer = new Sample();
        peer.list.add("x");
        return h.list + " " + peer.list + " " + greeter("bob").greet();
    }

    static final class Holder {
        final List<String> list;

        Holder(List<String> list) {
            this.list = list;
        }
    }

    // control flow that has to be preserved

    static int loops;

    static int startsWithLoop() {
        while (loops < 5) {
            loops++;
        }
        return loops;
    }

    static int startsWithTry() {
        try {
            loops++;
            throw new IllegalStateException();
        } catch (IllegalStateException e) {
            return loops;
        } finally {
            loops += 10;
        }
    }

    static int handlerReadsLocal(String[] a) {
        int pos = 0;
        try {
            return Integer.parseInt(a[pos++]);
        } catch (NumberFormatException e) {
            loops = 0;
            return -pos;
        }
    }

    synchronized int locked(int n) {
        if (n > 0) {
            return locked(n - 1);
        }
        synchronized (list) {
            if (number < 0) {
                throw new IllegalStateException("negative");
            }
            return number++;
        }
    }

    static synchronized int lockedStatic() {
        return ++counter;
    }

    int lockedFailure() {
        number = -1;
        try {
            return locked(2);
        } catch (IllegalStateException e) {
            number = 7;
            return locked(0);
        }
    }

    // files, threads and executors

    public void write(File f, String s) throws IOException {
        try (OutputStream o = new FileOutputStream(f, true)) {
            o.write(s.getBytes());
        }
    }

    public boolean replace(File f, File g) {
        Supplier<Boolean> exists = f::exists;
        return exists.get() && f.renameTo(g) && !f.exists() && new File(g.getPath()).length() > 0;
    }

    static class Worker extends Thread {
        final Sample s;

        Worker(Sample s) {
            this.s = s;
        }

        @Override
        public void run() {
            s.number += 1000;
        }
    }

    public int threads(ExecutorService pool) throws Exception {
        Worker w = new Worker(this);
        w.start();
        w.join();
        Thread t = new Thread(() -> number += 100);
        t.start();
        t.join();
        Future<Integer> f = pool.submit(() -> number += 10);
        f.get();
        CompletableFuture.runAsync(() -> number++, pool).get();
        return number;
    }

    // a service thread that waits for work

    public static class Service implements Runnable {
        final ReentrantLock lock = new ReentrantLock();
        final Condition changed = lock.newCondition();
        final Deque<String> queue = new ArrayDeque<>();
        public final List<String> done = new ArrayList<>();
        volatile boolean stop;

        public void add(String s) {
            lock.lock();
            try {
                queue.add(s);
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        public void stop() {
            stop = true;
            add("stop");
        }

        String next(long prefix, String suffix, byte unused) throws InterruptedException {
            lock.lock();
            try {
                while (queue.isEmpty()) {
                    changed.await();
                }
                return prefix + queue.poll() + suffix;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void run() {
            long round = 0;
            double x = 1.5;
            String suffix = "!";
            int[] seen = new int[1];
            try {
                while (!stop) {
                    String s = new StringBuilder(next(round, suffix, (byte) 1)).toString();
                    round++;
                    x *= 2;
                    seen[0]++;
                    done.add(s + x + seen[0]);
                }
            } catch (InterruptedException e) {
                done.add("interrupted");
            }
        }

        public List<String> results() {
            return new ArrayList<>(done);
        }
    }

    /** The same with a monitor, whose waiter holds the lock of its method. */
    public static class MonitorService extends Thread {
        private String item;
        public final List<String> done = new ArrayList<>();

        public synchronized void put(String s) {
            item = s;
            notifyAll();
        }

        private synchronized String take() throws InterruptedException {
            while (item == null) {
                wait();
            }
            String s = item;
            item = null;
            return s;
        }

        @Override
        public void run() {
            try {
                for (String s; !(s = take()).equals("stop"); ) {
                    done.add(s);
                }
            } catch (InterruptedException e) {
                done.add("interrupted");
            }
        }

        public List<String> results() {
            return new ArrayList<>(done);
        }
    }

    // configured behaviour

    static int sideEffects;

    static int sideEffect() {
        return ++sideEffects;
    }

    static void report(String message, Throwable t) {
    }

    void failsQuietly() {
        try {
            throw new NullPointerException("bug in the recovery code");
        } catch (NullPointerException e) {
            report("retrying", e);
        }
    }

    void exits() {
        System.exit(3);
    }
}

class Base {
    protected int inherited;
    int fromSuper;
    private int hidden;

    protected void hidden() {
        hidden++;
    }

    int hiddenCalls() {
        return hidden + fromSuper;
    }
}

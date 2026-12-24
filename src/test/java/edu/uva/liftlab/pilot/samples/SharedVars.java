package edu.uva.liftlab.pilot.samples;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Threads that receive work through changes of variables, without a signal. */
public class SharedVars {
    /** Polls with take(), which returns null if there is nothing to do. */
    public abstract static class Poller extends Services.Service {
        void pause() throws InterruptedException {
            Thread.sleep(20);
        }
    }

    public static class Shared {
        private volatile String item;
        volatile boolean ready;
        final Map<String, String> tasks = new ConcurrentHashMap<>();
        final Map<String, List<String>> groups = new ConcurrentHashMap<>();

        boolean isReady() {
            return ready;
        }

        void ready(boolean b) {
            ready = b;
        }

        Map<String, String> tasks() {
            return tasks;
        }
    }

    /** The variable is in another object, and is changed by a method of that object. */
    public static class OtherObject extends Poller {
        final Shared state = new Shared();

        @Override
        public void put(String s) {
            state.item = s;
            state.ready(true);
        }

        @Override
        public void run() {
            int round = 0;
            try {
                while (!stop) {
                    if (state.isReady()) {
                        state.ready(false);
                        add(round++ + state.item);
                    }
                    pause();
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    public static class Static extends Poller {
        static volatile String item;

        @Override
        public void put(String s) {
            item = s;
        }

        @Override
        public void run() {
            int round = 0;
            try {
                while (!stop) {
                    if (item != null) {
                        String s = item;
                        item = null;
                        add(round++ + s);
                    }
                    pause();
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    public static class Atomic extends Poller {
        final AtomicReference<String> item = new AtomicReference<>();

        @Override
        public void put(String s) {
            item.set(s);
        }

        @Override
        public void run() {
            int round = 0;
            try {
                while (!stop) {
                    String s = item.getAndSet(null);
                    if (s != null) {
                        add(round++ + s);
                    }
                    pause();
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    /** The writer gets the map from a method. */
    public static class MapFromGetter extends Poller {
        final Shared state = new Shared();

        @Override
        public void put(String s) {
            state.tasks().put("k", s);
        }

        @Override
        public void run() {
            int round = 0;
            try {
                while (!stop) {
                    if (!state.tasks.isEmpty()) {
                        add(round++ + state.tasks.remove("k"));
                    }
                    pause();
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    /** The writer passes the map to a helper. */
    public static class MapAsArgument extends Poller {
        final Map<String, String> tasks = new ConcurrentHashMap<>();

        private static void store(Map<String, String> m, String s) {
            m.put("k", s);
        }

        @Override
        public void put(String s) {
            store(tasks, s);
        }

        @Override
        public void run() {
            int round = 0;
            try {
                while (!stop) {
                    String s = tasks.remove("k");
                    if (s != null) {
                        add(round++ + s);
                    }
                    pause();
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    /** The writer changes a list in the map. */
    public static class ListInMap extends Poller {
        final Shared state = new Shared();

        public ListInMap() {
            state.groups.put("g", new ArrayList<>());
        }

        @Override
        public void put(String s) {
            List<String> group = state.groups.get("g");
            synchronized (group) {
                group.add(s);
            }
        }

        @Override
        public void run() {
            int round = 0;
            try {
                while (!stop) {
                    List<String> group = state.groups.get("g");
                    synchronized (group) {
                        if (!group.isEmpty()) {
                            add(round++ + group.remove(0));
                        }
                    }
                    pause();
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    public static class Array extends Poller {
        final String[] slots = new String[2];

        @Override
        public synchronized void put(String s) {
            slots[1] = s;
        }

        private synchronized String take() {
            String s = slots[1];
            slots[1] = null;
            return s;
        }

        @Override
        public void run() {
            int round = 0;
            try {
                while (!stop) {
                    String s = take();
                    if (s != null) {
                        add(round++ + s);
                    }
                    pause();
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    /** A lambda in a static method, in which the variables are captured locals. */
    public static class Captured extends Poller {
        final AtomicBoolean ready = new AtomicBoolean();
        final AtomicReference<String> item = new AtomicReference<>();

        @Override
        public void put(String s) {
            item.set(s);
            ready.set(true);
        }

        private static Thread worker(Services.Service out, AtomicBoolean ready, AtomicReference<String> item) {
            Thread t = new Thread(() -> {
                int round = 0;
                try {
                    while (!Thread.currentThread().isInterrupted()) {
                        if (ready.compareAndSet(true, false)) {
                            out.add(round++ + item.get());
                        }
                        Thread.sleep(20);
                    }
                } catch (InterruptedException e) {
                    // shutdown
                }
            }, "captured-worker");
            t.setDaemon(true);
            return t;
        }

        @Override
        public void run() {
            Thread t = worker(this, ready, item);
            t.start();
            try {
                t.join();
            } catch (InterruptedException e) {
                t.interrupt();
            }
        }
    }

    /** Waits for a condition with a time limit, and is not signalled. */
    public static class TimedCondition extends Poller {
        final ReentrantLock lock = new ReentrantLock();
        final Condition never = lock.newCondition();
        String item;

        @Override
        public void put(String s) {
            lock.lock();
            try {
                item = s;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void run() {
            int round = 0;
            lock.lock();
            try {
                while (!stop) {
                    if (item != null) {
                        String s = item;
                        item = null;
                        add(round++ + s + lock.isHeldByCurrentThread());
                    }
                    never.awaitNanos(20_000_000);
                }
            } catch (InterruptedException e) {
                // shutdown
            } finally {
                lock.unlock();
            }
        }
    }

    /** Is busy for some time after it has read a variable, while the run changes another one. */
    public static class Busy extends Poller {
        volatile boolean work;
        volatile String item;

        @Override
        public void put(String s) {
            item = s;
        }

        public void work() {
            work = true;
        }

        @Override
        public void run() {
            int round = 0;
            try {
                while (!stop) {
                    if (work) {
                        work = false;
                        long end = System.nanoTime() + 700_000_000;
                        while (System.nanoTime() < end) {
                            Math.sqrt(end);
                        }
                    }
                    String s = item;
                    if (s != null) {
                        item = null;
                        add(round++ + s);
                    }
                    pause();
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    /** The writer replaces the object with the map before it changes the map. */
    public static class Replaced extends Poller {
        volatile Shared state = new Shared();

        @Override
        public void put(String s) {
            state = new Shared();
            state.tasks().put("k", s);
        }

        @Override
        public void run() {
            int round = 0;
            try {
                while (!stop) {
                    String s = state.tasks.remove("k");
                    if (s != null) {
                        add(round++ + s);
                    }
                    pause();
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    /** The flags are in the elements of a collection. */
    public static class Elements extends Poller {
        final List<Shared> all = new ArrayList<>();

        public Elements() {
            all.add(new Shared());
            all.add(new Shared());
        }

        @Override
        public void put(String s) {
            Shared last = all.get(1);
            last.item = s;
            last.ready = true;
        }

        @Override
        public void run() {
            int round = 0;
            try {
                while (!stop) {
                    for (Shared x : all) {
                        if (x.ready) {
                            x.ready = false;
                            add(round++ + x.item);
                        }
                    }
                    pause();
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    /** Polls rarely, and fails for some work. */
    public static class Failing extends MapFromGetter {
        @Override
        void pause() throws InterruptedException {
            Thread.sleep(700);
        }

        @Override
        void add(String s) {
            if (s.endsWith("bad")) {
                throw new IllegalStateException("cannot do " + s);
            }
            super.add(s);
        }
    }

    /** Two instances. A run must only fork the one whose variable it has changed. */
    public static class Bystander extends OtherObject {
    }
}

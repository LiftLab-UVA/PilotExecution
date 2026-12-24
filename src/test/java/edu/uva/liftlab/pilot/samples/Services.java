package edu.uva.liftlab.pilot.samples;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

/** Long-running threads that receive work in different ways. None of them is configured. */
public class Services {
    public abstract static class Service extends Thread {
        final List<String> done = new ArrayList<>();
        volatile boolean stop;

        public abstract void put(String s) throws Exception;

        public List<String> results() {
            synchronized (done) {
                return new ArrayList<>(done);
            }
        }

        void add(String s) {
            synchronized (done) {
                done.add(s);
            }
        }

        public void shutdown() {
            stop = true;
            interrupt();
        }
    }

    /** Polls a variable. */
    public static class Polling extends Service {
        volatile String item;

        @Override
        public void put(String s) {
            item = s;
        }

        @Override
        public void run() {
            int round = 0;
            while (!stop) {
                String s = item;
                if (s != null) {
                    item = null;
                    add(round++ + s);
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    /** Takes from a blocking queue. */
    public static class Taking extends Service {
        final BlockingQueue<String> queue = new LinkedBlockingQueue<>();

        @Override
        public void put(String s) throws InterruptedException {
            queue.put(s);
        }

        @Override
        public void run() {
            int round = 0;
            try {
                while (!stop) {
                    add(round++ + queue.take());
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    /** Counts permits. */
    public static class Permits extends Service {
        final Semaphore permits = new Semaphore(0);
        volatile String item;

        @Override
        public void put(String s) {
            item = s;
            permits.release();
        }

        @Override
        public void run() {
            int round = 0;
            try {
                while (!stop) {
                    permits.acquire();
                    add(round++ + item);
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    /** Waits inside a synchronized block, with the monitor of another object held around it. */
    public static class Nested extends Service {
        final Object outer = new Object();
        final Object inner = new Object();
        String item;
        int entered;

        @Override
        public void put(String s) {
            synchronized (inner) {
                item = s;
                inner.notifyAll();
            }
        }

        @Override
        public void run() {
            int round = 0;
            try {
                while (!stop) {
                    synchronized (outer) {
                        entered++;
                        String s;
                        synchronized (inner) {
                            while (item == null) {
                                inner.wait();
                            }
                            s = item;
                            item = null;
                        }
                        add(round++ + s + Thread.holdsLock(outer) + Thread.holdsLock(inner));
                    }
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    // waits of the run itself

    final CountDownLatch ready = new CountDownLatch(2);
    final List<String> parts = new ArrayList<>();

    public Services() {
        parts.add("a");
        parts.add("b");
    }

    public String stages(ExecutorService pool) throws Exception {
        CountDownLatch l = new CountDownLatch(1);
        StringBuffer seen = new StringBuffer();
        CompletableFuture<String> f = CompletableFuture.supplyAsync(() -> "x", pool)
                .thenApplyAsync(s -> s + parts.size(), pool)
                .whenComplete((s, t) -> {
                    parts.add(s);
                    l.countDown();
                });
        seen.append(f.get());
        l.await();
        for (int i = 0; i < 2; i++) {
            pool.execute(ready::countDown);
        }
        ready.await();
        for (Iterator<String> it = parts.iterator(); it.hasNext(); ) {
            if (it.next().equals("a")) {
                it.remove();
            }
        }
        return seen + parts.toString() + ready.getCount();
    }

    // an asynchronous client

    public interface Listener {
        void onContent(String s);

        void onComplete();
    }

    /** Calls the listener on a thread of production, like an asynchronous client. */
    public static void request(Consumer<Runnable> io, Listener l) {
        io.accept(() -> {
            l.onContent("content");
            l.onComplete();
        });
    }

    String answer = "";

    public void ask(Consumer<Runnable> io) {
        request(io, new Listener() {
            @Override
            public void onContent(String s) {
                answer += s;
            }

            @Override
            public void onComplete() {
                answer += "!";
            }
        });
    }

    public String answer() {
        return answer;
    }
}

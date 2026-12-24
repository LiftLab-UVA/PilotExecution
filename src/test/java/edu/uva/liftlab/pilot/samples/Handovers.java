package edu.uva.liftlab.pilot.samples;

import org.pilot.PilotUtil;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.*;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Different ways to hand a job to another thread. The threads and pools exist before a run starts.
 * A job records the run in which it is executed.
 */
public class Handovers {
    private interface Way {
        void give(Runnable job) throws Exception;
    }

    private static class Job extends RecursiveTask<Integer> {
        private final Runnable job;

        Job(Runnable job) {
            this.job = job;
        }

        @Override
        protected Integer compute() {
            job.run();
            return 1;
        }
    }

    private static class Worker extends Thread {
        private final Runnable job;

        Worker(Runnable job) {
            this.job = job;
        }

        @Override
        public void run() {
            job.run();
        }
    }

    private static class Delay implements Delayed {
        final Runnable job;

        Delay(Runnable job) {
            this.job = job;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return 0;
        }

        @Override
        public int compareTo(Delayed o) {
            return 0;
        }
    }

    private final List<Integer> runs = new CopyOnWriteArrayList<>();
    private final Map<String, Way> ways = new LinkedHashMap<>();
    private final ExecutorService pool = Executors.newFixedThreadPool(2, Handovers::daemon);
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1, Handovers::daemon);
    private final ForkJoinPool forkJoin = new ForkJoinPool(2);
    private final Timer timer = new Timer(true);

    private final BlockingQueue<Runnable> blocking = new LinkedBlockingQueue<>();
    private final BlockingQueue<Runnable> polled = new ArrayBlockingQueue<>(5);
    private final SynchronousQueue<Runnable> direct = new SynchronousQueue<>();
    private final TransferQueue<Runnable> transfer = new LinkedTransferQueue<>();
    private final DelayQueue<Delay> delayed = new DelayQueue<>();
    private final Queue<Runnable> concurrent = new ConcurrentLinkedQueue<>();
    private final Object monitor = new Object();
    private Runnable atMonitor;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private Runnable atCondition;
    private final Semaphore permits = new Semaphore(0);
    private volatile Runnable atSemaphore;
    private volatile Runnable parked;
    private volatile Runnable flagged;
    private final Thread parkedThread;

    private static Thread daemon(Runnable r) {
        Thread t = new Thread(r);
        t.setDaemon(true);
        return t;
    }

    private static Thread serve(Callable<Void> loop) {
        Thread t = daemon(new FutureTask<>(loop));
        t.start();
        return t;
    }

    public Handovers() {
        ways.put("thread", job -> new Thread(job).start());
        ways.put("subclass of Thread", job -> new Worker(job).start());
        ways.put("thread of a thread", job -> new Thread(() -> new Thread(job).start()).start());
        ways.put("execute", pool::execute);
        ways.put("submit", pool::submit);
        ways.put("submit a Callable", job -> pool.submit(() -> {
            job.run();
            return 1;
        }).get());
        ways.put("invokeAll", job -> pool.invokeAll(Collections.singleton(Executors.callable(job))));
        ways.put("invokeAny", job -> pool.invokeAny(Collections.singleton(Executors.callable(job))));
        ways.put("task of a task", job -> pool.execute(() -> pool.execute(job)));
        ways.put("schedule", job -> scheduler.schedule(job, 5, TimeUnit.MILLISECONDS));
        ways.put("scheduleAtFixedRate", job -> {
            CountDownLatch done = new CountDownLatch(1);
            ScheduledFuture<?> f = scheduler.scheduleAtFixedRate(() -> {
                if (done.getCount() > 0) {
                    job.run();
                    done.countDown();
                }
            }, 0, 5, TimeUnit.MILLISECONDS);
            done.await();
            f.cancel(false);
        });
        ways.put("CompletionService", job -> {
            CompletionService<Integer> s = new ExecutorCompletionService<>(pool);
            s.submit(job, 1);
            s.take().get();
        });
        ways.put("FutureTask", job -> new Thread(new FutureTask<>(job, 1)).start());
        ways.put("own pool", job -> {
            ExecutorService mine = Executors.newSingleThreadExecutor(Handovers::daemon);
            mine.execute(job);
            mine.shutdown();
        });
        ways.put("runAsync", CompletableFuture::runAsync);
        ways.put("supplyAsync", job -> CompletableFuture.supplyAsync(() -> 1, pool).thenAccept(x -> job.run()));
        ways.put("thenRunAsync", job -> CompletableFuture.completedFuture(1).thenRunAsync(job, pool));
        ways.put("whenComplete", job -> {
            CompletableFuture<Integer> f = new CompletableFuture<>();
            f.whenComplete((x, e) -> job.run());
            pool.execute(() -> f.complete(1));
        });
        ways.put("thenCompose", job -> CompletableFuture.supplyAsync(() -> 1)
                .thenCompose(x -> CompletableFuture.runAsync(job, pool)));
        ways.put("exceptionally", job -> CompletableFuture.supplyAsync(() -> {
            throw new IllegalStateException();
        }, pool).exceptionally(e -> {
            job.run();
            return null;
        }));
        ways.put("allOf", job -> CompletableFuture.allOf(CompletableFuture.runAsync(() -> { }, pool)).thenRun(job));
        ways.put("Timer", job -> timer.schedule(new TimerTask() {
            @Override
            public void run() {
                job.run();
            }
        }, 5));
        ways.put("ForkJoinPool", job -> forkJoin.submit(new Job(job)));
        ways.put("fork", job -> forkJoin.invoke(new Job(() -> new Job(job).fork().join())));
        ways.put("parallel stream", job -> Arrays.asList(1).parallelStream().forEach(x -> job.run()));
        ways.put("callback", job -> pool.execute(() -> after(job)));

        serve(() -> {
            while (true) {
                blocking.take().run();
            }
        });
        ways.put("take", blocking::put);
        serve(() -> {
            while (true) {
                Runnable job = polled.poll(10, TimeUnit.SECONDS);
                if (job != null) {
                    job.run();
                }
            }
        });
        ways.put("poll with a time", polled::offer);
        serve(() -> {
            while (true) {
                direct.take().run();
            }
        });
        ways.put("SynchronousQueue", direct::put);
        serve(() -> {
            while (true) {
                transfer.take().run();
            }
        });
        ways.put("TransferQueue", transfer::add);
        serve(() -> {
            while (true) {
                delayed.take().job.run();
            }
        });
        ways.put("DelayQueue", job -> delayed.put(new Delay(job)));
        serve(() -> {
            while (true) {
                Thread.sleep(20);
                Runnable job = concurrent.poll();
                if (job != null) {
                    job.run();
                }
            }
        });
        ways.put("ConcurrentLinkedQueue", job -> concurrent.add(job));
        serve(() -> {
            while (true) {
                waitAtMonitor().run();
            }
        });
        ways.put("notify", job -> {
            synchronized (monitor) {
                atMonitor = job;
                monitor.notifyAll();
            }
        });
        serve(() -> {
            while (true) {
                waitAtCondition().run();
            }
        });
        ways.put("signal", job -> {
            lock.lock();
            try {
                atCondition = job;
                changed.signal();
            } finally {
                lock.unlock();
            }
        });
        serve(() -> {
            while (true) {
                permits.acquire();
                atSemaphore.run();
            }
        });
        ways.put("release", job -> {
            atSemaphore = job;
            permits.release();
        });
        parkedThread = serve(() -> {
            while (true) {
                waitParked().run();
            }
        });
        ways.put("unpark", job -> {
            parked = job;
            LockSupport.unpark(parkedThread);
        });
        serve(() -> {
            while (true) {
                Thread.sleep(20);
                Runnable job = flagged;
                if (job != null) {
                    flagged = null;
                    job.run();
                }
            }
        });
        ways.put("volatile field", job -> flagged = job);
        ways.put("several in a row", job -> pool.execute(() -> blocking.add(() ->
                CompletableFuture.runAsync(() -> new Thread(job).start(), pool))));
    }

    private static void after(Runnable callback) {
        callback.run();
    }

    private Runnable waitAtMonitor() throws InterruptedException {
        synchronized (monitor) {
            while (atMonitor == null) {
                monitor.wait();
            }
            Runnable job = atMonitor;
            atMonitor = null;
            return job;
        }
    }

    private Runnable waitAtCondition() throws InterruptedException {
        lock.lock();
        try {
            while (atCondition == null) {
                changed.await();
            }
            Runnable job = atCondition;
            atCondition = null;
            return job;
        } finally {
            lock.unlock();
        }
    }

    private Runnable waitParked() {
        while (parked == null) {
            LockSupport.park(this);
        }
        Runnable job = parked;
        parked = null;
        return job;
    }

    public List<String> ways() {
        return new java.util.ArrayList<>(ways.keySet());
    }

    private void record() {
        runs.add(PilotUtil.getPilotID());
    }

    public void give(String way) throws Exception {
        ways.get(way).give(this::record);
    }

    /** The ids of the runs in which the jobs were executed. */
    public List<Integer> results() {
        return runs;
    }
}

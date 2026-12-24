package edu.uva.liftlab.pilot.samples;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** Service threads that hold locks while they wait, and other threads that need these locks. */
public class LockServices {
    public abstract static class Service extends Services.Service {
        final ReentrantLock lock = new ReentrantLock();
        final Condition filled = lock.newCondition();
        final Deque<String> queue = new ArrayDeque<>();

        @Override
        public void put(String s) {
            lock.lock();
            try {
                queue.add(s);
                filled.signal();
            } finally {
                lock.unlock();
            }
        }

        String take() throws InterruptedException {
            lock.lock();
            try {
                while (queue.isEmpty()) {
                    filled.await();
                }
                return queue.poll();
            } finally {
                lock.unlock();
            }
        }

        public boolean isFree() {
            return !lock.isLocked() && !lock.hasQueuedThreads();
        }
    }

    /** Holds the lock twice while it waits. */
    public static class Reentrant extends Service {
        private String takeTwice() throws InterruptedException {
            lock.lock();
            try {
                lock.lock();
                try {
                    while (queue.isEmpty()) {
                        filled.await();
                    }
                    return queue.poll() + lock.getHoldCount();
                } finally {
                    lock.unlock();
                }
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void run() {
            try {
                while (!stop) {
                    String s = takeTwice();
                    add(s + lock.getHoldCount());
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }

    /** Waits for its first item while it holds another lock that the other threads need. */
    public static class OuterLock extends Service {
        final ReentrantLock outer = new ReentrantLock();

        @Override
        public void run() {
            try {
                outer.lock();
                try {
                    add(take() + outer.isHeldByCurrentThread());
                } finally {
                    outer.unlock();
                }
                while (!stop) {
                    add(take() + outer.isHeldByCurrentThread());
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }

        public String useOuter() {
            outer.lock();
            try {
                return "used after " + results();
            } finally {
                outer.unlock();
            }
        }
    }

    /** The same with a monitor. */
    public static class OuterMonitor extends Service {
        final Object outer = new Object();

        @Override
        public void run() {
            try {
                synchronized (outer) {
                    add(take() + Thread.holdsLock(outer));
                }
                while (!stop) {
                    add(take() + Thread.holdsLock(outer));
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }

        public String useOuter() {
            synchronized (outer) {
                return "used after " + results();
            }
        }
    }

    /** The same with a read-write lock, which it has locked twice. */
    public abstract static class OuterReadWriteLock extends Service {
        final ReentrantReadWriteLock outer = new ReentrantReadWriteLock();

        abstract Lock mine();

        @Override
        public void run() {
            try {
                mine().lock();
                try {
                    mine().lock();
                    try {
                        add(take() + (outer.getReadHoldCount() + outer.getWriteHoldCount()));
                    } finally {
                        mine().unlock();
                    }
                    Thread.sleep(50);
                    add("inside");
                } finally {
                    mine().unlock();
                }
                while (!stop) {
                    add(take() + (outer.getReadHoldCount() + outer.getWriteHoldCount()));
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }

        public String useOuter() {
            outer.writeLock().lock();
            try {
                return "used after " + results();
            } finally {
                outer.writeLock().unlock();
            }
        }
    }

    public static class OuterRead extends OuterReadWriteLock {
        @Override
        Lock mine() {
            return outer.readLock();
        }
    }

    public static class OuterWrite extends OuterReadWriteLock {
        @Override
        Lock mine() {
            return outer.writeLock();
        }
    }

    /** Holds the monitor twice while it waits. */
    public static class ReentrantMonitor extends Service {
        final Deque<String> items = new ArrayDeque<>();

        @Override
        public void put(String s) {
            synchronized (items) {
                items.add(s);
                items.notifyAll();
            }
        }

        private String takeInner() throws InterruptedException {
            synchronized (items) {
                while (items.isEmpty()) {
                    items.wait();
                }
                return items.poll();
            }
        }

        @Override
        public void run() {
            try {
                while (!stop) {
                    synchronized (items) {
                        String s = takeInner();
                        add(s + Thread.holdsLock(items)); // still in the synchronized block
                        Thread.sleep(50);
                        add("inside");
                    }
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }

        public String useOuter() {
            synchronized (items) {
                return "used after " + results();
            }
        }
    }

    /** Increments a counter slowly under the lock, without atomic operations. */
    public static class Counting extends Service {
        int count;

        public void increment() throws InterruptedException {
            lock.lock();
            try {
                int before = count;
                Thread.sleep(1);
                count = before + 1;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void run() {
            try {
                while (!stop) {
                    String s = take();
                    for (int i = 0; i < 100; i++) {
                        increment();
                    }
                    add(s);
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }

        public int count() {
            lock.lock();
            try {
                return count;
            } finally {
                lock.unlock();
            }
        }
    }

    /** Stays in the critical section for a long time. */
    public static class Slow extends Service {
        @Override
        public void run() {
            try {
                while (!stop) {
                    String s = take();
                    lock.lock();
                    try {
                        add("begin " + s);
                        Thread.sleep(500);
                        add("end " + s);
                    } finally {
                        lock.unlock();
                    }
                }
            } catch (InterruptedException e) {
                // shutdown
            }
        }
    }
}

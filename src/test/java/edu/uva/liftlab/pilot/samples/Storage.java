package edu.uva.liftlab.pilot.samples;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import java.util.zip.CRC32;
import java.util.zip.CheckedOutputStream;

/** State that lives in library objects: streams, channels, buffers, futures and captured variables. */
public class Storage {
    /** Its state is in a field of the JDK class that it extends. */
    static class Counting extends FilterOutputStream {
        long written;

        Counting(OutputStream out) {
            super(out);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            written += len;
        }
    }

    final Counting out;
    final CRC32 crc = new CRC32();
    final FileChannel channel;
    final Deque<ByteBuffer> blocks = new ArrayDeque<>();
    final byte[] bytes = new byte[8];
    final ByteBuffer view = ByteBuffer.wrap(bytes);
    final CompletableFuture<String> merged = new CompletableFuture<>();
    final AtomicInteger pending = new AtomicInteger();
    final IntSupplier add = capture(pending);

    public Storage(File f, File g) throws IOException {
        out = new Counting(new CheckedOutputStream(new BufferedOutputStream(new FileOutputStream(f)), crc));
        channel = FileChannel.open(g.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        blocks.add(ByteBuffer.allocate(8));
    }

    private static IntSupplier capture(AtomicInteger n) {
        return n::incrementAndGet;
    }

    public void write(String s) throws IOException {
        byte[] b = s.getBytes();
        out.write(b, 0, b.length);
        channel.write(ByteBuffer.wrap(b));
        blocks.peek().put(b[0]);
        bytes[0] = b[0];
        add.getAsInt();
    }

    public void close() throws IOException {
        out.close();
        channel.close();
        merged.complete("closed");
    }

    public String state() {
        return out.written + " " + crc.getValue() + " " + blocks.peek().position() + " " + view.get(0) + " "
                + merged.isDone() + " " + pending.get() + " " + add.getAsInt() + " " + pending.decrementAndGet();
    }

    // simulates the garbage collection of objects of a run

    static final AtomicInteger FINALIZED = new AtomicInteger();

    static class Resource {
        boolean open = true;

        void close() {
            open = false;
        }

        @Override
        protected void finalize() {
            if (open) {
                FINALIZED.incrementAndGet();
            }
        }
    }

    public static void useResource() {
        new Resource().close();
    }

    public static int finalized() {
        return FINALIZED.get();
    }

    // configured fields and methods

    /** Memory that must not be released while it is read. */
    final AtomicInteger released = new AtomicInteger();

    void release() {
        released.incrementAndGet();
    }

    final Set<String> running = new HashSet<>();

    public int startWork(String s) {
        running.add(s);
        return running.size();
    }

    /** Two objects that are only consistent if a run copies them at the same time. */
    static class Log {
        long end;
        final List<String> records = new ArrayList<>();
    }

    final Log log = new Log();

    public void append(String s) {
        synchronized (log) {
            log.records.add(s);
            log.end++;
        }
    }

    /** Reads the log in its constructor. */
    static class Reader {
        final long end;

        Reader(Log log, Runnable reading) {
            synchronized (log) {
                end = log.end;
                reading.run();
            }
        }
    }

    public long read(Runnable reading) {
        return new Reader(log, reading).end;
    }

    public long logEnd() {
        synchronized (log) {
            return log.end;
        }
    }

    public int logSize() {
        synchronized (log) {
            return log.records.size();
        }
    }
}

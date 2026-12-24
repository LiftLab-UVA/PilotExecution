package edu.uva.liftlab.pilot.samples;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Downloads a file in packets and continues after errors, like a replica of a real system. */
public class Fetcher {
    /** The file on the other machine, and the offsets of the requests that it has received. */
    public static byte[] remote;
    public static int failAt = -1;
    public static final java.util.Queue<String> REQUESTS = new java.util.concurrent.ConcurrentLinkedQueue<>();
    public static final java.util.concurrent.atomic.AtomicInteger PLANS =
            new java.util.concurrent.atomic.AtomicInteger();

    private final String name;
    private int offset;

    public Fetcher(int packet, Map<String, Object> file) {
        name = (String) file.get("name");
    }

    public static String fetch(Object checksum) throws IOException {
        Map<String, Object> file = new HashMap<>();
        file.put("name", "f");
        file.put("checksum", checksum);
        return new Fetcher(3, file).run();
    }

    private String run() throws IOException {
        StringBuilder s = new StringBuilder(name).append(':');
        while (true) {
            try (InputStream in = open()) {
                for (int b; (b = in.read()) >= 0; offset++) {
                    s.append((char) b);
                }
                if (offset == remote.length) {
                    return s.toString();
                }
            } catch (IllegalStateException e) {
                failAt = -1;
            }
        }
    }

    /** Stores the file, by a FileOutputStream or by Files; returns the class of the stream. */
    static String store(java.io.File dir, boolean plain) throws IOException {
        dir.mkdirs();
        java.io.File f = new java.io.File(dir, "stored");
        try (java.io.OutputStream out = plain ? new java.io.FileOutputStream(f)
                : java.nio.file.Files.newOutputStream(f.toPath())) {
            for (int i = 0; i < remote.length; i += 1000) {
                out.write(remote, i, Math.min(1000, remote.length - i));
            }
            return out.getClass().getSimpleName();
        }
    }

    /** An inner class, whose constructor has a hidden argument. */
    class Range {
        private final int length;

        Range(String unit, Map<String, Object> file, int length) {
            this.length = length;
        }

        InputStream read() {
            REQUESTS.add("range");
            return new ByteArrayInputStream(remote, offset, length);
        }
    }

    static int range(Object checksum) throws IOException {
        Map<String, Object> file = new HashMap<>();
        file.put("name", "r");
        file.put("checksum", checksum);
        try (InputStream in = new Fetcher(3, file).new Range("bytes", file, 1).read()) {
            return in.read();
        }
    }

    private BufferedInputStream open() {
        REQUESTS.add(String.valueOf(offset));
        int end = failAt;
        return new BufferedInputStream(new ByteArrayInputStream(remote, offset, remote.length - offset) {
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                if (end >= 0 && pos >= end) {
                    throw new IllegalStateException("connection reset");
                }
                return super.read(b, off, end >= 0 ? Math.min(len, end - pos) : len);
            }
        });
    }

    static long plan(int nodes, List<String> racks) {
        PLANS.incrementAndGet();
        return nodes * 100L + racks.size();
    }

    static ArrayList<String> names(String prefix) {
        PLANS.incrementAndGet();
        ArrayList<String> l = new ArrayList<>();
        l.add(prefix + 1);
        return l;
    }

    /** Receives a file with a method that fills it completely. */
    static class Download {
        private final Object checksum;
        private final java.io.OutputStream out;
        private long done;
        private String last;

        Download(java.io.File f, Object checksum) throws IOException {
            this.checksum = checksum;
            out = new java.io.BufferedOutputStream(java.nio.file.Files.newOutputStream(f.toPath()));
        }

        int receive(InputStream in) throws IOException {
            REQUESTS.add("receive");
            byte[] b = new byte[1000];
            for (int n; (n = in.read(b)) > 0; done += n) {
                out.write(b, 0, n);
            }
            last = "received";
            return 7;
        }
    }

    /** @param footer what the caller adds to the file */
    static String download(java.io.File dir, Object checksum, String footer) throws IOException {
        dir.mkdirs();
        Download d = new Download(new java.io.File(dir, "received"), checksum);
        int result = d.receive(new ByteArrayInputStream(remote));
        d.out.write(footer.getBytes());
        d.out.close();
        return result + " " + d.done + " " + d.last;
    }
}

package com.vitalink.printer.client;

import java.io.InterruptedIOException;
import java.lang.management.ManagementFactory;
import java.util.concurrent.Semaphore;
import java.util.function.LongSupplier;

/** Keep the large, short-lived parts of file and network decoding from overlapping. Workers only. */
public final class ClientDecode {
    private static final Semaphore SLOT = new Semaphore(1, true);
    private static volatile boolean low;
    private static final LongSupplier COMMIT = commitReader();
    private static volatile long nextSample = System.nanoTime();
    private static volatile boolean commitLow;

    private ClientDecode() {}

    /** A soft backoff for optional work. Hard limits are independent of the VM's GC timing. */
    public static boolean lowMemory() {
        Runtime runtime = Runtime.getRuntime();
        long max = runtime.maxMemory();
        long available = max - runtime.totalMemory() + runtime.freeMemory();
        low = underPressure(available, max, low);
        long now = System.nanoTime();
        if (COMMIT != null && now - nextSample >= 0) {
            nextSample = now + 1_000_000_000L;
            commitLow = commitPressure(COMMIT.getAsLong(), commitLow);
        }
        return low || commitLow;
    }

    // HotSpot on Windows reports GlobalMemoryStatusEx's available commit here.
    // On other platforms this is swap space and can legitimately stay at zero.
    private static LongSupplier commitReader() {
        try {
            if (System.getProperty("os.name", "").startsWith("Windows")
                    && ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os)
                return os::getFreeSwapSpaceSize;
        } catch (SecurityException | LinkageError ignored) {
            // Minimal runtimes may not include jdk.management.
        }
        return null;
    }

    static boolean commitPressure(long available, boolean previous) {
        return available >= 0 && available < ((previous ? 1536L : 1024L) << 20);
    }

    static boolean underPressure(long available, long max, boolean previous) {
        long threshold = Math.min(256L << 20, max / 10);
        return available < (previous ? threshold + threshold / 2 : threshold);
    }

    public static Permit acquire() throws InterruptedIOException {
        try {
            SLOT.acquire();
            return new Permit();
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Blueprint decoding cancelled");
        }
    }

    public static final class Permit implements AutoCloseable {
        private boolean released;
        private Permit() {}

        @Override public void close() {
            if (!released) {
                released = true;
                SLOT.release();
            }
        }
    }
}

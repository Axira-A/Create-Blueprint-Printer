package com.vitalink.printer;

import java.io.IOException;

/**
 * One contiguous upload, with a shared budget across players. Reservations stay
 * live through decoding, so the pending work queue also counts against the cap.
 * Only the server thread changes the pool or the buffer cursor. Workers receive
 * the finished, immutable byte array.
 */
final class UploadBuffer implements AutoCloseable {
    static final class Budget {
        private final long limit;
        private long used;

        Budget(long limit) { this.limit = limit; }
        long used() { return used; }
    }

    private final Budget budget;
    private final String hash;
    private final int chunk;
    private byte[] bytes;
    private int offset;
    private boolean closed;

    UploadBuffer(Budget budget, String hash, int chunk) {
        this.budget = budget;
        this.hash = hash;
        this.chunk = chunk;
    }

    byte[] append(String digest, int length, int position, byte[] part) throws IOException {
        if (closed || !hash.equals(digest) || length <= 0 || length > Blueprint.MAX_BYTES
                || position != offset || offset >= length || bytes != null && bytes.length != length
                || part.length != Math.min(chunk, length - offset)) throw new IOException("Invalid transfer");
        if (bytes == null) {
            if (length > budget.limit - budget.used) throw new IOException("Upload budget full");
            bytes = new byte[length];
            budget.used += length;
        }
        System.arraycopy(part, 0, bytes, offset, part.length);
        offset += part.length;
        return offset == bytes.length ? bytes : null;
    }

    @Override public void close() {
        if (bytes != null) budget.used -= bytes.length;
        bytes = null;
        closed = true;
    }
}

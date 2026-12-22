package io.github.tiger3p.bmo;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Immutable compiled runtime user dictionary (thread-safe, shareable across analyzers).
 * Each attached {@link BmoAnalyzer} retains an internal native reference so closing this object
 * early remains memory-safe, though attaching a closed dictionary to a new analyzer fails.
 */
public final class BmoUserDict implements AutoCloseable {
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private long handle;

    private BmoUserDict(long nativeHandle) {
        this.handle = nativeHandle;
    }

    /**
     * Compiles a user dictionary from a UTF-8 TSV file.
     *
     * @param tsvPath path to UTF-8 TSV file
     * @return compiled immutable {@link BmoUserDict}
     * @throws IOException if the file cannot be read
     */
    public static BmoUserDict fromTsvFile(Path tsvPath) throws IOException {
        Objects.requireNonNull(tsvPath, "tsvPath");
        return fromTsvBytes(Files.readAllBytes(tsvPath));
    }

    /**
     * Compiles a user dictionary from an in-memory TSV string.
     *
     * @param tsvContent UTF-8 TSV content
     * @return compiled immutable {@link BmoUserDict}
     */
    public static BmoUserDict fromTsvString(String tsvContent) {
        Objects.requireNonNull(tsvContent, "tsvContent");
        return fromTsvBytes(tsvContent.getBytes(StandardCharsets.UTF_8));
    }

    private static BmoUserDict fromTsvBytes(byte[] raw) {
        NativeBridge.ensureLoaded();
        long h = NativeBridge.openUserDict(raw);
        if (NativeBridge.isErrorHandle(h)) {
            throw new BmoException((int) h, "Failed to compile user dictionary TSV");
        }
        return new BmoUserDict(h);
    }

    /**
     * Atomically attaches this user dictionary to {@code baseHandle} while holding the read lock
     * so concurrent {@link #close()} cannot release the native handle before {@code incRef()} runs.
     */
    long attachToAnalyzer(long baseHandle) {
        lock.readLock().lock();
        try {
            if (NativeBridge.isErrorHandle(handle)) {
                throw new IllegalStateException("BmoUserDict is already closed");
            }
            return NativeBridge.withUserDict(baseHandle, handle);
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public void close() {
        lock.writeLock().lock();
        try {
            long h = handle;
            if (NativeBridge.isErrorHandle(h)) {
                return;
            }
            handle = 0L;
            NativeBridge.destroyUserDict(h);
        } finally {
            lock.writeLock().unlock();
        }
    }
}

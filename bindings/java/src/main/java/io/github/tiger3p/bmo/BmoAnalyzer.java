package io.github.tiger3p.bmo;

import java.io.IOException;
import java.lang.ref.Reference;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Thread-safe Korean morphological analyzer backed by the native BMO-ko engine.
 *
 * <p>A single {@code BmoAnalyzer} instance is immutable after initialization and can be shared safely
 * across platform threads and Java 21+ virtual threads. Native workspaces are managed via a bounded
 * lock-free pool so virtual-thread workloads never accumulate unbounded off-heap workspaces, and all
 * pooled workspaces are deterministically freed on {@link #close()}.</p>
 */
public final class BmoAnalyzer implements AutoCloseable {
    /**
     * Zero-object-list callback interface for streaming large documents without retaining a full
     * {@code List<BmoToken>} in JVM heap memory.
     */
    @FunctionalInterface
    public interface TokenVisitor {
        void accept(
                String form,
                String pos,
                int byteStart,
                int byteEnd,
                int positionIncrement,
                int positionLength,
                boolean exactOffset,
                boolean typoCorrected);
    }

    private static final int FLAG_EXACT_OFFSET = 1;
    private static final int FLAG_TYPO_CORRECTED = 2;
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final int STREAM_CHUNK_TARGET_BYTES = 256 * 1024;
    private static final int BATCH_PACK_MAX_BYTES = 32 * 1024 * 1024;
    private static final long MAX_NATIVE_INPUT_BYTES = 256L * 1024L * 1024L;
    private static final int DEFAULT_MAX_WORKSPACE_POOL =
            Math.max(8, Runtime.getRuntime().availableProcessors() * 4);

    private final MappedByteBuffer lexMap;
    private final MappedByteBuffer modMap;
    private final long baseHandle;
    private final long activeHandle;
    private final BmoUserDict userDictRef;
    private final ReentrantReadWriteLock lifecycleLock = new ReentrantReadWriteLock();
    private final ConcurrentLinkedQueue<Long> workspacePool = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pooledWorkspaceCount = new AtomicInteger(0);
    private final int maxWorkspacePoolSize = DEFAULT_MAX_WORKSPACE_POOL;
    private volatile boolean closed = false;

    private BmoAnalyzer(
            MappedByteBuffer lexMap,
            MappedByteBuffer modMap,
            long baseHandle,
            long activeHandle,
            BmoUserDict userDictRef) {
        this.lexMap = lexMap;
        this.modMap = modMap;
        this.baseHandle = baseHandle;
        this.activeHandle = activeHandle;
        this.userDictRef = userDictRef;
    }

    /**
     * Opens an analyzer using the bundled {@code bmo-ko-models} classpath resources.
     *
     * @return immutable thread-safe {@link BmoAnalyzer}
     * @throws IOException if bundled model files cannot be located or mapped
     */
    public static BmoAnalyzer open() throws IOException {
        return open(NativeBridge.resolveBundledModelDir(), null);
    }

    /**
     * Opens an analyzer using bundled models and an immutable runtime {@link BmoUserDict}.
     *
     * @param userDict optional user dictionary (may be {@code null})
     * @return immutable thread-safe {@link BmoAnalyzer}
     * @throws IOException if bundled model files cannot be located or mapped
     */
    public static BmoAnalyzer open(BmoUserDict userDict) throws IOException {
        return open(NativeBridge.resolveBundledModelDir(), userDict);
    }

    /**
     * Opens an analyzer from an explicit directory containing {@code bmo_lex.bin} and {@code bmo_model.bin}.
     *
     * @param modelDir directory containing {@code bmo_lex.bin} and {@code bmo_model.bin}
     * @return immutable thread-safe {@link BmoAnalyzer}
     * @throws IOException if model files cannot be opened or mapped
     */
    public static BmoAnalyzer open(Path modelDir) throws IOException {
        return open(modelDir, null);
    }

    /**
     * Opens an analyzer from an explicit model directory with an optional runtime {@link BmoUserDict}.
     *
     * @param modelDir directory containing {@code bmo_lex.bin} and {@code bmo_model.bin}
     * @param userDict optional user dictionary (may be {@code null})
     * @return immutable thread-safe {@link BmoAnalyzer}
     * @throws IOException if model files cannot be opened or mapped
     */
    public static BmoAnalyzer open(Path modelDir, BmoUserDict userDict) throws IOException {
        Objects.requireNonNull(modelDir, "modelDir");
        NativeBridge.ensureLoaded();

        MappedByteBuffer lexBuf = mapReadOnly(modelDir.resolve("bmo_lex.bin"));
        MappedByteBuffer modBuf = mapReadOnly(modelDir.resolve("bmo_model.bin"));

        long base = NativeBridge.openBuffers(lexBuf, modBuf);
        if (NativeBridge.isErrorHandle(base)) {
            throw new BmoException((int) base, "Failed to initialize analyzer from " + modelDir);
        }

        long active = base;
        if (userDict != null) {
            try {
                active = userDict.attachToAnalyzer(base);
                if (NativeBridge.isErrorHandle(active)) {
                    throw new BmoException((int) active, "Failed to attach user dictionary");
                }
            } catch (Throwable t) {
                NativeBridge.destroyAnalyzer(base);
                throw t;
            }
        }
        BmoAnalyzer az = new BmoAnalyzer(lexBuf, modBuf, base, active, userDict);
        Reference.reachabilityFence(lexBuf);
        Reference.reachabilityFence(modBuf);
        return az;
    }

    private static MappedByteBuffer mapReadOnly(Path file) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            if (size <= 0 || size > Integer.MAX_VALUE) {
                throw new IOException("Invalid model file size: " + file + " (" + size + " bytes)");
            }
            return ch.map(FileChannel.MapMode.READ_ONLY, 0, size);
        }
    }

    /**
     * Analyzes UTF-8 text with default options ({@link DecompoundMode#NONE}, {@link TypoMode#NONE}).
     *
     * @param text input text
     * @return immutable list of analyzed tokens
     */
    public List<BmoToken> analyze(String text) {
        return analyze(text, DecompoundMode.NONE, TypoMode.NONE.mask());
    }

    /**
     * Analyzes UTF-8 text with the specified compound noun decompounding mode.
     *
     * @param text       input text
     * @param decompound compound noun decompounding mode
     * @return immutable list of analyzed tokens
     */
    public List<BmoToken> analyze(String text, DecompoundMode decompound) {
        return analyze(text, decompound, TypoMode.NONE.mask());
    }

    /**
     * Analyzes UTF-8 text with the specified decompounding mode and typo recovery preset.
     *
     * @param text       input text
     * @param decompound compound noun decompounding mode
     * @param typo       opt-in runtime typo recovery preset
     * @return immutable list of analyzed tokens
     */
    public List<BmoToken> analyze(String text, DecompoundMode decompound, TypoMode typo) {
        Objects.requireNonNull(typo, "typo");
        return analyze(text, decompound, typo.mask());
    }

    /**
     * Analyzes UTF-8 text with the specified decompounding mode and custom typo bitmask.
     *
     * @param text       input text
     * @param decompound compound noun decompounding mode
     * @param typoMask   bitmask combined from {@link TypoMode} {@code FLAG_*} constants
     * @return immutable list of analyzed tokens
     */
    public List<BmoToken> analyze(String text, DecompoundMode decompound, int typoMask) {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(decompound, "decompound");
        if (typoMask < 0 || typoMask > 0x0F) {
            throw new IllegalArgumentException("Invalid typo bitmask: " + typoMask);
        }
        if (text.isEmpty()) {
            if (closed) {
                throw new IllegalStateException("BmoAnalyzer is already closed");
            }
            return Collections.emptyList();
        }

        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        return analyzeUtf8(utf8, decompound, typoMask);
    }

    /**
     * Analyzes pre-encoded UTF-8 bytes directly without re-encoding a {@link String}.
     *
     * @param utf8       UTF-8 encoded input bytes
     * @param decompound compound noun decompounding mode
     * @param typoMask   bitmask combined from {@link TypoMode} {@code FLAG_*} constants
     * @return immutable list of analyzed tokens
     */
    public List<BmoToken> analyzeUtf8(byte[] utf8, DecompoundMode decompound, int typoMask) {
        Objects.requireNonNull(utf8, "utf8");
        Objects.requireNonNull(decompound, "decompound");
        if (typoMask < 0 || typoMask > 0x0F) {
            throw new IllegalArgumentException("Invalid typo bitmask: " + typoMask);
        }
        if (utf8.length == 0) {
            if (closed) {
                throw new IllegalStateException("BmoAnalyzer is already closed");
            }
            return Collections.emptyList();
        }

        byte[] packet;
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                throw new IllegalStateException("BmoAnalyzer is already closed");
            }
            long ws = borrowWorkspace();
            try {
                packet = NativeBridge.analyze(activeHandle, ws, utf8, decompound.code(), typoMask);
            } finally {
                releaseWorkspace(ws);
            }
        } finally {
            Reference.reachabilityFence(this);
            lifecycleLock.readLock().unlock();
        }
        if (packet == null || packet.length < 8) {
            throw new BmoException(-10, "Native analyze returned an invalid packet");
        }

        int status = readIntLE(packet, 0);
        int count = readIntLE(packet, 4);
        if (status != 0) {
            throw new BmoException(status, "Failed to analyze input text");
        }
        if (count == 0) {
            return Collections.emptyList();
        }

        String[] posNames = NativeBridge.posNames();
        List<BmoToken> out = new ArrayList<>(count);
        decodeTokens(packet, 8, count, 0, posNames, out);
        return Collections.unmodifiableList(out);
    }

    /**
     * Streams tokens from arbitrarily large documents (e.g. 10 MB ~ 200+ MB) in bounded chunks so JVM
     * heap and native buffers stay O(1). Chunks cut on newline boundaries whenever a newline occurs
     * within the 256 KiB window (preserving 0-diff parity with {@link #analyze}), falling back to
     * whitespace or UTF-8 character boundaries otherwise.
     *
     * @param text       input text
     * @param decompound compound noun decompounding mode
     * @param typo       opt-in runtime typo recovery preset
     * @param visitor    callback receiving each token in document order
     */
    public void analyzeStreaming(String text, DecompoundMode decompound, TypoMode typo, TokenVisitor visitor) {
        Objects.requireNonNull(typo, "typo");
        analyzeStreaming(text, decompound, typo.mask(), visitor);
    }

    /**
     * Streams tokens from arbitrarily large documents using a custom typo bitmask.
     */
    public void analyzeStreaming(String text, DecompoundMode decompound, int typoMask, TokenVisitor visitor) {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(decompound, "decompound");
        Objects.requireNonNull(visitor, "visitor");
        if (typoMask < 0 || typoMask > 0x0F) {
            throw new IllegalArgumentException("Invalid typo bitmask: " + typoMask);
        }
        if (text.isEmpty()) {
            if (closed) {
                throw new IllegalStateException("BmoAnalyzer is already closed");
            }
            return;
        }

        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        String[] posNames = NativeBridge.posNames();

        int start = 0;
        int total = utf8.length;
        while (start < total) {
            int end = findStreamChunkEnd(utf8, start, total);
            byte[] chunk = (start == 0 && end == total) ? utf8 : java.util.Arrays.copyOfRange(utf8, start, end);
            byte[] packet;
            lifecycleLock.readLock().lock();
            try {
                if (closed) {
                    throw new IllegalStateException("BmoAnalyzer is already closed");
                }
                long ws = borrowWorkspace();
                try {
                    packet = NativeBridge.analyze(activeHandle, ws, chunk, decompound.code(), typoMask);
                } finally {
                    releaseWorkspace(ws);
                }
            } finally {
                Reference.reachabilityFence(this);
                lifecycleLock.readLock().unlock();
            }
            if (packet == null || packet.length < 8) {
                throw new BmoException(-10, "Native analyze returned an invalid packet");
            }
            int status = readIntLE(packet, 0);
            int count = readIntLE(packet, 4);
            if (status != 0) {
                throw new BmoException(status, "Failed to analyze input chunk");
            }
            if (count > 0) {
                // Invoke user callback strictly outside `lifecycleLock` so calling `close()`
                // inside `visitor` cannot deadlock.
                visitTokens(packet, 8, count, start, posNames, visitor);
            }
            start = end;
        }
    }

    /**
     * Analyzes a batch of texts in a single JNI round-trip (per 32 MiB chunk) while holding a single
     * pooled workspace and read lock, eliminating per-sentence JNI and synchronization overhead.
     *
     * @param texts      input texts
     * @param decompound compound noun decompounding mode
     * @param typo       opt-in runtime typo recovery preset
     * @return list of token lists matching {@code texts}
     */
    public List<List<BmoToken>> analyzeBatch(List<String> texts, DecompoundMode decompound, TypoMode typo) {
        Objects.requireNonNull(texts, "texts");
        Objects.requireNonNull(decompound, "decompound");
        Objects.requireNonNull(typo, "typo");
        return analyzeBatch(texts, decompound, typo.mask());
    }

    /**
     * Analyzes a batch of texts in a single JNI round-trip using a custom typo bitmask.
     */
    public List<List<BmoToken>> analyzeBatch(List<String> texts, DecompoundMode decompound, int typoMask) {
        Objects.requireNonNull(texts, "texts");
        Objects.requireNonNull(decompound, "decompound");
        if (typoMask < 0 || typoMask > 0x0F) {
            throw new IllegalArgumentException("Invalid typo bitmask: " + typoMask);
        }
        if (closed) {
            throw new IllegalStateException("BmoAnalyzer is already closed");
        }
        int n = texts.size();
        if (n == 0) {
            return Collections.emptyList();
        }

        byte[][] encoded = new byte[n][];
        for (int i = 0; i < n; i++) {
            String s = Objects.requireNonNull(texts.get(i), "texts[" + i + "]");
            encoded[i] = s.isEmpty() ? EMPTY_BYTES : s.getBytes(StandardCharsets.UTF_8);
        }

        String[] posNames = NativeBridge.posNames();
        List<List<BmoToken>> out = new ArrayList<>(n);

        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                throw new IllegalStateException("BmoAnalyzer is already closed");
            }
            long ws = borrowWorkspace();
            try {
                int idx = 0;
                while (idx < n) {
                    if ((long) encoded[idx].length > MAX_NATIVE_INPUT_BYTES) {
                        throw new BmoException(-9, "Input exceeds 256 MiB limit");
                    }
                    if (4L + encoded[idx].length > MAX_NATIVE_INPUT_BYTES) {
                        byte[] singlePkt = NativeBridge.analyze(
                                activeHandle, ws, encoded[idx], decompound.code(), typoMask);
                        if (singlePkt == null || singlePkt.length < 8) {
                            throw new BmoException(-10, "Native analyze returned an invalid packet");
                        }
                        int status = readIntLE(singlePkt, 0);
                        int tokCount = readIntLE(singlePkt, 4);
                        if (status != 0) {
                            throw new BmoException(status, "Failed to analyze batch element");
                        }
                        if (tokCount == 0) {
                            out.add(Collections.emptyList());
                        } else {
                            List<BmoToken> docToks = new ArrayList<>(tokCount);
                            decodeTokens(singlePkt, 8, tokCount, 0, posNames, docToks);
                            out.add(Collections.unmodifiableList(docToks));
                        }
                        idx++;
                        continue;
                    }
                    int batchStart = idx;
                    long packSizeLong = 0;
                    while (idx < n) {
                        long entrySize = 4L + encoded[idx].length;
                        if (entrySize > MAX_NATIVE_INPUT_BYTES) {
                            break;
                        }
                        if (idx > batchStart && packSizeLong + entrySize > BATCH_PACK_MAX_BYTES) {
                            break;
                        }
                        packSizeLong += entrySize;
                        idx++;
                    }
                    int batchCount = idx - batchStart;
                    byte[] packed = new byte[(int) packSizeLong];
                    int off = 0;
                    for (int k = batchStart; k < idx; k++) {
                        byte[] b = encoded[k];
                        writeIntLE(packed, off, b.length);
                        off += 4;
                        if (b.length > 0) {
                            System.arraycopy(b, 0, packed, off, b.length);
                            off += b.length;
                        }
                    }

                    byte[] packet = NativeBridge.analyzeBatch(activeHandle, ws, packed, batchCount, decompound.code(), typoMask);
                    if (packet == null || packet.length < 8) {
                        throw new BmoException(-10, "Native analyzeBatch returned an invalid packet");
                    }
                    int status = readIntLE(packet, 0);
                    int returnedDocs = readIntLE(packet, 4);
                    if (status != 0 || returnedDocs != batchCount) {
                        throw new BmoException(status != 0 ? status : -10, "Failed to analyze batch");
                    }

                    int pos = 8;
                    for (int k = 0; k < returnedDocs; k++) {
                        int tokCount = readIntLE(packet, pos);
                        pos += 4;
                        if (tokCount == 0) {
                            out.add(Collections.emptyList());
                        } else {
                            List<BmoToken> docToks = new ArrayList<>(tokCount);
                            pos = decodeTokens(packet, pos, tokCount, 0, posNames, docToks);
                            out.add(Collections.unmodifiableList(docToks));
                        }
                    }
                }
            } finally {
                releaseWorkspace(ws);
            }
        } finally {
            Reference.reachabilityFence(this);
            lifecycleLock.readLock().unlock();
        }
        return out;
    }

    private static int findStreamChunkEnd(byte[] utf8, int start, int total) {
        if (total - start <= STREAM_CHUNK_TARGET_BYTES) {
            return total;
        }
        int limit = Math.min(total, start + STREAM_CHUNK_TARGET_BYTES);
        // Prefer cutting right after the latest newline inside the window so chunk boundaries match core 100%.
        for (int i = limit - 1; i >= start; i--) {
            if (utf8[i] == '\n') {
                return i + 1;
            }
        }
        // Fallback: latest ASCII whitespace inside the window.
        for (int i = limit - 1; i >= start; i--) {
            byte b = utf8[i];
            if (b == ' ' || b == '\t' || b == '\r') {
                return i + 1;
            }
        }
        // Fallback: back up to a valid UTF-8 leading byte boundary.
        int end = limit;
        while (end > start && end < total && (utf8[end] & 0xC0) == 0x80) {
            end--;
        }
        return (end > start) ? end : limit;
    }

    private static int decodeTokens(
            byte[] packet,
            int off,
            int count,
            int byteOffsetBase,
            String[] posNames,
            List<BmoToken> out) {
        for (int i = 0; i < count; i++) {
            int formLen = readIntLE(packet, off);
            int byteStart = readIntLE(packet, off + 4) + byteOffsetBase;
            int byteEnd = readIntLE(packet, off + 8) + byteOffsetBase;
            int posInc = readUShortLE(packet, off + 12);
            int posLen = readUShortLE(packet, off + 14);
            int posId = packet[off + 16] & 0xFF;
            int flags = packet[off + 17] & 0xFF;
            off += 20;
            String form = new String(packet, off, formLen, StandardCharsets.UTF_8);
            off += formLen;

            String pos = (posId < posNames.length) ? posNames[posId] : "UNK";
            out.add(new BmoToken(
                    form,
                    pos,
                    byteStart,
                    byteEnd,
                    posInc,
                    posLen,
                    (flags & FLAG_EXACT_OFFSET) != 0,
                    (flags & FLAG_TYPO_CORRECTED) != 0));
        }
        return off;
    }

    private static int visitTokens(
            byte[] packet,
            int off,
            int count,
            int byteOffsetBase,
            String[] posNames,
            TokenVisitor visitor) {
        for (int i = 0; i < count; i++) {
            int formLen = readIntLE(packet, off);
            int byteStart = readIntLE(packet, off + 4) + byteOffsetBase;
            int byteEnd = readIntLE(packet, off + 8) + byteOffsetBase;
            int posInc = readUShortLE(packet, off + 12);
            int posLen = readUShortLE(packet, off + 14);
            int posId = packet[off + 16] & 0xFF;
            int flags = packet[off + 17] & 0xFF;
            off += 20;
            String form = new String(packet, off, formLen, StandardCharsets.UTF_8);
            off += formLen;

            String pos = (posId < posNames.length) ? posNames[posId] : "UNK";
            visitor.accept(
                    form,
                    pos,
                    byteStart,
                    byteEnd,
                    posInc,
                    posLen,
                    (flags & FLAG_EXACT_OFFSET) != 0,
                    (flags & FLAG_TYPO_CORRECTED) != 0);
        }
        return off;
    }

    private static int readIntLE(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static int readUShortLE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static void writeIntLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private long borrowWorkspace() {
        Long cached = workspacePool.poll();
        if (cached != null) {
            pooledWorkspaceCount.decrementAndGet();
            return cached;
        }
        long h = NativeBridge.createWorkspace();
        if (NativeBridge.isErrorHandle(h)) {
            throw new BmoException((int) h, "Failed to allocate native workspace");
        }
        return h;
    }

    private void releaseWorkspace(long ws) {
        if (NativeBridge.isErrorHandle(ws)) {
            return;
        }
        if (closed) {
            NativeBridge.destroyWorkspace(ws);
            return;
        }
        if (pooledWorkspaceCount.incrementAndGet() <= maxWorkspacePoolSize) {
            try {
                workspacePool.offer(ws);
            } catch (Throwable t) {
                pooledWorkspaceCount.decrementAndGet();
                NativeBridge.destroyWorkspace(ws);
                throw t;
            }
        } else {
            pooledWorkspaceCount.decrementAndGet();
            NativeBridge.destroyWorkspace(ws);
        }
    }

    private void drainWorkspacePool() {
        Long h;
        while ((h = workspacePool.poll()) != null) {
            pooledWorkspaceCount.decrementAndGet();
            if (!NativeBridge.isErrorHandle(h)) {
                NativeBridge.destroyWorkspace(h);
            }
        }
    }

    int pooledWorkspaceCount() {
        return pooledWorkspaceCount.get();
    }

    int maxWorkspacePoolSize() {
        return maxWorkspacePoolSize;
    }

    @Override
    public void close() {
        lifecycleLock.writeLock().lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            drainWorkspacePool();
            if (activeHandle != baseHandle && !NativeBridge.isErrorHandle(activeHandle)) {
                NativeBridge.destroyAnalyzer(activeHandle);
            }
            if (!NativeBridge.isErrorHandle(baseHandle)) {
                NativeBridge.destroyAnalyzer(baseHandle);
            }
        } finally {
            Reference.reachabilityFence(this);
            lifecycleLock.writeLock().unlock();
        }
    }
}

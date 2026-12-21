package io.github.tiger3p.bmo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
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
    private static final int FLAG_EXACT_OFFSET = 1;
    private static final int FLAG_TYPO_CORRECTED = 2;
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
        if (base <= 0) {
            throw new BmoException((int) base, "Failed to initialize analyzer from " + modelDir);
        }

        long active = base;
        if (userDict != null) {
            active = NativeBridge.withUserDict(base, userDict.nativeHandle());
            if (active <= 0) {
                NativeBridge.destroyAnalyzer(base);
                throw new BmoException((int) active, "Failed to attach user dictionary");
            }
        }
        return new BmoAnalyzer(lexBuf, modBuf, base, active, userDict);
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
            lifecycleLock.readLock().unlock();
        }
        if (packet == null || packet.length < 8) {
            throw new BmoException(-10, "Native analyze returned an invalid packet");
        }

        ByteBuffer bb = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        int status = bb.getInt();
        int count = bb.getInt();
        if (status != 0) {
            throw new BmoException(status, "Failed to analyze input text");
        }
        if (count == 0) {
            return Collections.emptyList();
        }

        String[] posNames = NativeBridge.posNames();
        List<BmoToken> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int formLen = bb.getInt();
            int byteStart = bb.getInt();
            int byteEnd = bb.getInt();
            int posInc = Short.toUnsignedInt(bb.getShort());
            int posLen = Short.toUnsignedInt(bb.getShort());
            int posId = Byte.toUnsignedInt(bb.get());
            int flags = Byte.toUnsignedInt(bb.get());
            bb.getShort(); // reserved pad
            int formOff = bb.position();
            String form = new String(packet, formOff, formLen, StandardCharsets.UTF_8);
            bb.position(formOff + formLen);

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
        return Collections.unmodifiableList(out);
    }

    /**
     * Analyzes a batch of texts sequentially using the calling thread's reusable workspace.
     *
     * @param texts      input texts
     * @param decompound compound noun decompounding mode
     * @param typo       opt-in runtime typo recovery preset
     * @return list of token lists matching {@code texts}
     */
    public List<List<BmoToken>> analyzeBatch(List<String> texts, DecompoundMode decompound, TypoMode typo) {
        Objects.requireNonNull(texts, "texts");
        List<List<BmoToken>> out = new ArrayList<>(texts.size());
        for (String t : texts) {
            out.add(analyze(t, decompound, typo));
        }
        return out;
    }

    private long borrowWorkspace() {
        Long cached = workspacePool.poll();
        if (cached != null) {
            pooledWorkspaceCount.decrementAndGet();
            return cached;
        }
        long h = NativeBridge.createWorkspace();
        if (h <= 0) {
            throw new BmoException((int) h, "Failed to allocate native workspace");
        }
        return h;
    }

    private void releaseWorkspace(long ws) {
        if (ws <= 0) {
            return;
        }
        if (closed) {
            NativeBridge.destroyWorkspace(ws);
            return;
        }
        if (pooledWorkspaceCount.incrementAndGet() <= maxWorkspacePoolSize) {
            workspacePool.offer(ws);
        } else {
            pooledWorkspaceCount.decrementAndGet();
            NativeBridge.destroyWorkspace(ws);
        }
    }

    private void drainWorkspacePool() {
        Long h;
        while ((h = workspacePool.poll()) != null) {
            pooledWorkspaceCount.decrementAndGet();
            if (h > 0) {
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
            if (activeHandle != baseHandle && activeHandle > 0) {
                NativeBridge.destroyAnalyzer(activeHandle);
            }
            if (baseHandle > 0) {
                NativeBridge.destroyAnalyzer(baseHandle);
            }
        } finally {
            lifecycleLock.writeLock().unlock();
        }
    }
}

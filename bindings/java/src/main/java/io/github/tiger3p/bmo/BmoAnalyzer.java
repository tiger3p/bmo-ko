package io.github.tiger3p.bmo;

import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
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
    private static final int STREAM_CHUNK_TARGET_CHARS = 85 * 1024; // <= 255 KiB in worst-case 3B/char UTF-8
    private static final int BATCH_PACK_MAX_BYTES = 32 * 1024 * 1024;
    private static final int BATCH_PACK_INIT_BYTES = 16 * 1024;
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
     * Streams tokens from large in-memory strings in bounded ~256 KiB UTF-8 chunks without allocating
     * a full-document {@code byte[]} copy or a full {@code List<BmoToken>}, keeping additional JVM heap
     * and native workspace memory O(1). Chunks cut on newline boundaries whenever a newline occurs
     * within the window (preserving 0-diff parity with {@link #analyze}), falling back to whitespace or
     * UTF-16 surrogate-safe boundaries otherwise.
     *
     * <p>For documents that do not even fit in memory as a {@link String}, use
     * {@link #analyzeStreaming(InputStream, DecompoundMode, TypoMode, TokenVisitor)}.</p>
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
     * Streams tokens from large in-memory strings using a custom typo bitmask with O(1) extra memory.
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

        String[] posNames = NativeBridge.posNames();
        CharsetEncoder encoder = newUtf8Encoder();
        int initScratch = (int) Math.min(STREAM_CHUNK_TARGET_BYTES, Math.max(256L, (long) text.length() * 3L));
        byte[] scratch = new byte[initScratch];

        int cStart = 0;
        int totalChars = text.length();
        int byteOffsetBase = 0;
        while (cStart < totalChars) {
            int cEnd = findStreamCharChunkEnd(text, cStart, totalChars);
            byte[] chunk = encodeCharSlice(encoder, text, cStart, cEnd, scratch);
            int chunkLen = chunk.length;
            if (chunkLen > scratch.length && chunkLen <= STREAM_CHUNK_TARGET_BYTES) {
                scratch = new byte[chunkLen];
            }
            analyzeChunkAndVisit(chunk, byteOffsetBase, decompound.code(), typoMask, posNames, visitor);
            byteOffsetBase += chunkLen;
            cStart = cEnd;
        }
    }

    /**
     * Streams tokens directly from a UTF-8 {@link InputStream} in bounded 256 KiB chunks so even
     * multi-hundred-megabyte files can be analyzed with true O(1) JVM heap and native memory.
     * Byte offsets passed to {@code visitor} are cumulative UTF-8 offsets within the {@code int} range.
     *
     * @param utf8In     UTF-8 input stream (caller retains close responsibility)
     * @param decompound compound noun decompounding mode
     * @param typo       opt-in runtime typo recovery preset
     * @param visitor    callback receiving each token in stream order
     * @throws IOException if reading from {@code utf8In} fails
     */
    public void analyzeStreaming(InputStream utf8In, DecompoundMode decompound, TypoMode typo, TokenVisitor visitor)
            throws IOException {
        Objects.requireNonNull(typo, "typo");
        analyzeStreaming(utf8In, decompound, typo.mask(), visitor);
    }

    /**
     * Streams tokens directly from a UTF-8 {@link InputStream} using a custom typo bitmask.
     */
    public void analyzeStreaming(InputStream utf8In, DecompoundMode decompound, int typoMask, TokenVisitor visitor)
            throws IOException {
        Objects.requireNonNull(utf8In, "utf8In");
        Objects.requireNonNull(decompound, "decompound");
        Objects.requireNonNull(visitor, "visitor");
        if (typoMask < 0 || typoMask > 0x0F) {
            throw new IllegalArgumentException("Invalid typo bitmask: " + typoMask);
        }
        if (closed) {
            throw new IllegalStateException("BmoAnalyzer is already closed");
        }

        String[] posNames = NativeBridge.posNames();
        byte[] buf = new byte[STREAM_CHUNK_TARGET_BYTES];
        int buffered = 0;
        int byteOffsetBase = 0;
        boolean eof = false;

        while (true) {
            while (!eof && buffered < buf.length) {
                int r = utf8In.read(buf, buffered, buf.length - buffered);
                if (r < 0) {
                    eof = true;
                } else if (r > 0) {
                    buffered += r;
                }
            }
            if (buffered == 0) {
                break;
            }
            int cut = eof ? buffered : findStreamBufferCut(buf, buffered);
            byte[] chunk = (cut == buf.length) ? buf : java.util.Arrays.copyOf(buf, cut);
            analyzeChunkAndVisit(chunk, byteOffsetBase, decompound.code(), typoMask, posNames, visitor);
            byteOffsetBase += cut;
            int rem = buffered - cut;
            if (rem > 0) {
                System.arraycopy(buf, cut, buf, 0, rem);
            }
            buffered = rem;
        }
    }

    private void analyzeChunkAndVisit(
            byte[] chunk,
            int byteOffsetBase,
            int decompoundCode,
            int typoMask,
            String[] posNames,
            TokenVisitor visitor) {
        byte[] packet;
        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                throw new IllegalStateException("BmoAnalyzer is already closed");
            }
            long ws = borrowWorkspace();
            try {
                packet = NativeBridge.analyze(activeHandle, ws, chunk, decompoundCode, typoMask);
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
            visitTokens(packet, 8, count, byteOffsetBase, posNames, visitor);
        }
    }

    /**
     * Analyzes a batch of texts in single-pass 32 MiB JNI chunks while holding a single pooled
     * workspace and read lock. Strings are UTF-8 encoded directly into the chunk packing buffer via
     * {@link CharsetEncoder} without allocating an intermediate {@code byte[][]} array for the full batch.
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
     * Analyzes a batch of texts in single-pass 32 MiB JNI chunks using a custom typo bitmask.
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
        // Validate non-null entries up front so contract errors report deterministically before native work.
        for (int i = 0; i < n; i++) {
            Objects.requireNonNull(texts.get(i), "texts[" + i + "]");
        }

        String[] posNames = NativeBridge.posNames();
        List<List<BmoToken>> out = new ArrayList<>(n);
        CharsetEncoder encoder = newUtf8Encoder();
        int initPack = (int) Math.min(BATCH_PACK_MAX_BYTES, Math.max(BATCH_PACK_INIT_BYTES, (long) n * 96L));
        byte[] packBuf = new byte[initPack];

        lifecycleLock.readLock().lock();
        try {
            if (closed) {
                throw new IllegalStateException("BmoAnalyzer is already closed");
            }
            long ws = borrowWorkspace();
            try {
                int idx = 0;
                while (idx < n) {
                    int packOff = 0;
                    int batchCount = 0;
                    while (idx < n) {
                        String s = texts.get(idx);
                        if (s.isEmpty()) {
                            if (packOff + 4 > packBuf.length) {
                                if (packOff + 4 <= BATCH_PACK_MAX_BYTES) {
                                    packBuf = growPackBuf(packBuf, packOff + 4);
                                } else {
                                    break;
                                }
                            }
                            writeIntLE(packBuf, packOff, 0);
                            packOff += 4;
                            batchCount++;
                            idx++;
                            continue;
                        }

                        // Reserve 4-byte length prefix, then encode UTF-8 directly into `packBuf` (single copy).
                        long worstEntryBytes = 4L + (long) s.length() * 3L;
                        if (batchCount == 0 && worstEntryBytes > BATCH_PACK_MAX_BYTES) {
                            byte[] singleUtf8 = s.getBytes(StandardCharsets.UTF_8);
                            if ((long) singleUtf8.length > MAX_NATIVE_INPUT_BYTES) {
                                throw new BmoException(-9, "Input exceeds 256 MiB limit");
                            }
                            out.add(analyzeSingleInBatch(ws, singleUtf8, decompound.code(), typoMask, posNames));
                            idx++;
                            break;
                        }

                        if (packOff + 4 > packBuf.length) {
                            if (batchCount > 0 && packOff + 4 > BATCH_PACK_MAX_BYTES) {
                                break;
                            }
                            packBuf = growPackBuf(packBuf, packOff + 4);
                        }

                        int written = tryEncodeInto(encoder, s, packBuf, packOff + 4);
                        if (written < 0) {
                            // Did not fit in current `packBuf`. Grow up to BATCH_PACK_MAX_BYTES if possible.
                            int targetCap = (int) Math.min(BATCH_PACK_MAX_BYTES, (long) packOff + worstEntryBytes);
                            if (targetCap > packBuf.length) {
                                packBuf = growPackBuf(packBuf, targetCap);
                                written = tryEncodeInto(encoder, s, packBuf, packOff + 4);
                            }
                        }
                        if (written < 0) {
                            if (batchCount > 0) {
                                // Flush current packed chunk first, then retry this string in next chunk.
                                break;
                            }
                            // Single string exceeded 32 MiB packed buffer: analyze directly via single-doc JNI.
                            byte[] singleUtf8 = s.getBytes(StandardCharsets.UTF_8);
                            if ((long) singleUtf8.length > MAX_NATIVE_INPUT_BYTES) {
                                throw new BmoException(-9, "Input exceeds 256 MiB limit");
                            }
                            out.add(analyzeSingleInBatch(ws, singleUtf8, decompound.code(), typoMask, posNames));
                            idx++;
                            break;
                        }
                        writeIntLE(packBuf, packOff, written);
                        packOff += 4 + written;
                        batchCount++;
                        idx++;
                    }

                    if (batchCount == 0) {
                        continue;
                    }
                    byte[] packed = (packOff == packBuf.length) ? packBuf : java.util.Arrays.copyOf(packBuf, packOff);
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

    private List<BmoToken> analyzeSingleInBatch(
            long ws, byte[] utf8, int decompoundCode, int typoMask, String[] posNames) {
        byte[] singlePkt = NativeBridge.analyze(activeHandle, ws, utf8, decompoundCode, typoMask);
        if (singlePkt == null || singlePkt.length < 8) {
            throw new BmoException(-10, "Native analyze returned an invalid packet");
        }
        int status = readIntLE(singlePkt, 0);
        int tokCount = readIntLE(singlePkt, 4);
        if (status != 0) {
            throw new BmoException(status, "Failed to analyze batch element");
        }
        if (tokCount == 0) {
            return Collections.emptyList();
        }
        List<BmoToken> docToks = new ArrayList<>(tokCount);
        decodeTokens(singlePkt, 8, tokCount, 0, posNames, docToks);
        return Collections.unmodifiableList(docToks);
    }

    private static CharsetEncoder newUtf8Encoder() {
        return StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
    }

    private static byte[] growPackBuf(byte[] buf, int minNeeded) {
        int capped = Math.min(BATCH_PACK_MAX_BYTES, Math.max(minNeeded, buf.length * 2));
        if (capped <= buf.length) {
            return buf;
        }
        return java.util.Arrays.copyOf(buf, capped);
    }

    private static int tryEncodeInto(CharsetEncoder encoder, String s, byte[] dst, int dstOff) {
        encoder.reset();
        CharBuffer in = CharBuffer.wrap(s);
        ByteBuffer out = ByteBuffer.wrap(dst, dstOff, dst.length - dstOff);
        CoderResult cr = encoder.encode(in, out, true);
        if (cr.isUnderflow()) {
            cr = encoder.flush(out);
        }
        if (cr.isOverflow()) {
            return -1;
        }
        return out.position() - dstOff;
    }

    private static byte[] encodeCharSlice(CharsetEncoder encoder, String text, int cStart, int cEnd, byte[] scratch) {
        encoder.reset();
        CharBuffer in = CharBuffer.wrap(text, cStart, cEnd);
        int maxBytes = (cEnd - cStart) * 3;
        byte[] buf = (maxBytes <= scratch.length) ? scratch : new byte[maxBytes];
        ByteBuffer out = ByteBuffer.wrap(buf);
        CoderResult cr = encoder.encode(in, out, true);
        if (cr.isUnderflow()) {
            cr = encoder.flush(out);
        }
        if (cr.isOverflow()) {
            return text.substring(cStart, cEnd).getBytes(StandardCharsets.UTF_8);
        }
        int len = out.position();
        return (len == buf.length && buf != scratch) ? buf : java.util.Arrays.copyOf(buf, len);
    }

    private static int findStreamCharChunkEnd(String text, int start, int total) {
        if (total - start <= STREAM_CHUNK_TARGET_CHARS) {
            return total;
        }
        int limit = Math.min(total, start + STREAM_CHUNK_TARGET_CHARS);
        for (int i = limit - 1; i >= start; i--) {
            if (text.charAt(i) == '\n') {
                return i + 1;
            }
        }
        for (int i = limit - 1; i >= start; i--) {
            char c = text.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r') {
                return i + 1;
            }
        }
        // Avoid splitting a UTF-16 surrogate pair across chunks.
        int end = limit;
        if (end > start + 1 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return end;
    }

    private static int findStreamBufferCut(byte[] buf, int len) {
        // Prefer cutting right after the latest newline inside the filled buffer.
        for (int i = len - 1; i >= 0; i--) {
            if (buf[i] == '\n') {
                return i + 1;
            }
        }
        // Fallback: latest ASCII whitespace.
        for (int i = len - 1; i >= 0; i--) {
            byte b = buf[i];
            if (b == ' ' || b == '\t' || b == '\r') {
                return i + 1;
            }
        }
        // Fallback: back up before any trailing incomplete UTF-8 multi-byte sequence,
        // while keeping a complete multi-byte character intact at `len`.
        int pos = len;
        int contCount = 0;
        while (pos > 0 && contCount < 3 && (buf[pos - 1] & 0xC0) == 0x80) {
            pos--;
            contCount++;
        }
        if (pos > 0) {
            int leadIdx = pos - 1;
            int lead = buf[leadIdx] & 0xFF;
            int expectedLen = (lead < 0x80) ? 1
                    : ((lead & 0xE0) == 0xC0) ? 2
                    : ((lead & 0xF0) == 0xE0) ? 3
                    : ((lead & 0xF8) == 0xF0) ? 4 : 1;
            int available = len - leadIdx;
            if (expectedLen > available && leadIdx > 0) {
                return leadIdx;
            }
        }
        return len;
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

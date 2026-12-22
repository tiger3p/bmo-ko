package io.github.tiger3p.bmo;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Set;

final class NativeBridge {
    static final int EXPECTED_ABI_VERSION = 1;
    private static final String VERSION = "0.1.4";
    private static final String MODEL_VERSION = "0.1.2";
    private static final Object LOCK = new Object();
    private static final boolean POSIX_FS =
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    private static final Set<PosixFilePermission> PERM_DIR_0700 =
            PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> PERM_FILE_0600 =
            PosixFilePermissions.fromString("rw-------");
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    private static volatile boolean loaded = false;
    private static volatile String[] posNames;
    private static volatile Path fallbackTempRoot;
    private static volatile UserPrincipal fallbackOwner;
    private static volatile UserPrincipal processOwner;

    private NativeBridge() {}

    /**
     * Native handles reserve {@code 0} and {@code [-4096, -1]} for null/error status codes so valid
     * 64-bit pointers with bit 63 set (e.g. ARM64 TBI/MTE tagged addresses) are never misclassified.
     */
    static boolean isErrorHandle(long h) {
        return h == 0L || (h < 0L && h >= -4096L);
    }

    static Path resolveCacheRoot() throws IOException {
        String custom = System.getProperty("bmo.cache.dir");
        if (custom == null || custom.isEmpty()) {
            custom = System.getenv("BMO_CACHE_DIR");
        }
        if (custom != null && !custom.isEmpty()) {
            Path dir = Path.of(custom).toAbsolutePath();
            if (Files.isSymbolicLink(dir)) {
                throw new IOException("Refusing symlink cache directory: " + dir);
            }
            Files.createDirectories(dir);
            return dir;
        }
        String rawUser = System.getProperty("user.name");
        if (rawUser == null || rawUser.isEmpty() || "?".equals(rawUser)) {
            return getOrCreateFallbackTempRoot();
        }
        String user = sanitizePathSegment(rawUser);
        Path preferred = Path.of(System.getProperty("java.io.tmpdir"), "bmo-ko-" + VERSION + "-" + user);
        if (ensureSecureOwnedDir(preferred, null)) {
            return preferred;
        }
        return getOrCreateFallbackTempRoot();
    }

    private static Path getOrCreateFallbackTempRoot() throws IOException {
        Path existing = fallbackTempRoot;
        UserPrincipal owner = fallbackOwner;
        if (existing != null && ensureSecureOwnedDir(existing, owner)) {
            return existing;
        }
        synchronized (LOCK) {
            existing = fallbackTempRoot;
            owner = fallbackOwner;
            if (existing != null && ensureSecureOwnedDir(existing, owner)) {
                return existing;
            }
            Path created = POSIX_FS
                    ? Files.createTempDirectory("bmo-ko-", PosixFilePermissions.asFileAttribute(PERM_DIR_0700))
                    : Files.createTempDirectory("bmo-ko-");
            fallbackOwner = POSIX_FS ? Files.getOwner(created, LinkOption.NOFOLLOW_LINKS) : null;
            fallbackTempRoot = created;
            return created;
        }
    }

    private static boolean ownerMatchesExpected(UserPrincipal actualOwner, UserPrincipal expectedOwner) {
        if (expectedOwner != null) {
            return expectedOwner.equals(actualOwner);
        }
        String curUser = System.getProperty("user.name");
        // Fail-closed: if user.name is unknown ("?" in arbitrary-UID containers) and no verified
        // UserPrincipal from a privately created temp dir is supplied, refuse shared paths.
        if (curUser == null || curUser.isEmpty() || "?".equals(curUser)) {
            return false;
        }
        return actualOwner != null && curUser.equals(actualOwner.getName());
    }

    /**
     * Ensures {@code dir} exists as a real (non-symlink) directory owned by the current user with
     * no group/other write permissions on POSIX filesystems (fail-closed).
     */
    private static boolean ensureSecureOwnedDir(Path dir, UserPrincipal expectedOwner) {
        try {
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                    return false;
                }
                if (POSIX_FS) {
                    PosixFileAttributes attrs =
                            Files.readAttributes(dir, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!ownerMatchesExpected(attrs.owner(), expectedOwner)) {
                        return false;
                    }
                    Set<PosixFilePermission> perms = attrs.permissions();
                    if (perms.contains(PosixFilePermission.GROUP_WRITE)
                            || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
                        return false;
                    }
                }
                return true;
            }
            Path parent = dir.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            if (POSIX_FS) {
                try {
                    Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PERM_DIR_0700));
                } catch (java.nio.file.FileAlreadyExistsException raced) {
                    return ensureSecureOwnedDir(dir, expectedOwner);
                }
            } else {
                Files.createDirectories(dir);
            }
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            return false;
        }
    }

    private static Path ensureSecureSubdir(Path parent, UserPrincipal expectedOwner, String... segments)
            throws IOException {
        Path cur = parent;
        for (String seg : segments) {
            cur = cur.resolve(seg);
            if (!ensureSecureOwnedDir(cur, expectedOwner)) {
                throw new IOException("Refusing unsafe cache subdirectory: " + cur);
            }
        }
        return cur;
    }

    private static UserPrincipal resolveExpectedOwner(Path cacheRoot) {
        if (!POSIX_FS) {
            return null;
        }
        Path fb = fallbackTempRoot;
        if (fb != null && fb.equals(cacheRoot) && fallbackOwner != null) {
            return fallbackOwner;
        }
        String curUser = System.getProperty("user.name");
        if (curUser != null && !curUser.isEmpty() && !"?".equals(curUser)) {
            return null;
        }
        UserPrincipal cached = processOwner;
        if (cached != null) {
            return cached;
        }
        // In arbitrary-UID containers (user.name == "?") or custom -Duser.name environments,
        // probe the process's actual OS UserPrincipal inside `cacheRoot` using O_CREAT|O_EXCL 0600
        // so custom `bmo.cache.dir` persists across calls/restarts even when /tmp is read-only/noexec.
        if (cacheRoot != null && Files.isDirectory(cacheRoot, LinkOption.NOFOLLOW_LINKS)) {
            Path probe = null;
            try {
                probe = Files.createTempFile(
                        cacheRoot, ".bmo-owner-", ".tmp", PosixFilePermissions.asFileAttribute(PERM_FILE_0600));
                UserPrincipal owner = Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS);
                if (owner != null) {
                    processOwner = owner;
                    return owner;
                }
            } catch (IOException | UnsupportedOperationException | SecurityException ignored) {
                // Fall through to cached fallbackOwner or fail-closed null.
            } finally {
                if (probe != null) {
                    try {
                        Files.deleteIfExists(probe);
                    } catch (IOException ignored) {
                        // Best-effort cleanup of probe file.
                    }
                }
            }
        }
        return fallbackOwner;
    }

    private static String sanitizePathSegment(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "user";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), 48));
        for (int i = 0; i < raw.length() && sb.length() < 48; i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        String out = sb.toString();
        if (out.isEmpty() || out.equals(".") || out.equals("..")) {
            return "user";
        }
        return out;
    }

    static void ensureLoaded() {
        if (loaded) return;
        synchronized (LOCK) {
            if (loaded) return;
            loadNativeLibrary();
            int abi = abiVersion();
            if (abi != EXPECTED_ABI_VERSION) {
                throw new IllegalStateException("Unsupported libbmo_jni ABI version: " + abi);
            }
            String[] names = new String[64];
            for (int i = 0; i < names.length; i++) {
                String n = posName(i);
                names[i] = (n != null) ? n : "UNK";
            }
            posNames = names;
            loaded = true;
        }
    }

    static String[] posNames() {
        ensureLoaded();
        return posNames;
    }

    private static void loadNativeLibrary() {
        String explicit = System.getProperty("bmo.jni.path");
        if (explicit == null || explicit.isEmpty()) {
            explicit = System.getenv("BMO_JNI_PATH");
        }
        if (explicit != null && !explicit.isEmpty()) {
            System.load(Path.of(explicit).toAbsolutePath().toString());
            return;
        }

        String platform = detectPlatform();
        String libFile = libFileName(platform);
        String resource = "/META-INF/bmo-ko/native/" + platform + "/" + libFile;
        try {
            if (NativeBridge.class.getResource(resource) == null) {
                throw new UnsatisfiedLinkError(
                        "Bundled native library not found at classpath resource: " + resource
                                + " (override with -Dbmo.jni.path=/path/to/" + libFile + ")");
            }
            String expectedSha256 = resolveResourceSha256(
                    () -> NativeBridge.class.getResourceAsStream(resource + ".sha256"),
                    () -> {
                        InputStream in = NativeBridge.class.getResourceAsStream(resource);
                        if (in == null) {
                            throw new IOException("Missing bundled native resource: " + resource);
                        }
                        return in;
                    });
            String hashKey = expectedSha256.substring(0, 16);
            Path cacheRoot = resolveCacheRoot();
            UserPrincipal owner = resolveExpectedOwner(cacheRoot);
            Path target;
            try {
                Path cacheDir = ensureSecureSubdir(cacheRoot, owner, "native-" + VERSION, platform, hashKey);
                target = cacheDir.resolve(libFile);
                extractVerifiedResource(cacheDir, ".native.lock", target, expectedSha256, owner, true, () -> {
                    InputStream in = NativeBridge.class.getResourceAsStream(resource);
                    if (in == null) {
                        throw new IOException("Missing bundled native resource: " + resource);
                    }
                    return in;
                });
            } catch (IOException unsafeOrDenied) {
                Path fbRoot = getOrCreateFallbackTempRoot();
                UserPrincipal fbOwner = fallbackOwner;
                Path cacheDir = ensureSecureSubdir(fbRoot, fbOwner, "native-" + VERSION, platform, hashKey);
                target = cacheDir.resolve(libFile);
                extractVerifiedResource(cacheDir, ".native.lock", target, expectedSha256, fbOwner, true, () -> {
                    InputStream in = NativeBridge.class.getResourceAsStream(resource);
                    if (in == null) {
                        throw new IOException("Missing bundled native resource: " + resource);
                    }
                    return in;
                });
            }
            System.load(target.toAbsolutePath().toString());
        } catch (IOException e) {
            throw new UnsatisfiedLinkError("Failed to extract native library " + resource + ": " + e.getMessage());
        }
    }

    static Path resolveBundledModelDir() throws IOException {
        String envDir = System.getProperty("bmo.model.dir");
        if (envDir == null || envDir.isEmpty()) {
            envDir = System.getenv("BMO_MODEL_DIR");
        }
        if (envDir != null && !envDir.isEmpty()) {
            return Path.of(envDir);
        }

        String lexRes = "META-INF/bmo-ko/models/bmo_lex.bin";
        String modRes = "META-INF/bmo-ko/models/bmo_model.bin";
        ClassLoader cl = findResourceClassLoader(lexRes, modRes);
        if (cl == null) {
            Path local = Path.of("models");
            if (Files.isRegularFile(local.resolve("bmo_lex.bin"))
                    && Files.isRegularFile(local.resolve("bmo_model.bin"))) {
                return local;
            }
            throw new IOException(
                    "Bundled BMO-ko models not found on classpath. Add dependency 'io.github.tiger3p:bmo-ko-models:"
                            + MODEL_VERSION + "' or pass modelDir explicitly to BmoAnalyzer.open(Path).");
        }

        final ClassLoader chosen = cl;
        String lexSha = resolveResourceSha256(
                () -> chosen.getResourceAsStream(lexRes + ".sha256"),
                () -> {
                    InputStream in = chosen.getResourceAsStream(lexRes);
                    if (in == null) throw new IOException("Missing classpath model resource: " + lexRes);
                    return in;
                });
        String modSha = resolveResourceSha256(
                () -> chosen.getResourceAsStream(modRes + ".sha256"),
                () -> {
                    InputStream in = chosen.getResourceAsStream(modRes);
                    if (in == null) throw new IOException("Missing classpath model resource: " + modRes);
                    return in;
                });
        String modelsKey = "models-" + lexSha.substring(0, 12) + "-" + modSha.substring(0, 12);

        synchronized (LOCK) {
            Path cacheRoot = resolveCacheRoot();
            UserPrincipal owner = resolveExpectedOwner(cacheRoot);
            try {
                Path cacheDir = ensureSecureSubdir(cacheRoot, owner, modelsKey);
                extractVerifiedResource(cacheDir, ".models.lock", cacheDir.resolve("bmo_lex.bin"), lexSha, owner, false, () -> {
                    InputStream in = chosen.getResourceAsStream(lexRes);
                    if (in == null) throw new IOException("Missing classpath model resource: " + lexRes);
                    return in;
                });
                extractVerifiedResource(cacheDir, ".models.lock", cacheDir.resolve("bmo_model.bin"), modSha, owner, false, () -> {
                    InputStream in = chosen.getResourceAsStream(modRes);
                    if (in == null) throw new IOException("Missing classpath model resource: " + modRes);
                    return in;
                });
                return cacheDir;
            } catch (IOException unsafeOrDenied) {
                Path fbRoot = getOrCreateFallbackTempRoot();
                UserPrincipal fbOwner = fallbackOwner;
                Path cacheDir = ensureSecureSubdir(fbRoot, fbOwner, modelsKey);
                extractVerifiedResource(cacheDir, ".models.lock", cacheDir.resolve("bmo_lex.bin"), lexSha, fbOwner, false, () -> {
                    InputStream in = chosen.getResourceAsStream(lexRes);
                    if (in == null) throw new IOException("Missing classpath model resource: " + lexRes);
                    return in;
                });
                extractVerifiedResource(cacheDir, ".models.lock", cacheDir.resolve("bmo_model.bin"), modSha, fbOwner, false, () -> {
                    InputStream in = chosen.getResourceAsStream(modRes);
                    if (in == null) throw new IOException("Missing classpath model resource: " + modRes);
                    return in;
                });
                return cacheDir;
            }
        }
    }

    private static ClassLoader findResourceClassLoader(String resA, String resB) {
        ClassLoader[] candidates = new ClassLoader[] {
            Thread.currentThread().getContextClassLoader(),
            NativeBridge.class.getClassLoader(),
            ClassLoader.getSystemClassLoader()
        };
        for (ClassLoader cl : candidates) {
            if (cl != null && cl.getResource(resA) != null && cl.getResource(resB) != null) {
                return cl;
            }
        }
        return null;
    }

    @FunctionalInterface
    private interface StreamOpener {
        InputStream open() throws IOException;
    }

    @FunctionalInterface
    private interface OptionalStreamOpener {
        InputStream open();
    }

    private static String resolveResourceSha256(
            OptionalStreamOpener sidecarOpener, StreamOpener resourceOpener) throws IOException {
        try (InputStream sidecar = sidecarOpener.open()) {
            if (sidecar != null) {
                String text = new String(sidecar.readAllBytes(), StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
                if (isValidSha256Hex(text)) {
                    return text;
                }
            }
        }
        try (InputStream in = resourceOpener.open()) {
            return computeStreamSha256(in);
        }
    }

    private static boolean isValidSha256Hex(String s) {
        if (s.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX_DIGITS[v >>> 4];
            out[i * 2 + 1] = HEX_DIGITS[v & 0x0F];
        }
        return new String(out);
    }

    private static String computeStreamSha256(InputStream in) throws IOException {
        MessageDigest md = newSha256();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (n > 0) md.update(buf, 0, n);
        }
        return toHex(md.digest());
    }

    private static boolean verifyRegularFileSha256(
            Path file, String expectedSha256, UserPrincipal expectedOwner) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            if (POSIX_FS) {
                PosixFileAttributes attrs =
                        Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!ownerMatchesExpected(attrs.owner(), expectedOwner)) {
                    return false;
                }
                Set<PosixFilePermission> perms = attrs.permissions();
                if (perms.contains(PosixFilePermission.GROUP_WRITE)
                        || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
                    return false;
                }
            }
            OpenOption[] readOpts = POSIX_FS
                    ? new OpenOption[] { StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS }
                    : new OpenOption[] { StandardOpenOption.READ };
            try (InputStream in = Files.newInputStream(file, readOpts)) {
                return expectedSha256.equals(computeStreamSha256(in));
            }
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            return false;
        }
    }

    private static void extractVerifiedResource(
            Path dir,
            String lockName,
            Path target,
            String expectedSha256,
            UserPrincipal expectedOwner,
            boolean executable,
            StreamOpener opener)
            throws IOException {
        // Fast path verifies NOFOLLOW_LINKS regular-file status, POSIX owner/permissions, and full
        // SHA-256 integrity, preventing CWE-367/CWE-377 cache poisoning and truncated-file TOCTOU.
        if (verifyRegularFileSha256(target, expectedSha256, expectedOwner)) {
            return;
        }
        Path lockFile = dir.resolve(lockName);
        if (Files.isSymbolicLink(lockFile)) {
            throw new IOException("Refusing symlink lock file: " + lockFile);
        }
        OpenOption[] lockOpts = POSIX_FS
                ? new OpenOption[] { StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS }
                : new OpenOption[] { StandardOpenOption.CREATE, StandardOpenOption.WRITE };
        try (FileChannel lockCh = FileChannel.open(lockFile, lockOpts);
             FileLock ignoredLock = lockCh.lock()) {
            if (verifyRegularFileSha256(target, expectedSha256, expectedOwner)) {
                return;
            }
            if (Files.isSymbolicLink(target)) {
                Files.deleteIfExists(target);
            }
            Path tmp = POSIX_FS
                    ? Files.createTempFile(
                            dir,
                            target.getFileName().toString() + ".",
                            ".tmp",
                            PosixFilePermissions.asFileAttribute(executable ? PERM_DIR_0700 : PERM_FILE_0600))
                    : Files.createTempFile(dir, target.getFileName().toString() + ".", ".tmp");
            try {
                MessageDigest md = newSha256();
                try (InputStream in = opener.open();
                     OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (n > 0) {
                            md.update(buf, 0, n);
                            out.write(buf, 0, n);
                        }
                    }
                }
                String actualSha256 = toHex(md.digest());
                if (!expectedSha256.equals(actualSha256)) {
                    throw new IOException("SHA-256 mismatch while extracting " + target.getFileName());
                }
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ignored) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
    }

    private static String detectPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean isArm64 = arch.equals("aarch64") || arch.equals("arm64");
        boolean isX64 = arch.equals("amd64") || arch.equals("x86_64");
        if (os.contains("mac") || os.contains("darwin")) {
            if (isArm64) return "macos-arm64";
            throw new UnsatisfiedLinkError("Unsupported macOS architecture: " + arch);
        }
        if (os.contains("win")) {
            if (isX64) return "windows-x86_64";
            throw new UnsatisfiedLinkError("Unsupported Windows architecture: " + arch);
        }
        if (os.contains("linux")) {
            if (isX64) return "linux-x86_64";
            if (isArm64) return "linux-arm64";
            throw new UnsatisfiedLinkError("Unsupported Linux architecture: " + arch);
        }
        throw new UnsatisfiedLinkError("Unsupported OS/arch: " + os + " / " + arch);
    }

    private static String libFileName(String platform) {
        if (platform.startsWith("macos-")) return "libbmo_jni.dylib";
        if (platform.startsWith("windows-")) return "bmo_jni.dll";
        return "libbmo_jni.so";
    }

    static native int abiVersion();
    static native String posName(int posId);
    static native long openBuffers(ByteBuffer lexBuf, ByteBuffer modBuf);
    static native long withUserDict(long baseHandle, long userDictHandle);
    static native void destroyAnalyzer(long analyzerHandle);
    static native long openUserDict(byte[] tsvUtf8);
    static native void destroyUserDict(long userDictHandle);
    static native long createWorkspace();
    static native void destroyWorkspace(long workspaceHandle);
    static native byte[] analyze(long analyzerHandle, long workspaceHandle, byte[] utf8Text, int decompoundMode, int typoMask);
    static native byte[] analyzeBatch(long analyzerHandle, long workspaceHandle, byte[] packedUtf8, int docCount, int decompoundMode, int typoMask);
}

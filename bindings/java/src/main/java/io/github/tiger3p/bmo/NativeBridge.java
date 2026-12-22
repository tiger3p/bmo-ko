package io.github.tiger3p.bmo;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

final class NativeBridge {
    static final int EXPECTED_ABI_VERSION = 1;
    private static final String VERSION = "0.1.2";
    private static final String MODEL_VERSION = "0.1.2";
    private static final Object LOCK = new Object();
    private static volatile boolean loaded = false;
    private static volatile String[] posNames;

    private NativeBridge() {}

    static Path resolveCacheRoot() {
        String custom = System.getProperty("bmo.cache.dir");
        if (custom == null || custom.isEmpty()) {
            custom = System.getenv("BMO_CACHE_DIR");
        }
        if (custom != null && !custom.isEmpty()) {
            return Path.of(custom);
        }
        String user = sanitizePathSegment(System.getProperty("user.name"));
        return Path.of(System.getProperty("java.io.tmpdir"), "bmo-ko-" + VERSION + "-" + user);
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
        try (InputStream in = NativeBridge.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new UnsatisfiedLinkError(
                        "Bundled native library not found at classpath resource: " + resource
                                + " (override with -Dbmo.jni.path=/path/to/" + libFile + ")");
            }
            Path cacheDir = resolveCacheRoot().resolve("native").resolve(platform);
            Files.createDirectories(cacheDir);
            Path target = cacheDir.resolve(libFile);
            if (!Files.isRegularFile(target) || Files.size(target) == 0) {
                Path tmp = Files.createTempFile(cacheDir, "bmo_jni_", ".tmp");
                try {
                    Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                    try {
                        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException ignored) {
                        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(tmp);
                }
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

        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        if (cl == null) cl = NativeBridge.class.getClassLoader();
        String lexRes = "META-INF/bmo-ko/models/bmo_lex.bin";
        String modRes = "META-INF/bmo-ko/models/bmo_model.bin";
        if (cl.getResource(lexRes) == null || cl.getResource(modRes) == null) {
            Path local = Path.of("models");
            if (Files.isRegularFile(local.resolve("bmo_lex.bin"))
                    && Files.isRegularFile(local.resolve("bmo_model.bin"))) {
                return local;
            }
            throw new IOException(
                    "Bundled BMO-ko models not found on classpath. Add dependency 'io.github.tiger3p:bmo-ko-models:"
                            + MODEL_VERSION + "' or pass modelDir explicitly to BmoAnalyzer.open(Path).");
        }

        Path cacheDir = resolveCacheRoot().resolve("models-" + MODEL_VERSION);
        synchronized (LOCK) {
            Files.createDirectories(cacheDir);
            extractResourceOnce(cl, lexRes, cacheDir.resolve("bmo_lex.bin"));
            extractResourceOnce(cl, modRes, cacheDir.resolve("bmo_model.bin"));
        }
        return cacheDir;
    }

    private static void extractResourceOnce(ClassLoader cl, String res, Path target) throws IOException {
        if (Files.isRegularFile(target) && Files.size(target) > 0) {
            return;
        }
        try (InputStream in = cl.getResourceAsStream(res)) {
            if (in == null) {
                throw new IOException("Missing classpath model resource: " + res);
            }
            Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
            try {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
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
}

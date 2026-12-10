package org.scriptgd.justclang.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.util.Locale;
import java.util.regex.Pattern;

/** Cross-process publication of immutable cache generations. */
final class ArchiveCache {
    private static final LinkOption NO_FOLLOW = LinkOption.NOFOLLOW_LINKS;
    private static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    private static final boolean WINDOWS = OS.startsWith("windows");
    private static final Pattern GENERATION = Pattern.compile("generation-[0-9]+");
    private final Path root;

    @FunctionalInterface
    interface Verify {
        boolean test(Path path) throws IOException;
    }

    @FunctionalInterface
    interface Write {
        void run(Path path) throws IOException;
    }

    ArchiveCache(Path directory) {
        root = (directory == null ? defaultPath() : directory).toAbsolutePath().normalize();
    }

    @SuppressWarnings("try")
    Path ensure(String family, String key, Verify verify, Write write) throws IOException {
        Files.createDirectories(root);
        requireDirectory(root);
        Path directory = createDirectory(createDirectory(root.resolve(family)).resolve(key));
        try (FileChannel channel = FileChannel.open(directory.resolve("entry.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, NO_FOLLOW);
             FileLock lock = lock(channel)) {
            Path current = directory.resolve("current");
            Path existing = readCurrent(current);
            if (existing != null && verify.test(existing)) {
                return existing;
            }

            Path stage = Files.createTempDirectory(directory, "generation-");
            try {
                write.run(stage);
                publish(current, stage.getFileName().toString());
                return stage;
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    deleteTree(stage);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }
    }

    static boolean isIntact(Path directory, String relative, long size, String hash) throws IOException {
        Path path = directory;
        String[] components = relative.split("/");
        for (int i = 0; i < components.length; i++) {
            path = path.resolve(components[i]);
            if (i + 1 < components.length && !Files.isDirectory(path, NO_FOLLOW)) {
                return false;
            }
        }
        if (!Files.isRegularFile(path, NO_FOLLOW) || Files.size(path) != size) {
            return false;
        }
        var digest = BundleIndex.sha256();
        try (var stream = new DigestInputStream(Files.newInputStream(path, NO_FOLLOW), digest)) {
            stream.transferTo(OutputStream.nullOutputStream());
        } catch (NoSuchFileException changed) {
            return false;
        }
        return BundleIndex.hex(digest.digest()).equals(hash);
    }

    static void deleteTree(Path directory) throws IOException {
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) throws IOException {
                Files.delete(path);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path path, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(path);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static Path defaultPath() {
        Path home = Path.of(System.getProperty("user.home"));
        if (WINDOWS) {
            Path local = environmentDirectory("LOCALAPPDATA");
            return (local == null ? home.resolve("AppData/Local") : local).resolve("JustClang/Cache");
        }
        if (OS.startsWith("mac")) {
            return home.resolve("Library/Caches/JustClang");
        }
        Path xdg = environmentDirectory("XDG_CACHE_HOME");
        return (xdg == null ? home.resolve(".cache") : xdg).resolve("justclang");
    }

    private static Path environmentDirectory(String name) {
        String configured = System.getenv(name);
        if (configured == null || configured.isBlank()) {
            return null;
        }
        Path path = Path.of(configured);
        return path.isAbsolute() ? path : null;
    }

    private static Path createDirectory(Path path) throws IOException {
        try {
            Files.createDirectory(path);
        } catch (FileAlreadyExistsException existing) {
            // Another process may have created the directory.
        }
        requireDirectory(path);
        return path;
    }

    private static void requireDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path, NO_FOLLOW)) {
            throw new IOException("JustClang cache path must be a real directory: " + path);
        }
    }

    private static FileLock lock(FileChannel channel) throws IOException {
        for (;;) {
            try {
                return channel.lock();
            } catch (OverlappingFileLockException inThisJvm) {
                pause(25);
            }
        }
    }

    private static Path readCurrent(Path current) throws IOException {
        if (!Files.isRegularFile(current, NO_FOLLOW)) {
            return null;
        }
        String name;
        try (InputStream source = Files.newInputStream(current, NO_FOLLOW)) {
            name = new String(source.readNBytes(80), StandardCharsets.US_ASCII);
        }
        if (!GENERATION.matcher(name).matches()) {
            return null;
        }
        Path existing = current.resolveSibling(name);
        return Files.isDirectory(existing, NO_FOLLOW) ? existing : null;
    }

    private static void publish(Path current, String name) throws IOException {
        Path temporary = Files.createTempFile(current.getParent(), ".current-", ".tmp");
        try {
            Files.writeString(temporary, name, StandardCharsets.US_ASCII);
            for (int attempt = 0; ; attempt++) {
                try {
                    try {
                        Files.move(temporary, current, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException unsupported) {
                        Files.move(temporary, current, StandardCopyOption.REPLACE_EXISTING);
                    }
                    return;
                } catch (FileSystemException temporarilyLocked) {
                    if (!WINDOWS || attempt == 5) {
                        throw temporarilyLocked;
                    }
                    pause(25L << attempt);
                }
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void pause(long milliseconds) throws InterruptedIOException {
        try {
            Thread.sleep(milliseconds);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            var failure = new InterruptedIOException("Interrupted while waiting for the JustClang cache");
            failure.initCause(interrupted);
            throw failure;
        }
    }
}

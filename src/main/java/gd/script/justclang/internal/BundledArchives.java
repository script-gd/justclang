package gd.script.justclang.internal;

import gd.script.justclang.Target;
import org.tukaani.xz.XZInputStream;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Resolves optional JAR assets into verified, content-addressed filesystem paths. */
public final class BundledArchives {
    // Limit XZ decoder allocation without excluding the supported 256 MiB packaging option.
    private static final int DECODER_MEMORY_KIB = 262_144 + 4_096;
    private static final int COPY_BUFFER_BYTES = 32 * 1024;
    private final ArchiveCache cache;
    private BundleIndex index;
    private BundleIndex.ResourcePlan plan;

    public record Paths(Path resourceDir, Path sysroot, List<Path> includeDirectories, Path runtimeDirectory,
                        String clangTarget, String linkerFlavor, List<String> compileArguments,
                        List<String> sharedLinkArguments, List<String> executableLinkArguments) {
        public Paths {
            includeDirectories = List.copyOf(includeDirectories);
            compileArguments = List.copyOf(compileArguments);
            sharedLinkArguments = List.copyOf(sharedLinkArguments);
            executableLinkArguments = List.copyOf(executableLinkArguments);
        }
    }

    public BundledArchives(Path cacheDirectory) {
        cache = new ArchiveCache(cacheDirectory);
    }

    public Path nativeLibrary(Target host) throws IOException {
        Objects.requireNonNull(host, "host");
        BundleIndex.Native library = index().natives.get(host);
        if (library == null) {
            throw new IOException("This JustClang JAR has no native library for " + host.id()
                    + ". Use a matching bundled JAR or configure an external native path.");
        }
        BundleIndex.Payload payload = library.payload();
        String name = library.filename();
        String entry = BundleIndex.ROOT + "native/" + host.id() + "/" + name + ".xz";
        Path directory = cache.ensure("native", host.id() + "-" + payload.hash(),
                root -> ArchiveCache.isIntact(root, name, payload.size(), payload.hash()),
                root -> decompress(entry, payload, source -> writeBlob(source, root.resolve(name), payload.size(),
                        null, new byte[COPY_BUFFER_BYTES])));
        return directory.resolve(name);
    }

    public Paths resources(Target target) throws IOException {
        Objects.requireNonNull(target, "target");
        BundleIndex.Resource resource = index().resource;
        if (resource == null) {
            throw new IOException("This JustClang JAR has no resource kit. "
                    + "Use a bundled JAR or configure external Clang resource and target paths.");
        }
        BundleIndex.ResourcePlan plan = plan(resource);
        // Combine the path view and payload hashes so identical blobs can have distinct layouts.
        String identity = BundleIndex.hex(BundleIndex.sha256().digest(
                (resource.indexHash() + resource.payload().hash()).getBytes(StandardCharsets.US_ASCII)));
        String targetPrefix = "targets/" + target.id() + "/";
        Path directory = cache.ensure("resources", identity,
                root -> resourcesIntact(root, targetPrefix, plan),
                root -> extractResources(root, resource, plan));
        if (target.isWasm()) {
            Path clang = directory.resolve("clang");
            List<Path> headers = target == Target.WASM32_EMSCRIPTEN
                    ? List.of(clang.resolve("include/justclang/emscripten")) : List.of();
            return new Paths(clang, null, headers, null, target.triple(), "wasm",
                    List.of(), List.of(), List.of());
        }
        Path targetDirectory = directory.resolve("targets").resolve(target.id());
        Path sysroot = targetDirectory.resolve("pack");
        List<Path> includes = new ArrayList<>();
        for (String include : plan.includeDirectories().get(target)) {
            includes.add(targetDirectory.resolve(include));
        }
        BundleIndex.Profile profile = plan.profiles().getOrDefault(target, BundleIndex.Profile.EMPTY);
        return new Paths(directory.resolve("clang"), sysroot, includes, sysroot.resolve("runtime"),
                profile.triple(), profile.flavor(), profile.compileArguments(), profile.sharedLinkArguments(),
                profile.executableLinkArguments());
    }

    private synchronized BundleIndex index() throws IOException {
        if (index == null) {
            index = BundleIndex.read();
        }
        return index;
    }

    private synchronized BundleIndex.ResourcePlan plan(BundleIndex.Resource resource) throws IOException {
        if (plan == null) {
            plan = BundleIndex.readResources(resource);
        }
        return plan;
    }

    private static boolean resourcesIntact(Path root, String targetPrefix, BundleIndex.ResourcePlan plan) throws IOException {
        for (BundleIndex.ResourceFile file : plan.files()) {
            if ((file.name().startsWith("clang/") || file.name().startsWith(targetPrefix))
                    && !ArchiveCache.isIntact(root, file.name(), file.blob().size(), file.blob().hash())) {
                return false;
            }
        }
        return true;
    }

    private static void extractResources(Path root, BundleIndex.Resource resource, BundleIndex.ResourcePlan plan)
            throws IOException {
        Path blobs = Files.createDirectory(root.resolve(".blobs"));
        decompress(BundleIndex.RESOURCE_STREAM, resource.payload(), source -> {
            byte[] buffer = new byte[COPY_BUFFER_BYTES];
            for (BundleIndex.Blob blob : plan.blobs()) {
                writeBlob(source, blobs.resolve(blob.hash()), blob.size(), blob.hash(), buffer);
            }
        });
        for (BundleIndex.ResourceFile file : plan.files()) {
            Path logical = root.resolve(file.name());
            Files.createDirectories(logical.getParent());
            Path blob = blobs.resolve(file.blob().hash());
            try {
                Files.createLink(logical, blob);
            } catch (UnsupportedOperationException | IOException noHardLink) {
                Files.copy(blob, logical);
            }
        }
        ArchiveCache.deleteTree(blobs);
    }

    private static void writeBlob(InputStream source, Path output, long length, String hash, byte[] buffer)
            throws IOException {
        MessageDigest digest = hash == null ? null : BundleIndex.sha256();
        try (var target = Files.newOutputStream(output, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            long remaining = length;
            while (remaining > 0) {
                int read = source.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) {
                    throw new IOException("Truncated JustClang XZ payload while extracting " + output.getFileName());
                }
                target.write(buffer, 0, read);
                if (digest != null) {
                    digest.update(buffer, 0, read);
                }
                remaining -= read;
            }
        }
        if (digest != null && !BundleIndex.hex(digest.digest()).equals(hash)) {
            throw new IOException("SHA-256 mismatch for JustClang resource blob " + hash);
        }
    }

    @FunctionalInterface
    private interface Read {
        void run(InputStream input) throws IOException;
    }

    private static void decompress(String entry, BundleIndex.Payload payload, Read read) throws IOException {
        var rawHash = BundleIndex.sha256();
        try (var packed = new PackedInput(BundleIndex.open(entry), payload.compressedSize());
             var decoded = new DigestInputStream(new XZInputStream(packed, DECODER_MEMORY_KIB), rawHash)) {
            read.run(decoded);
            if (decoded.read() != -1 || !BundleIndex.hex(rawHash.digest()).equals(payload.hash())) {
                throw new IOException("Decoded JustClang bundle payload failed SHA-256 or size check: " + entry);
            }
            if (!packed.matches(payload.compressedHash())) {
                throw new IOException("Compressed JustClang bundle payload failed SHA-256 or size check: " + entry);
            }
        }
    }

    private static final class PackedInput extends FilterInputStream {
        private final MessageDigest digest = BundleIndex.sha256();
        private final long expectedSize;
        private long size;

        private PackedInput(InputStream input, long expectedSize) {
            super(input);
            this.expectedSize = expectedSize;
        }

        @Override
        public int read() throws IOException {
            int value = in.read();
            if (value >= 0) {
                add(1);
                digest.update((byte) value);
            }
            return value;
        }

        @Override
        public int read(byte[] data, int offset, int length) throws IOException {
            int count = in.read(data, offset, length);
            if (count > 0) {
                add(count);
                digest.update(data, offset, count);
            }
            return count;
        }

        private void add(int count) throws IOException {
            if (count > expectedSize - size) {
                throw new IOException("Compressed JustClang bundle payload exceeds its indexed size");
            }
            size += count;
        }

        private boolean matches(String hash) {
            return size == expectedSize && BundleIndex.hex(digest.digest()).equals(hash);
        }
    }
}

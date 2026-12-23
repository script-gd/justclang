package gd.script.justclang.internal;

import gd.script.justclang.Target;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class BundleIndex {
    static final String ROOT = "/META-INF/justclang/";
    static final String RESOURCE_INDEX = ROOT + "resources.index";
    static final String RESOURCE_STREAM = ROOT + "resources.xz";
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SEGMENT = Pattern.compile("[-+.A-Za-z0-9_@]+");
    private static final Pattern RESERVED = Pattern.compile(
            "(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\..*)?");

    record Payload(long size, String hash, long compressedSize, String compressedHash) {}

    record Native(String filename, Payload payload) {}

    record Resource(Payload payload, String indexHash) {}

    record Blob(String hash, long size) {}

    record ResourceFile(String name, Blob blob) {}

    record Profile(String triple, String flavor, List<String> compileArguments,
                   List<String> sharedLinkArguments, List<String> executableLinkArguments) {
        static final Profile EMPTY = new Profile(null, null, List.of(), List.of(), List.of());
    }

    record ResourcePlan(List<Blob> blobs, List<ResourceFile> files,
                        Map<Target, List<String>> includeDirectories, Map<Target, Profile> profiles) {}

    final Map<Target, Native> natives;
    final Resource resource;

    private BundleIndex(Map<Target, Native> natives, Resource resource) {
        this.natives = natives;
        this.resource = resource;
    }

    static BundleIndex read() throws IOException {
        String[] lines = lines(readBytes(ROOT + "bundle.index", 4096), "justclang-bundle\t1");
        Map<Target, Native> natives = new EnumMap<>(Target.class);
        Resource resource = null;
        for (int i = 1; i < lines.length; i++) {
            String[] fields = lines[i].split("\t", -1);
            if (fields.length == 7 && fields[0].equals("native")) {
                Target host = target(fields[1]);
                String filename = portablePath(fields[2]);
                String suffix = switch (host.id().split("-")[0]) {
                    case "windows" -> ".dll";
                    case "macos" -> ".dylib";
                    default -> ".so";
                };
                if (filename.contains("/") || !filename.endsWith(suffix)
                        || natives.putIfAbsent(host, new Native(filename, payload(fields, 3))) != null) {
                    throw error("invalid native entry for " + host.id());
                }
            } else if (fields.length == 6 && fields[0].equals("resources") && resource == null) {
                resource = new Resource(payload(fields, 1), hash(fields[5]));
            } else {
                throw error("invalid distribution index entry at line " + (i + 1));
            }
        }
        if (natives.isEmpty()) {
            throw error("distribution index includes no native library");
        }
        return new BundleIndex(Map.copyOf(natives), resource);
    }

    static ResourcePlan readResources(Resource resource) throws IOException {
        byte[] data = readBytes(RESOURCE_INDEX, 8 * 1024 * 1024);
        if (!hex(sha256().digest(data)).equals(resource.indexHash())) {
            throw error("resource index SHA-256 mismatch");
        }
        String[] lines = lines(data, "justclang-resources\t1");
        Map<String, Blob> blobs = new LinkedHashMap<>();
        List<ResourceFile> files = new ArrayList<>();
        Set<String> names = new HashSet<>();
        Map<Target, List<String>> includes = new EnumMap<>(Target.class);
        Map<Target, ProfileBuilder> profiles = new EnumMap<>(Target.class);
        Set<Target> runtimes = new HashSet<>();
        Set<String> used = new HashSet<>();
        boolean clang = false;
        long total = 0;
        for (int i = 1; i < lines.length; i++) {
            String[] fields = lines[i].split("\t", -1);
            if (fields.length == 4 && fields[0].equals("profile")) {
                profiles.computeIfAbsent(target(fields[1]), unused -> new ProfileBuilder()).add(fields[2], fields[3]);
                continue;
            }
            if (fields.length != 3) {
                throw error("invalid resource index entry at line " + (i + 1));
            }
            switch (fields[0]) {
                case "blob" -> {
                    String hash = hash(fields[1]);
                    long size = size(fields[2]);
                    if (size > resource.payload().size() - total
                            || blobs.putIfAbsent(hash, new Blob(hash, size)) != null) {
                        throw error("invalid resource blob " + hash);
                    }
                    total += size;
                }
                case "file" -> {
                    String name = portablePath(fields[1]);
                    Blob blob = blobs.get(fields[2]);
                    if (blob == null || !names.add(name.toLowerCase(Locale.ROOT))) {
                        throw error("invalid or duplicate resource file " + name);
                    }
                    if (name.startsWith("clang/include/")) {
                        clang = true;
                    } else {
                        String[] path = name.split("/", 5);
                        if (path.length != 5 || !path[0].equals("targets") || !path[2].equals("pack")
                                || !(path[3].equals("include") || path[3].equals("runtime"))) {
                            throw error("invalid resource path " + name);
                        }
                        Target target = target(path[1]);
                        if (path[3].equals("runtime")) {
                            runtimes.add(target);
                        }
                    }
                    files.add(new ResourceFile(name, blob));
                    used.add(blob.hash());
                }
                case "include" -> {
                    Target target = target(fields[1]);
                    String path = portablePath(fields[2]);
                    List<String> directories = includes.computeIfAbsent(target, unused -> new ArrayList<>());
                    if (!path.startsWith("pack/include/") || directories.contains(path)) {
                        throw error("invalid or duplicate include directory " + path);
                    }
                    directories.add(path);
                }
                default -> throw error("unknown resource index entry at line " + (i + 1));
            }
        }
        if (!clang || includes.size() != java.util.Arrays.stream(Target.values()).filter(t -> !t.isWasm()).count()
                || !runtimes.equals(includes.keySet())
                || total != resource.payload().size() || !used.equals(blobs.keySet())
                || (!profiles.isEmpty() && !profiles.keySet().equals(includes.keySet()))) {
            throw error("resource index does not describe the complete target pack");
        }
        Map<Target, List<String>> immutableIncludes = new EnumMap<>(Target.class);
        for (var entry : includes.entrySet()) {
            Target target = entry.getKey();
            for (String include : entry.getValue()) {
                String prefix = "targets/" + target.id() + "/" + include + "/";
                if (files.stream().noneMatch(file -> file.name().startsWith(prefix))) {
                    throw error("unpopulated include directory " + prefix);
                }
            }
            immutableIncludes.put(target, List.copyOf(entry.getValue()));
        }
        Map<Target, Profile> immutableProfiles = new EnumMap<>(Target.class);
        for (var entry : profiles.entrySet()) {
            immutableProfiles.put(entry.getKey(), entry.getValue().finish());
        }
        return new ResourcePlan(List.copyOf(blobs.values()), List.copyOf(files), Map.copyOf(immutableIncludes),
                Map.copyOf(immutableProfiles));
    }

    static InputStream open(String name) throws IOException {
        InputStream stream = BundledArchives.class.getResourceAsStream(name);
        if (stream == null) {
            throw new IOException("JustClang bundle entry " + name + " is missing. "
                    + "Use a bundled JAR or configure external native and resource paths.");
        }
        return stream;
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new AssertionError(unavailable);
        }
    }

    static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }

    private static Payload payload(String[] fields, int offset) throws IOException {
        long size = size(fields[offset]);
        long compressed = size(fields[offset + 2]);
        if (compressed == 0 || size == 0) {
            throw error("empty packed payload");
        }
        return new Payload(size, hash(fields[offset + 1]), compressed, hash(fields[offset + 3]));
    }

    private static byte[] readBytes(String name, int limit) throws IOException {
        try (InputStream stream = open(name)) {
            byte[] data = stream.readNBytes(limit + 1);
            if (data.length > limit) {
                throw error("oversized index " + name);
            }
            return data;
        }
    }

    private static String[] lines(byte[] data, String header) throws IOException {
        String[] lines = new String(data, StandardCharsets.UTF_8).split("\n");
        if (lines.length == 0 || !lines[0].equals(header)) {
            throw error("unsupported index format");
        }
        return lines;
    }

    private static Target target(String value) throws IOException {
        for (Target target : Target.values()) {
            if (!target.isWasm() && target.id().equals(value)) {
                return target;
            }
        }
        throw error("unknown target " + value);
    }

    private static String hash(String value) throws IOException {
        if (!HASH.matcher(value).matches()) {
            throw error("invalid SHA-256 digest");
        }
        return value;
    }

    private static long size(String value) throws IOException {
        try {
            long size = Long.parseLong(value);
            if (size >= 0) {
                return size;
            }
        } catch (NumberFormatException ignored) {
            // Report the bundle schema error uniformly.
        }
        throw error("invalid stream size " + value);
    }

    private static String portablePath(String value) throws IOException {
        for (String part : value.split("/", -1)) {
            if (!SEGMENT.matcher(part).matches() || part.endsWith(".") || RESERVED.matcher(part).matches()) {
                throw error("unsafe relative archive path " + value);
            }
        }
        return value;
    }

    private static IOException error(String message) {
        return new IOException("Invalid JustClang bundle: " + message);
    }

    private static final class ProfileBuilder {
        private String triple;
        private String flavor;
        private final List<String> compile = new ArrayList<>();
        private final List<String> shared = new ArrayList<>();
        private final List<String> executable = new ArrayList<>();

        private void add(String field, String value) throws IOException {
            switch (field) {
                case "triple" -> {
                    if (triple != null || !SEGMENT.matcher(value).matches()) {
                        throw error("invalid Clang target profile triple");
                    }
                    triple = value;
                }
                case "flavor" -> {
                    if (flavor != null || !(value.equals("gnu") || value.equals("link") || value.equals("darwin"))) {
                        throw error("invalid LLD target profile flavor");
                    }
                    flavor = value;
                }
                case "compile" -> compile.add(argument(value));
                case "shared" -> shared.add(argument(value));
                case "executable" -> executable.add(argument(value));
                default -> throw error("unknown target profile field " + field);
            }
        }

        private Profile finish() throws IOException {
            if (triple == null || flavor == null || compile.isEmpty() || shared.isEmpty()) {
                throw error("incomplete target profile");
            }
            return new Profile(triple, flavor, List.copyOf(compile), List.copyOf(shared), List.copyOf(executable));
        }

        private static String argument(String encoded) throws IOException {
            try {
                String value = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
                if (!value.isEmpty() && value.indexOf('\0') < 0 && value.indexOf('\n') < 0 && value.indexOf('\r') < 0) {
                    return value;
                }
            } catch (IllegalArgumentException invalidBase64) {
                // Report the profile schema error uniformly.
            }
            throw error("invalid target profile argument");
        }
    }
}

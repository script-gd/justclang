package org.scriptgd.justclang;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.scriptgd.justclang.internal.BundledArchives;

/** In-process C compilation and LLD linking through the JustClang JNI library. */
public final class JustClang {
    private static final int CLANG = 0;
    private static final int LLD = 1;
    private static final int ARCHIVE = 2;
    private static final Toolchain EMPTY_TOOLCHAIN = new Toolchain(null, null);
    private static final Pattern PROFILE_TOKEN = Pattern.compile("\\{([a-z_]+)\\}");

    private final Configuration configuration;
    private final BundledArchives archives;
    private final Map<Target, ResolvedToolchain> bundledToolchains = new EnumMap<>(Target.class);
    private final Path nativeLibrary;
    private final Path clangExecutable;

    private JustClang(Configuration configuration) throws IOException {
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        archives = new BundledArchives(configuration.cacheDirectory());
        Path configured = configuration.nativeLibrary();
        nativeLibrary = NativeBridge.load(configured != null
                ? configured : archives.nativeLibrary(Target.host()));
        clangExecutable = configuration.clangExecutable() != null
                ? configuration.clangExecutable()
                : nativeLibrary.resolveSibling(Target.host().family() == Target.Family.WINDOWS
                        ? "clang.exe" : "clang");
    }

    /** Loads the bundled native library for this JVM. */
    public static JustClang open() throws IOException {
        return open(Configuration.builder().build());
    }

    /** Loads a configured or bundled native library into this JVM. */
    public static JustClang open(Configuration configuration) throws IOException {
        return new JustClang(configuration);
    }

    public Path nativeLibrary() { return nativeLibrary; }

    public Path clangExecutable() { return clangExecutable; }

    /** Resolves any explicitly configured or bundled resources for a target. */
    public Toolchain toolchain(Target target) throws IOException {
        return resolve(Objects.requireNonNull(target, "target"), null).paths();
    }

    private record ResolvedToolchain(Toolchain paths, BundledArchives.Paths profile) {}

    private ResolvedToolchain resolve(Target target, Toolchain requestOverride) throws IOException {
        if (requestOverride != null) {
            return new ResolvedToolchain(requestOverride, null);
        }
        Toolchain configured = configuration.toolchains().get(target);
        if (configured != null) {
            return new ResolvedToolchain(configured, null);
        }
        if (!configuration.useBundledResources()) {
            return new ResolvedToolchain(EMPTY_TOOLCHAIN, null);
        }
        return resolveBundled(target);
    }

    private synchronized ResolvedToolchain resolveBundled(Target target) throws IOException {
        ResolvedToolchain cached = bundledToolchains.get(target);
        if (cached != null) {
            return cached;
        }
        BundledArchives.Paths resources = archives.resources(target);
        String expectedFlavor = switch (target.family()) {
            case LINUX -> "gnu";
            case MACOS -> "darwin";
            case WINDOWS -> "link";
        };
        if (resources.linkerFlavor() != null && !expectedFlavor.equals(resources.linkerFlavor())) {
            throw new IOException("Bundled linker dialect does not match target " + target.id());
        }
        var paths = new Toolchain(resources.resourceDir(), resources.sysroot(),
                resources.includeDirectories(), List.of(), resources.runtimeDirectory(), true);
        var resolved = new ResolvedToolchain(paths, resources);
        bundledToolchains.put(target, resolved);
        return resolved;
    }

    /** Compiles one C source file to an object file for the requested target. */
    public ToolResult compile(CompileRequest request) throws IOException {
        Objects.requireNonNull(request, "request");
        var resolved = resolve(request.target(), request.toolchain());
        var profile = resolved.profile();
        if (profile == null || profile.compileArguments().isEmpty()) {
            return runClang(compileArguments(request, resolved.paths()));
        }
        var arguments = expandProfile(profile.compileArguments(),
                Map.of("resource_dir", profilePath(profile.resourceDir()),
                       "target_root", profilePath(profile.sysroot())), List.of());
        arguments.addAll(request.arguments());
        addCompileOperation(arguments, request, profile.clangTarget());
        return runClang(arguments);
    }

    /**
     * Links a shared library or executable using the target's native LLD dialect.
     * Bundled profiles add their recorded system libraries and startup files.
     * With an explicit toolchain, supply all dependencies in the request.
     */
    public ToolResult link(LinkRequest request) throws IOException {
        Objects.requireNonNull(request, "request");
        var resolved = resolve(request.target(), request.toolchain());
        var profile = resolved.profile();
        if (profile != null) {
            var template = request.kind() == OutputKind.SHARED_LIBRARY
                    ? profile.sharedLinkArguments() : profile.executableLinkArguments();
            if (!template.isEmpty()) {
                return runLinker(flavor(request.target()), profileLinkArguments(request, profile, template));
            }
        }
        return runLinker(flavor(request.target()), linkArguments(request, resolved.paths()));
    }

    private static List<String> profileLinkArguments(
            LinkRequest request, BundledArchives.Paths profile, List<String> template) {
        Path output = request.output();
        String name = output.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        Path importLibrary = output.resolveSibling(stem + ".lib");
        if ((output.equals(importLibrary) || request.inputs().contains(importLibrary))
                && template.stream().anyMatch(arg -> arg.contains("{import_library}"))) {
            throw new IllegalArgumentException("Generated import library conflicts with another linker path: "
                    + importLibrary);
        }
        var values = Map.of(
                "target_root", profilePath(profile.sysroot()),
                "output", profilePath(output),
                "output_name", name,
                "import_library", profilePath(importLibrary));
        var objects = request.inputs().stream().map(JustClang::profilePath).toList();
        var arguments = expandProfile(template, values, objects);
        arguments.addAll(request.arguments());
        return arguments;
    }

    static List<String> expandProfile(List<String> template, Map<String, String> values, List<String> objects) {
        var arguments = new ArrayList<String>();
        for (String argument : template) {
            if (argument.equals("{objects}")) {
                arguments.addAll(objects);
                continue;
            }
            String expanded = PROFILE_TOKEN.matcher(argument).replaceAll(match -> {
                String value = values.get(match.group(1));
                if (value == null) {
                    throw new IllegalArgumentException("Unknown resource profile token: " + match.group());
                }
                return Matcher.quoteReplacement(value);
            });
            arguments.add(expanded);
        }
        return arguments;
    }

    private static String profilePath(Path path) {
        return path.toString().replace(path.getFileSystem().getSeparator(), "/");
    }

    /** Creates a static library in the target's archive format. */
    public ToolResult createArchive(ArchiveRequest request) {
        Objects.requireNonNull(request, "request");
        var arguments = new ArrayList<String>(request.objects().size() + 1);
        arguments.add(request.output().toString());
        for (Path object : request.objects()) {
            arguments.add(object.toString());
        }
        String format = switch (request.target().family()) {
            case LINUX -> "gnu";
            case MACOS -> "darwin";
            case WINDOWS -> "coff";
        };
        return invoke(ARCHIVE, arguments, format);
    }

    /** Runs an in-process Clang driver request. Pass arguments without argv[0]. */
    public ToolResult runClang(List<String> arguments) {
        return runClang(clangExecutable, arguments);
    }

    /** Runs Clang with a per-invocation driver executable identity. */
    public ToolResult runClang(Path executable, List<String> arguments) {
        return invoke(CLANG, arguments, Options.path(executable).toString());
    }

    /**
     * Runs the selected native LLD driver. Pass raw platform linker arguments
     * without argv[0]. JustClang never sends these strings to a shell.
     */
    public ToolResult runLinker(LinkerFlavor flavor, List<String> arguments) {
        Objects.requireNonNull(flavor, "flavor");
        var args = new ArrayList<String>(arguments.size() + 1);
        args.add(flavor.executable());
        args.addAll(arguments);
        return invoke(LLD, args, flavor.executable());
    }

    private static ToolResult invoke(int operation, List<String> arguments, String executable) {
        String[] nativeResult = NativeBridge.run(operation,
                Options.arguments(arguments).toArray(String[]::new), Options.argument(executable));
        if (nativeResult == null || nativeResult.length != 3
                || nativeResult[0] == null || nativeResult[2] == null
                || !("true".equals(nativeResult[1]) || "false".equals(nativeResult[1]))) {
            throw new IllegalStateException("JustClang JNI returned an invalid result");
        }
        try {
            return new ToolResult(Integer.parseInt(nativeResult[0]),
                    Boolean.parseBoolean(nativeResult[1]), nativeResult[2]);
        } catch (NumberFormatException exception) {
            throw new IllegalStateException("JustClang JNI returned an invalid exit code", exception);
        }
    }

    static List<String> compileArguments(CompileRequest request, Toolchain paths) {
        var args = new ArrayList<String>();
        if (paths.hermeticIncludes()) {
            args.add("-nostdinc");
        }
        if (paths.resourceDirectory() != null) {
            args.addAll(List.of("-resource-dir", paths.resourceDirectory().toString()));
            if (paths.hermeticIncludes()) {
                args.addAll(List.of("-isystem", paths.resourceDirectory().resolve("include").toString()));
            }
        }
        if (paths.sysroot() != null) {
            args.add("--sysroot=" + paths.sysroot());
        }
        for (Path include : paths.includeDirectories()) {
            args.addAll(List.of("-isystem", include.toString()));
        }
        args.addAll(request.arguments());
        addCompileOperation(args, request, request.target().triple());
        return args;
    }

    private static void addCompileOperation(List<String> arguments, CompileRequest request, String triple) {
        arguments.addAll(List.of("-target", triple, "-x", "c", "-c",
                "-o", request.output().toString(), request.source().toString()));
    }

    static List<String> linkArguments(LinkRequest request, Toolchain paths) {
        var args = new ArrayList<String>();
        Target target = request.target();
        String output = request.output().toString();
        boolean shared = request.kind() == OutputKind.SHARED_LIBRARY;
        switch (target.family()) {
            case LINUX -> {
                args.addAll(List.of("-m", target.isArm64() ? "aarch64linux" : "elf_x86_64"));
                if (paths.sysroot() != null) {
                    args.add("--sysroot=" + paths.sysroot());
                }
                if (shared) {
                    args.add("-shared");
                }
                args.addAll(List.of("-o", output));
            }
            case MACOS -> {
                args.addAll(List.of("-arch", target.isArm64() ? "arm64" : "x86_64",
                        "-platform_version", "macos", "11.0", "11.0"));
                if (paths.hermeticIncludes()) {
                    args.add("-Z");
                }
                if (paths.sysroot() != null) {
                    args.addAll(List.of("-syslibroot", paths.sysroot().toString()));
                }
                if (shared) {
                    args.addAll(List.of("-dylib", "-install_name", "@rpath/" + request.output().getFileName()));
                }
                args.addAll(List.of("-adhoc_codesign", "-o", output));
            }
            case WINDOWS -> {
                args.add(target.isArm64() ? "/machine:arm64" : "/machine:x64");
                if (shared) {
                    args.add("/dll");
                }
                args.add("/out:" + output);
            }
        }

        for (Path directory : paths.libraryDirectories()) {
            addLibrarySearchPath(args, target, directory);
        }
        if (paths.runtimeDirectory() != null && !paths.libraryDirectories().contains(paths.runtimeDirectory())) {
            addLibrarySearchPath(args, target, paths.runtimeDirectory());
        }
        for (Path input : request.inputs()) {
            args.add(input.toString());
        }
        args.addAll(request.arguments());
        return args;
    }

    private static void addLibrarySearchPath(List<String> args, Target target, Path path) {
        if (target.family() == Target.Family.WINDOWS) {
            args.add("/libpath:" + path);
        } else {
            args.addAll(List.of("-L", path.toString()));
        }
    }

    private static LinkerFlavor flavor(Target target) {
        return switch (target.family()) {
            case LINUX -> LinkerFlavor.ELF;
            case MACOS -> LinkerFlavor.MACH_O;
            case WINDOWS -> LinkerFlavor.COFF;
        };
    }
}

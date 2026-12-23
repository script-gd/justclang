package gd.script.justclang;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import gd.script.justclang.internal.BundledArchives;
import gd.script.justclang.llvm.LLVMContext;

/** In-process C and LLVM IR compilation and LLD linking through JustClang JNI. */
public final class JustClang {
    private static final int LLD = 1;
    private static final int ARCHIVE = 2;
    private static final int QUERY_CLANG_TARGET = 8;
    private static final Toolchain EMPTY_TOOLCHAIN = new Toolchain(null, null);
    private static final Pattern PROFILE_TOKEN = Pattern.compile("\\{([a-z_]+)\\}");

    private final Configuration configuration;
    private final BundledArchives archives;
    private final Map<Target, ResolvedToolchain> bundledToolchains = new EnumMap<>(Target.class);
    private final Path nativeLibrary;
    private final String compilerIdentity;

    private JustClang(Configuration configuration) throws IOException {
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        archives = new BundledArchives(configuration.cacheDirectory());
        Path configured = configuration.nativeLibrary();
        nativeLibrary = NativeBridge.load(configured != null
                ? configured : archives.nativeLibrary(Target.host()));
        // Clang's in-process driver resolves relative toolchain paths against this identity.
        compilerIdentity = nativeLibrary.resolveSibling(Target.host().family() == Target.Family.WINDOWS
                ? "clang.exe" : "clang").toString();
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

    /** Creates an LLVM context for building, reading and optimizing IR in this process. */
    public LLVMContext llvmContext() {
        return new LLVMContext(this);
    }

    /** Returns the effective LLVM triple used by the bundled or configured target. */
    public String llvmTargetTriple(Target target) throws IOException {
        var resolved = resolve(Objects.requireNonNull(target, "target"), null);
        var profile = resolved.profile();
        var arguments = new ArrayList<String>();
        String triple = target.triple();
        if (profile != null && profile.clangTarget() != null) {
            triple = profile.clangTarget();
            for (String argument : profile.compileArguments()) {
                if (argument.startsWith("-mmacos-version-min=")) {
                    arguments.add(argument);
                }
            }
        }
        arguments.addAll(List.of("-target", triple, "-x", "c", "-c", "-o", "-", "-"));
        var result = invoke(QUERY_CLANG_TARGET, arguments, compilerIdentity);
        if (!result.succeeded() || result.diagnostics().isBlank()) {
            throw new IOException("Unable to determine LLVM target for " + target.id()
                    + System.lineSeparator() + result.diagnostics());
        }
        return result.diagnostics();
    }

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
            case WASM -> "wasm";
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
        return runCompile(request, CompileMode.C_OBJECT);
    }

    /** Compiles one C source or header as a translation unit and writes textual LLVM IR. */
    public ToolResult emitLlvmIr(CompileRequest request) throws IOException {
        return emitLlvmIr(request, IrFormat.TEXT);
    }

    /**
     * Compiles one C source or header as a translation unit and writes LLVM IR in the selected format.
     * With {@link IrFormat#BITCODE}, pass {@code -flto=thin} to include a ThinLTO summary.
     */
    public ToolResult emitLlvmIr(CompileRequest request, IrFormat format) throws IOException {
        var mode = switch (Objects.requireNonNull(format, "format")) {
            case TEXT -> CompileMode.C_IR;
            case BITCODE -> CompileMode.C_BITCODE;
        };
        return runCompile(request, mode);
    }

    /**
     * Compiles textual LLVM IR or bitcode to an object file for the requested target.
     * Clang diagnoses a module triple that differs from the effective target as an error by default.
     * For targetless IR, pass {@code -Wno-error=override-module} to use the requested target.
     * Resolve C symbols referenced by the IR at link time with their defining objects or libraries.
     */
    public ToolResult compileLlvmIr(CompileRequest request) throws IOException {
        return runCompile(request, CompileMode.IR_OBJECT);
    }

    private ToolResult runCompile(CompileRequest request, CompileMode mode) throws IOException {
        Objects.requireNonNull(request, "request");
        var resolved = resolve(request.target(), request.toolchain());
        return invoke(mode.operation, compileArguments(request, resolved.paths(), resolved.profile(), mode),
                compilerIdentity);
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
                return invokeLinker(request.target(), profileLinkArguments(request, profile, template));
            }
        }
        return invokeLinker(request.target(), linkArguments(request, resolved.paths()));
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

    /**
     * Instruments a linked Wasm module in memory. The input is unchanged.
     * Use trusted compiler output. Debug and producer sections are stripped after selection.
     * @throws IllegalArgumentException if Binaryen rejects this input or configuration
     */
    public byte[] asyncify(byte[] module, AsyncifyOptions options) {
        Objects.requireNonNull(module, "module");
        var diagnostics = new String[1];
        byte[] output = NativeBridge.asyncify(module, options.arguments(), diagnostics);
        if (output == null) throw new IllegalArgumentException(diagnostics[0]);
        return output;
    }

    /** Transforms a linked module and reports warnings and recoverable errors through ToolResult. */
    public ToolResult asyncify(AsyncifyRequest request) throws IOException {
        Objects.requireNonNull(request, "request");
        if (Files.exists(request.output()) && Files.isSameFile(request.input(), request.output())) {
            throw new IllegalArgumentException("Asyncify input and output refer to the same file");
        }
        var diagnostics = new String[1];
        byte[] output = NativeBridge.asyncify(Files.readAllBytes(request.input()),
                request.options().arguments(), diagnostics);
        if (output != null) Files.write(request.output(), output);
        return new ToolResult(output == null ? 1 : 0, true, diagnostics[0]);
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
            case WASM -> "wasm";
        };
        return invoke(ARCHIVE, arguments, format);
    }

    private static ToolResult invokeLinker(Target target, List<String> arguments) {
        // COFF and ELF inspect paths and options in the same argument list.
        if (target.family() != Target.Family.MACOS) {
            LinkRequest.validateArguments(target, arguments);
        }
        String driver = switch (target.family()) {
            case LINUX -> "ld.lld";
            case MACOS -> "ld64.lld";
            case WINDOWS -> "lld-link";
            case WASM -> "wasm-ld";
        };
        var args = new ArrayList<String>(arguments.size() + 2);
        args.add(driver);
        if (target.family() == Target.Family.WINDOWS) {
            // COFF otherwise adds command-line arguments from LINK and _LINK_.
            args.add("/lldignoreenv");
        }
        args.addAll(arguments);
        return invoke(LLD, args, driver);
    }

    private static ToolResult invoke(int operation, List<String> arguments, String identity) {
        String[] nativeResult = NativeBridge.run(operation,
                Options.arguments(arguments).toArray(String[]::new), Options.argument(identity));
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

    enum CompileMode {
        C_OBJECT(0, "c", List.of("-c")),
        C_IR(5, "c", List.of("-S", "-emit-llvm")),
        C_BITCODE(6, "c", List.of("-c", "-emit-llvm")),
        IR_OBJECT(7, "ir", List.of("-c"));

        private final int operation;
        private final String language;
        private final List<String> flags;

        CompileMode(int operation, String language, List<String> flags) {
            this.operation = operation;
            this.language = language;
            this.flags = flags;
        }
    }

    static List<String> compileArguments(CompileRequest request, Toolchain paths,
                                         BundledArchives.Paths profile, CompileMode mode) {
        boolean bundled = profile != null && !profile.compileArguments().isEmpty();
        var args = new ArrayList<String>();
        if (mode == CompileMode.IR_OBJECT) {
            args.addAll(List.of("--no-default-config", "-Werror=override-module"));
            if (bundled) {
                // The deployment version affects the effective LLVM target triple.
                for (String argument : profile.compileArguments()) {
                    if (argument.startsWith("-mmacos-version-min=")) {
                        args.add(argument);
                    }
                }
            }
        } else if (bundled) {
            args.addAll(expandProfile(profile.compileArguments(),
                    Map.of("resource_dir", profilePath(profile.resourceDir()),
                           "target_root", profilePath(profile.sysroot())), List.of()));
        } else {
            addCResourceArguments(args, paths);
        }
        if (request.target().isWasm()) {
            if (mode != CompileMode.IR_OBJECT && request.target() == Target.WASM32) {
                args.add("-ffreestanding");
            }
            if (request.target() == Target.WASM32_EMSCRIPTEN) {
                args.addAll(List.of("-fPIC", "-mbulk-memory"));
            }
        }
        args.addAll(request.arguments());
        String triple = bundled ? profile.clangTarget() : request.target().triple();
        args.addAll(List.of("-target", triple, "-x", mode.language));
        args.addAll(mode.flags);
        args.addAll(List.of("-o", request.output().toString(), request.source().toString()));
        return args;
    }

    private static void addCResourceArguments(List<String> args, Toolchain paths) {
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
            case WASM -> {
                if (shared) args.addAll(List.of("--shared", "--experimental-pic"));
                if (request.arguments().stream().noneMatch(arg -> arg.equals("-e") || arg.equals("--entry")
                        || arg.startsWith("--entry=") || arg.equals("--no-entry"))) {
                    args.add("--no-entry");
                }
                args.addAll(List.of("-o", output));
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
}

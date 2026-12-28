package gd.script.justclang;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** End-to-end smoke test for a built JNI library or a distribution JAR. */
public final class NativeSmoke {
    private NativeSmoke() {}

    public static void main(String[] args) throws Throwable {
        if (args.length == 3 && args[0].equals("--invoke-shared")) {
            System.load(Path.of(args[1]).toAbsolutePath().toString());
            int actual = invokeFixture();
            if (actual != Integer.parseInt(args[2])) {
                throw new AssertionError("Unexpected return from " + args[1] + ": " + actual);
            }
            return;
        }
        if (args.length > 1) {
            throw new IllegalArgumentException("Usage: NativeSmoke [native-library]");
        }
        boolean bundled = args.length == 0;
        JustClang tools = bundled
                ? JustClang.open()
                : JustClang.open(Configuration.builder()
                        .nativeLibrary(Path.of(args[0]))
                        .useBundledNative(false)
                        .useBundledResources(false)
                        .build());
        Target host = Target.host();
        Path work = Files.createTempDirectory("justclang smoke ");
        try {
            String beforeRecovery = signalState();
            testRecovery(tools, host, work);
            IrNativeSmoke.testCore(tools, work);
            ThinLtoWriterSmoke.test(tools, Files.createDirectory(work.resolve("thin-writer")));
            checkSignals(beforeRecovery, "diagnostic recovery");
            for (Target target : Target.values()) {
                ThinLtoSmoke.test(tools, target, bundled,
                        Files.createDirectory(work.resolve("thin-" + target.id())));
                if (target.isWasm()) {
                    WasmSmoke.test(tools, target, bundled, Files.createDirectory(work.resolve(target.id())));
                    continue;
                }
                if (!bundled && target != host) {
                    continue;
                }
                testTarget(tools, target, host, bundled, Files.createDirectory(work.resolve(target.id())));
            }
        } finally {
            removeTree(work);
        }
    }

    private static void testRecovery(JustClang tools, Target host, Path work) throws IOException {
        Path source = work.resolve("syntax-error.c");
        Files.writeString(source, "int broken( {\n", StandardCharsets.UTF_8);
        var result = tools.compile(new CompileRequest(host, source, work.resolve("broken.o"),
                new Toolchain(null, null), List.of("-ffreestanding")));
        checkRecoverableFailure(result, "Clang syntax error");

        Path invalidIr = work.resolve("syntax-error.ll");
        Files.writeString(invalidIr, "define i32 @broken( {\n");
        var irResult = tools.compileLlvmIr(new CompileRequest(host, invalidIr, work.resolve("broken-ir.o"),
                new Toolchain(null, null), List.of()));
        checkRecoverableFailure(irResult, "LLVM IR syntax error");

        Path otherTarget = work.resolve("different-target.ll");
        Target differentArchitecture = host.isArm64() ? Target.LINUX_X64 : Target.LINUX_ARM64;
        Files.writeString(otherTarget, """
                target triple = "%s"
                define i32 @fixture() { ret i32 0 }
                """.formatted(differentArchitecture.triple()));
        var wrongTargetResult = tools.compileLlvmIr(new CompileRequest(host, otherTarget,
                work.resolve("different-target.o"), new Toolchain(null, null), List.of()));
        checkRecoverableFailure(wrongTargetResult, "LLVM IR target mismatch");
        checkRecoverableFailure(tools.emitThinLtoBitcode(new CompileRequest(host, otherTarget,
                work.resolve("different-target.bc"), List.of("-O2"))), "ThinLTO target mismatch");

        var linkResult = tools.link(new LinkRequest(host, OutputKind.SHARED_LIBRARY,
                work.resolve("broken-library"), List.of(work.resolve("missing-object.o")),
                new Toolchain(null, null), List.of()));
        checkRecoverableFailure(linkResult, "LLD missing object");
    }

    private static void testTarget(JustClang tools, Target target, Target host,
                                   boolean bundled, Path work) throws Throwable {
        Toolchain paths = tools.toolchain(target);
        String beforeTools = signalState();
        Path runtime = paths.runtimeDirectory();
        Path machSystem = null;
        if (target.family() == Target.Family.MACOS && !bundled) {
            machSystem = writeMachSystemStub(work);
        }
        if (bundled && (!Files.isDirectory(paths.resourceDirectory().resolve("include"))
                || !Files.isDirectory(runtime))) {
            throw new AssertionError("Missing bundled target resources for " + target.id());
        }

        Path source = work.resolve("shared fixture.c");
        Path ir = work.resolve("shared fixture.ll");
        Path object = work.resolve("shared fixture.o");
        Path shared = work.resolve(switch (target.family()) {
            case LINUX -> "libshared.so";
            case MACOS -> "libshared.dylib";
            case WINDOWS -> "shared.dll";
            case WASM -> throw new AssertionError(target);
        });
        Files.writeString(source, sharedSource(target, bundled) + """
                extern int justclang_ir(int value);
                extern int enter_O1(int), outside_O1(int);
                extern int enter_O2(int), outside_O2(int);
                extern int enter_Os(int), outside_Os(int);

                static int in_scope;
                static int outside_calls;

                void set_scope(int active) { in_scope = active; }
                int scoped_external(int value) {
                    return value + (in_scope ? 2 : ++outside_calls);
                }

                static int check_scope(int (*enter)(int), int (*outside)(int)) {
                    outside_calls = 0;
                    return enter(19) == 42 && outside_calls == 0 &&
                           outside(19) == 41 && outside_calls == 2;
                }

                /* JNI's two implicit arguments are unused opaque pointers. */
                #ifdef _WIN32
                __declspec(dllexport)
                #endif
                int Java_gd_script_justclang_NativeSmoke_invokeFixture(void *env, void *type) {
                    (void) env;
                    (void) type;
                    if (justclang_ir(41) != 42 || justclang_ir(-2) != 2) {
                        return -1;
                    }
                    if (!check_scope(enter_O1, outside_O1)) return -2;
                    if (!check_scope(enter_O2, outside_O2)) return -3;
                    if (!check_scope(enter_Os, outside_Os)) return -4;
                    return (int) justclang_smoke();
                }
                """, StandardCharsets.UTF_8);
        Path include = Files.createDirectory(work.resolve("custom headers"));
        Path header = include.resolve("helper.h");
        Files.writeString(header, """
                #if __clang_major__ != 22 || __clang_minor__ != 1 || __clang_patchlevel__ != 8
                #error Expected the embedded Clang 22.1.8 toolchain
                #endif
                int justclang_helper(void);
                """);
        var codeGenArgs = new ArrayList<>(List.of("-O1"));
        if (target.family() != Target.Family.WINDOWS) {
            codeGenArgs.add("-fPIC");
        }
        var compileArgs = new ArrayList<>(codeGenArgs);
        compileArgs.addAll(List.of("-ffreestanding", "-I", include.toString()));
        Path headerIr = work.resolve("helper header.ll");
        check(tools.emitLlvmIr(new CompileRequest(target, header, headerIr, compileArgs)),
                target + " standalone header IR generation");
        if (!Files.readString(headerIr).contains("target triple =")) {
            throw new AssertionError("Expected textual LLVM IR for " + header);
        }
        check(tools.emitLlvmIr(new CompileRequest(target, source, ir, compileArgs)),
                target + " shared-library text IR generation");
        if (!Files.readString(ir).contains("@justclang_helper(")) {
            throw new AssertionError("Missing header declaration in shared-library IR: " + ir);
        }
        check(tools.compileLlvmIr(new CompileRequest(target, ir, object, codeGenArgs)),
                target + " text IR object compilation");
        Path javaObject = IrNativeSmoke.compileFixture(tools, target, ir, work, codeGenArgs);

        Path helperSource = work.resolve("archive helper.c");
        Path helperObject = work.resolve("archive helper.o");
        Path staticLibrary = work.resolve(target.family() == Target.Family.WINDOWS ? "helper.lib" : "libhelper.a");
        Files.writeString(helperSource, """
                #include "helper.h"
                int justclang_helper(void) { return 42; }
                """);
        check(tools.compile(new CompileRequest(target, helperSource, helperObject, compileArgs)),
                target + " static library object compilation");
        check(tools.createArchive(new ArchiveRequest(target, staticLibrary, List.of(helperObject))),
                target + " static library creation");

        var sharedInputs = new ArrayList<>(List.of(object, javaObject, staticLibrary));
        sharedInputs.addAll(IrStackScopedCallCSESmoke.compileFixtures(tools, target, work, codeGenArgs));
        List<String> sharedFlags = List.of();
        if (!bundled) {
            sharedFlags = switch (target.family()) {
                case LINUX -> List.of("-z", "defs");
                case MACOS -> {
                    sharedInputs.add(machSystem);
                    yield List.of();
                }
                case WINDOWS -> List.of("/noentry", "/nodefaultlib");
                case WASM -> throw new AssertionError(target);
            };
        }
        check(tools.link(new LinkRequest(target, OutputKind.SHARED_LIBRARY, shared, sharedInputs, sharedFlags)),
                target + " shared library link");
        checkMachine(shared, target);

        Path program = work.resolve("program.c");
        Path programBitcode = work.resolve("program.bc");
        Path programObject = work.resolve("program.o");
        Path executable = work.resolve(target.family() == Target.Family.WINDOWS ? "program.exe" : "program");
        Files.writeString(program, executableSource(target, bundled), StandardCharsets.UTF_8);
        var executableCompileFlags = bundled ? List.of("-O1", "-fno-builtin") : List.of("-ffreestanding", "-O1");
        check(tools.emitLlvmIr(new CompileRequest(target, program, programBitcode, executableCompileFlags),
                IrFormat.BITCODE), target + " executable bitcode generation");
        checkBitcode(programBitcode);
        testThinLto(tools, target, program, executableCompileFlags, work);
        check(tools.compileLlvmIr(new CompileRequest(target, programBitcode, programObject, List.of("-O1"))),
                target + " bitcode object compilation");

        var executableInputs = new ArrayList<>(List.of(programObject));
        List<String> executableFlags = List.of();
        if (!bundled) {
            executableFlags = switch (target.family()) {
                case LINUX -> List.of("-static", "-e", "_start");
                case MACOS -> {
                    executableInputs.add(machSystem);
                    yield List.of();
                }
                case WINDOWS -> List.of("/entry:justclang_start", "/subsystem:console", "/nodefaultlib");
                case WASM -> throw new AssertionError(target);
            };
        }
        check(tools.link(new LinkRequest(target, OutputKind.EXECUTABLE, executable,
                executableInputs, executableFlags)), target + " executable link");
        checkMachine(executable, target);
        checkSignals(beforeTools, target.id());

        if (target == host) {
            invokeShared(shared, target, !bundled ? 42 : target.family() == Target.Family.WINDOWS ? 43 : 49);
            if (bundled || target.family() != Target.Family.WINDOWS) {
                Process programProcess = new ProcessBuilder(executable.toString()).inheritIO().start();
                if (!programProcess.waitFor(15, TimeUnit.SECONDS)) {
                    programProcess.destroyForcibly();
                    throw new AssertionError("Timed out running linked executable: " + executable);
                }
                if (programProcess.exitValue() != 0) {
                    throw new AssertionError("Linked executable failed with status " + programProcess.exitValue());
                }
            }
        }
        System.out.println("JustClang LLVM IR, object, static and shared library, and executable OK: " + target.id());
    }

    private static native int invokeFixture();

    static void invokeShared(Path library, Target target, int expected)
            throws IOException, InterruptedException {
        String javaExecutable = target.family() == Target.Family.WINDOWS ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", javaExecutable);
        // A child VM releases its handle before the temporary directory is deleted.
        Process child = new ProcessBuilder(java.toString(), "--enable-native-access=ALL-UNNAMED",
                "-cp", System.getProperty("java.class.path"), NativeSmoke.class.getName(),
                "--invoke-shared", library.toString(), Integer.toString(expected)).inheritIO().start();
        if (!child.waitFor(30, TimeUnit.SECONDS)) {
            child.destroyForcibly().waitFor();
            throw new AssertionError("Timed out invoking linked shared library: " + library);
        }
        if (child.exitValue() != 0) {
            throw new AssertionError("Linked shared library failed with status " + child.exitValue());
        }
    }

    private static String sharedSource(Target target, boolean bundled) {
        if (!bundled) {
            return """
                    #include "helper.h"
                    #ifdef _WIN32
                    __declspec(dllexport)
                    #endif
                    int justclang_smoke(void) { return justclang_helper(); }
                    """;
        }
        if (target.family() == Target.Family.WINDOWS) {
            return """
                    #include <stdint.h>
                    __declspec(dllimport) unsigned long __stdcall GetCurrentProcessId(void);
                    #include "helper.h"
                    __declspec(dllexport) uint32_t justclang_smoke(void) {
                    #ifdef __aarch64__
                        char *code = (char *)justclang_smoke;
                        __builtin___clear_cache(code, code + 4);
                    #endif
                        return (GetCurrentProcessId() != 0) + (uint32_t) justclang_helper();
                    }
                    """;
        }
        return """
                #include <stdint.h>
                #include <string.h>
                #include "helper.h"
                uint32_t justclang_smoke(void) {
                    return (uint32_t) strlen("fixture") + (uint32_t) justclang_helper();
                }
                """;
    }

    private static String executableSource(Target target, boolean bundled) {
        if (bundled) {
            return """
                    #include <string.h>
                    int main(int argc, char **argv) {
                    #if defined(_WIN32) && defined(__aarch64__)
                        char *code = (char *)main;
                        __builtin___clear_cache(code, code + 4);
                    #endif
                        return argc < 1 || strlen(argv[0]) == 0;
                    }
                    """;
        }
        return switch (target.family()) {
            case LINUX -> """
                    void _start(void) {
                    #ifdef __aarch64__
                        __asm__ volatile("mov x8, #93\\n\\tmov x0, #0\\n\\tsvc #0" ::: "x8", "x0", "memory");
                    #else
                        __asm__ volatile("xor %%edi, %%edi\\n\\tmov $60, %%eax\\n\\tsyscall" ::: "rax", "rdi", "rcx", "r11", "memory");
                    #endif
                        __builtin_unreachable();
                    }
                    """;
            case MACOS -> "int main(void) { return 0; }\n";
            case WASM -> throw new AssertionError(target);
            case WINDOWS -> "int justclang_start(void) { return 0; }\n";
        };
    }

    static Path writeMachSystemStub(Path work) throws IOException {
        Path stub = work.resolve("libSystem.tbd");
        Files.writeString(stub, """
                --- !tapi-tbd
                tbd-version: 4
                targets: [ x86_64-macos, arm64-macos ]
                install-name: '/usr/lib/libSystem.B.dylib'
                ...
                """, StandardCharsets.UTF_8);
        return stub;
    }

    private static void testThinLto(JustClang tools, Target target, Path source, List<String> flags, Path work)
            throws IOException {
        Path bitcode = work.resolve("thin.bc");
        Path object = work.resolve("thin.o");
        var thinFlags = new ArrayList<>(flags);
        thinFlags.add("-flto=thin");
        checkRecoverableFailure(tools.compile(new CompileRequest(target, source, object, thinFlags)),
                "ThinLTO on C object output");
        checkRecoverableFailure(tools.emitLlvmIr(new CompileRequest(target, source, work.resolve("thin.ll"), thinFlags)),
                "ThinLTO on textual IR output");
        for (var disallowed : List.of(List.of("-flto"), List.of("-flto=full"), List.of("-Xclang", "-flto-unit"))) {
            checkRecoverableFailure(tools.emitLlvmIr(new CompileRequest(target, source, bitcode, disallowed),
                    IrFormat.BITCODE), "unsupported bitcode options " + disallowed);
        }
        check(tools.emitLlvmIr(new CompileRequest(target, source, bitcode, thinFlags), IrFormat.BITCODE),
                target + " ThinLTO bitcode generation");
        checkBitcode(bitcode);
        try (var context = tools.llvmContext(); var module = context.parseModule(bitcode)) {
            module.verify();
            if (module.getModuleFlag("EnableSplitLTOUnit") == null || module.getModuleFlag("ThinLTO") != null) {
                throw new AssertionError("Expected Clang ThinLTO module flags for " + target);
            }
        }
        checkRecoverableFailure(tools.compileLlvmIr(new CompileRequest(target, bitcode, object, List.of("-flto=thin"))),
                "ThinLTO on IR object output");
        check(tools.compileLlvmIr(new CompileRequest(target, bitcode, object, List.of("-O1"))),
                target + " object compilation from ThinLTO bitcode");
    }

    private static void checkBitcode(Path path) throws IOException {
        var bytes = ByteBuffer.wrap(Files.readAllBytes(path)).order(ByteOrder.LITTLE_ENDIAN);
        if (bytes.remaining() < Integer.BYTES) {
            throw new AssertionError("Truncated LLVM bitcode: " + path);
        }
        int magic = bytes.getInt();
        if (magic != 0xdec04342 && magic != 0x0b17c0de) {
            throw new AssertionError("Unexpected LLVM bitcode magic: " + path);
        }
    }

    static void checkMachine(Path path, Target target) throws IOException {
        var bytes = ByteBuffer.wrap(Files.readAllBytes(path)).order(ByteOrder.LITTLE_ENDIAN);
        boolean valid = switch (target.family()) {
            case LINUX -> bytes.getInt(0) == 0x464c457f
                    && Short.toUnsignedInt(bytes.getShort(18)) == (target.isArm64() ? 183 : 62);
            case MACOS -> bytes.getInt(0) == 0xfeedfacf
                    && bytes.getInt(4) == (target.isArm64() ? 0x0100000c : 0x01000007);
            case WASM -> bytes.getInt(0) == 0x6d736100 && bytes.getInt(4) == 1;
            case WINDOWS -> {
                int peOffset = bytes.getInt(0x3c);
                yield Short.toUnsignedInt(bytes.getShort(0)) == 0x5a4d
                        && bytes.getInt(peOffset) == 0x00004550
                        && Short.toUnsignedInt(bytes.getShort(peOffset + 4))
                                == (target.isArm64() ? 0xaa64 : 0x8664);
            }
        };
        if (!valid) {
            throw new AssertionError("Unexpected binary format or architecture for " + target.id() + ": " + path);
        }
    }

    private static String signalState() {
        String[] snapshot = NativeBridge.run(4, new String[0], "");
        if (snapshot == null || snapshot.length != 3
                || !"0".equals(snapshot[0]) || !"true".equals(snapshot[1])
                || snapshot[2] == null || snapshot[2].isBlank()) {
            throw new AssertionError("Unable to inspect host signal settings");
        }
        return snapshot[2];
    }

    private static void checkSignals(String before, String operation) {
        String after = signalState();
        if (!before.equals(after)) {
            throw new AssertionError("Host signal settings changed during " + operation
                    + System.lineSeparator() + before + System.lineSeparator() + after);
        }
    }

    private static void checkRecoverableFailure(ToolResult result, String description) {
        if (result.succeeded() || !result.canRunAgain() || result.diagnostics().isBlank()) {
            throw new AssertionError("Expected recoverable diagnostics from " + description + ": " + result);
        }
    }

    private static void check(ToolResult result, String operation) {
        if (!result.succeeded()) {
            throw new AssertionError(operation + " failed with status "
                    + result.exitCode() + System.lineSeparator() + result.diagnostics());
        }
    }

    private static void removeTree(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}

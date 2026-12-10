package org.scriptgd.justclang;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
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
            checkSignals(beforeRecovery, "diagnostic recovery");
            for (Target target : Target.values()) {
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
        Path object = work.resolve("shared fixture.o");
        Path shared = work.resolve(switch (target.family()) {
            case LINUX -> "libshared.so";
            case MACOS -> "libshared.dylib";
            case WINDOWS -> "shared.dll";
        });
        Files.writeString(source, sharedSource(target, bundled), StandardCharsets.UTF_8);
        var compileArgs = new ArrayList<>(List.of("-ffreestanding", "-O1"));
        if (target.family() != Target.Family.WINDOWS) {
            compileArgs.add("-fPIC");
        }
        check(tools.compile(new CompileRequest(target, source, object, compileArgs)),
                target + " shared object compilation");

        Path helperSource = work.resolve("archive helper.c");
        Path helperObject = work.resolve("archive helper.o");
        Path staticLibrary = work.resolve(target.family() == Target.Family.WINDOWS ? "helper.lib" : "libhelper.a");
        Files.writeString(helperSource, "int justclang_helper(void) { return 42; }\n", StandardCharsets.UTF_8);
        check(tools.compile(new CompileRequest(target, helperSource, helperObject, compileArgs)),
                target + " static library object compilation");
        check(tools.createArchive(new ArchiveRequest(target, staticLibrary, List.of(helperObject))),
                target + " static library creation");

        var sharedInputs = new ArrayList<>(List.of(object, staticLibrary));
        List<String> sharedFlags = List.of();
        if (!bundled) {
            sharedFlags = switch (target.family()) {
                case LINUX -> List.of("-z", "defs");
                case MACOS -> {
                    sharedInputs.add(machSystem);
                    yield List.of();
                }
                case WINDOWS -> List.of("/noentry", "/nodefaultlib");
            };
        }
        check(tools.link(new LinkRequest(target, OutputKind.SHARED_LIBRARY, shared, sharedInputs, sharedFlags)),
                target + " shared library link");
        checkMachine(shared, target);

        Path program = work.resolve("program.c");
        Path programObject = work.resolve("program.o");
        Path executable = work.resolve(target.family() == Target.Family.WINDOWS ? "program.exe" : "program");
        Files.writeString(program, executableSource(target, bundled), StandardCharsets.UTF_8);
        var executableCompileFlags = bundled ? List.of("-O1", "-fno-builtin") : List.of("-ffreestanding", "-O1");
        check(tools.compile(new CompileRequest(target, program, programObject, executableCompileFlags)),
                target + " executable object compilation");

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
            };
        }
        check(tools.link(new LinkRequest(target, OutputKind.EXECUTABLE, executable,
                executableInputs, executableFlags)), target + " executable link");
        checkMachine(executable, target);
        checkSignals(beforeTools, target.id());

        if (target == host) {
            invokeShared(shared, target, bundled);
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
        System.out.println("JustClang object, static and shared library, and executable OK: " + target.id());
    }

    private static void invokeShared(Path library, Target target, boolean bundled) throws Throwable {
        try (Arena scope = Arena.ofConfined()) {
            var lookup = SymbolLookup.libraryLookup(library, scope);
            var entry = lookup.find("justclang_smoke").orElseThrow();
            var call = Linker.nativeLinker().downcallHandle(entry, FunctionDescriptor.of(ValueLayout.JAVA_INT));
            int actual = (int) call.invokeExact();
            int expected = !bundled ? 42 : target.family() == Target.Family.WINDOWS ? 43 : 49;
            if (actual != expected) {
                throw new AssertionError("Unexpected return from " + library + ": " + actual);
            }
        }
    }

    private static String sharedSource(Target target, boolean bundled) {
        if (!bundled) {
            return """
                    int justclang_helper(void);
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
                    int justclang_helper(void);
                    __declspec(dllexport) uint32_t justclang_smoke(void) {
                        return (GetCurrentProcessId() != 0) + (uint32_t) justclang_helper();
                    }
                    """;
        }
        return """
                #include <stdint.h>
                #include <string.h>
                int justclang_helper(void);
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
            case WINDOWS -> "int justclang_start(void) { return 0; }\n";
        };
    }

    private static Path writeMachSystemStub(Path work) throws IOException {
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

    private static void checkMachine(Path path, Target target) throws IOException {
        var bytes = ByteBuffer.wrap(Files.readAllBytes(path)).order(ByteOrder.LITTLE_ENDIAN);
        boolean valid = switch (target.family()) {
            case LINUX -> bytes.getInt(0) == 0x464c457f
                    && Short.toUnsignedInt(bytes.getShort(18)) == (target.isArm64() ? 183 : 62);
            case MACOS -> bytes.getInt(0) == 0xfeedfacf
                    && bytes.getInt(4) == (target.isArm64() ? 0x0100000c : 0x01000007);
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

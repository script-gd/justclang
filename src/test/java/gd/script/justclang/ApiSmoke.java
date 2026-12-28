package gd.script.justclang;

import gd.script.justclang.llvm.BasicBlock;
import gd.script.justclang.llvm.Function;
import gd.script.justclang.llvm.IRBuilder;
import gd.script.justclang.llvm.Instruction;
import gd.script.justclang.llvm.LLVMContext;
import gd.script.justclang.llvm.Module;
import gd.script.justclang.llvm.Type;
import gd.script.justclang.llvm.User;
import gd.script.justclang.llvm.Value;

import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.List;

import static gd.script.justclang.JustClang.CompileMode.*;

public final class ApiSmoke {
    private ApiSmoke() {}

    public static void main(String[] ignored) throws ReflectiveOperationException {
        checkLibraryEntryPoints();
        checkLlvmFacade();
        var root = Path.of("test sdk 日本語").toAbsolutePath();
        var source = root.resolve("source.c");
        var object = root.resolve("source.o");
        var paths = new Toolchain(root.resolve("clang"), root.resolve("sysroot"),
                List.of(root.resolve("include")), List.of(root.resolve("lib")),
                root.resolve("runtime"), true);
        check(Target.host("Windows 11", "aarch64") == Target.WINDOWS_ARM64,
                "ARM64 on Windows");
        check(Target.host("Mac OS X", "x86_64") == Target.MACOS_X64,
                "macOS x64 on an Intel JVM");
        for (Target target : Target.values()) {
            check(Target.fromId(target.id()) == target, target.id());
            var cRequest = new CompileRequest(target, source, object, paths, List.of("-std=c23", "-O2"));
            var compile = JustClang.compileArguments(cRequest, paths, null, C_OBJECT);
            check(compile.containsAll(List.of(target.triple(), "-std=c23", "-O2", "-nostdinc",
                    paths.resourceDirectory().resolve("include").toString(),
                    paths.includeDirectories().getFirst().toString(),
                    source.toString(), object.toString())), "compile arguments for " + target);
            var ir = root.resolve("source.ll");
            var emitText = JustClang.compileArguments(new CompileRequest(target, source, ir, paths,
                    List.of("-std=c23")), paths, null, C_IR);
            var bitcode = root.resolve("source.bc");
            var emitBitcode = JustClang.compileArguments(new CompileRequest(target, source, bitcode, paths,
                    List.of("-std=c23")), paths, null, C_BITCODE);
            check(emitText.containsAll(List.of("-x", "c", "-S", "-emit-llvm", ir.toString()))
                    && !emitText.contains("-c"), "textual IR arguments for " + target);
            check(emitBitcode.containsAll(List.of("-x", "c", "-c", "-emit-llvm", bitcode.toString()))
                    && !emitBitcode.contains("-S"), "bitcode arguments for " + target);
            var lower = JustClang.compileArguments(new CompileRequest(target, ir, object, paths,
                    List.of("-O2")), paths, null, IR_OBJECT);
            check(lower.containsAll(List.of(target.triple(), "-x", "ir", "-c", "-O2",
                    "-Werror=override-module", ir.toString(), object.toString()))
                    && !lower.contains("-emit-llvm") && !lower.contains("-isystem"),
                    "IR object arguments for " + target);
            var thin = JustClang.compileArguments(new CompileRequest(target, ir, bitcode, paths,
                    List.of("-O2")), paths, null, IR_THIN_BITCODE);
            check(thin.containsAll(List.of(target.triple(), "-x", "ir", "-c", "-O2",
                    "-Werror=override-module", "-emit-llvm", "-flto=thin", ir.toString(), bitcode.toString()))
                    && !thin.contains("-isystem") && !thin.contains("-S"), "ThinLTO IR for " + target);
            for (String mode : List.of("-flto", "-flto=full", "-fno-lto")) {
                expectIllegalArgument(() -> JustClang.compileArguments(
                        new CompileRequest(target, ir, bitcode, List.of(mode)), paths, null, IR_THIN_BITCODE));
            }
            var output = root.resolve("out.shared");
            var original = new LinkRequest(target, OutputKind.SHARED_LIBRARY, output, List.of(bitcode),
                    paths, List.of("existing"));
            var cache = root.resolve("cache dir");
            var cached = JustClang.withThinLtoCache(original, cache);
            var path = cache.toString().replace(cache.getFileSystem().getSeparator(), "/");
            var expected = switch (target.family()) {
                case LINUX, WASM -> List.of("existing", "--thinlto-cache-dir=" + path);
                case MACOS -> List.of("existing", "-cache_path_lto", path);
                case WINDOWS -> List.of("existing", "/lldltocache:" + path);
            };
            check(cached.arguments().equals(expected) && cached.toolchain() == paths
                    && original.arguments().equals(List.of("existing")), "cache arguments for " + target);
            expectIllegalArgument(() -> JustClang.withThinLtoCache(cached, cache));
            var link = JustClang.linkArguments(new LinkRequest(target, OutputKind.SHARED_LIBRARY,
                    output, List.of(object), paths, List.of()), paths);
            check(link.contains(object.toString()), "explicit object input for " + target);
            switch (target.family()) {
                case LINUX -> check(link.contains("-shared") && link.contains(output.toString()),
                        "ELF shared output");
                case MACOS -> check(link.contains("-dylib") && link.contains(output.toString()),
                        "Mach-O shared output");
                case WASM -> check(link.containsAll(List.of("--no-entry", "--shared",
                        "--experimental-pic", output.toString())), "Wasm side module");
                case WINDOWS -> check(link.contains("/dll") && link.contains("/out:" + output),
                        "COFF shared output");
            }
        }
        check(!new ToolResult(0, false, "").succeeded(), "native poison signal");
        expectIllegalArgument(() -> new CompileRequest(Target.LINUX_X64, source, source));
        expectIllegalArgument(() -> new ArchiveRequest(Target.LINUX_X64, object, List.of(object)));
        expectIllegalArgument(() -> Configuration.builder().useBundledNative(false).build());
        checkInProcessLinkOptions(root.resolve("binary"), object);
        expectIllegalArgument(() -> new AsyncifyRequest(object, object));
        expectIllegalArgument(() -> AsyncifyOptions.builder().addFunction("@names"));
        expectIllegalArgument(() -> AsyncifyOptions.builder().onlyFunction("f").addFunction("g").build());
        expectIllegalArgument(() -> AsyncifyOptions.builder().ignoreImports(true).addImport("env.f").build());
        var entry = JustClang.linkArguments(new LinkRequest(Target.WASM32, OutputKind.EXECUTABLE,
                root.resolve("test.wasm"), List.of(object), List.of("--entry=start")), paths);
        check(!entry.contains("--no-entry") && entry.contains("--entry=start"), "Wasm explicit entry");
        System.out.println("JUSTCLANG_API_SMOKE_OK");
    }

    private static void checkLibraryEntryPoints() {
        for (var type : List.of(JustClang.class, Configuration.class, Configuration.Builder.class)) {
            for (var method : type.getMethods()) {
                String name = method.getName();
                check(!List.of("runClang", "runLinker", "clangExecutable", "main").contains(name),
                        "Unexpected CLI entry point: " + method);
            }
        }
    }

    private static void checkLlvmFacade() throws ReflectiveOperationException {
        check(JustClang.class.getMethod("llvmContext").getReturnType() == LLVMContext.class,
                "JustClang LLVM context factory");
        for (var type : List.of(LLVMContext.class, Module.class, IRBuilder.class)) {
            check(AutoCloseable.class.isAssignableFrom(type), "owner can close " + type.getName());
        }
        check(Value.class.isAssignableFrom(BasicBlock.class) && Value.class.isAssignableFrom(Function.class)
                && User.class.isAssignableFrom(Instruction.class), "LLVM value hierarchy");
        check(IRBuilder.class.getMethod("createAdd", Value.class, Value.class).getReturnType() == Value.class,
                "IRBuilder reports the type that can contain a folded constant");
        for (var type : List.of(LLVMContext.class, Module.class, IRBuilder.class, Function.class,
                BasicBlock.class, Type.class, Value.class)) {
            for (var method : type.getDeclaredMethods()) {
                int modifiers = method.getModifiers();
                check(!Modifier.isPublic(modifiers) || !Modifier.isNative(modifiers),
                        "native method leaked into the LLVM facade: " + method);
            }
        }
    }

    private static void checkInProcessLinkOptions(Path output, Path object) {
        for (Target target : Target.values()) {
            for (List<String> options : List.of(List.of("@args.rsp"), List.of("-flavor", "link"))) {
                expectIllegalArgument(() -> new LinkRequest(
                        target, OutputKind.EXECUTABLE, output, List.of(object), options));
            }
        }
        for (String emulation : List.of("i386pe", "i386pep", "thumb2pe", "arm64pe", "arm64ecpe")) {
            expectIllegalArgument(() -> new LinkRequest(Target.LINUX_X64, OutputKind.EXECUTABLE,
                    output, List.of(object), List.of("-m", emulation)));
        }
        for (String option : List.of(
                "/MaNiFeStInPuT:input.manifest", "-MANIFESTINPUT:input.manifest",
                "/?manifestinput:input.manifest", "-?MaNiFeStInPuT:input.manifest")) {
            expectIllegalArgument(() -> new LinkRequest(Target.WINDOWS_X64, OutputKind.EXECUTABLE,
                    output, List.of(object), List.of(option)));
        }
        new LinkRequest(Target.WINDOWS_X64, OutputKind.EXECUTABLE,
                output, List.of(object), List.of("/manifest:embed"));
    }

    private static void expectIllegalArgument(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected IllegalArgumentException");
    }

    private static void check(boolean test, String description) {
        if (!test) {
            throw new AssertionError(description);
        }
    }
}

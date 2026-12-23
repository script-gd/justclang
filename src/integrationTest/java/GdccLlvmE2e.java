import gd.script.justclang.CompileRequest;
import gd.script.justclang.Configuration;
import gd.script.justclang.IrFormat;
import gd.script.justclang.JustClang;
import gd.script.justclang.LinkRequest;
import gd.script.justclang.OutputKind;
import gd.script.justclang.Target;
import gd.script.justclang.ToolResult;
import gd.script.justclang.llvm.BasicBlock;
import gd.script.justclang.llvm.ConstantInt;
import gd.script.justclang.llvm.Function;
import gd.script.justclang.llvm.FunctionType;
import gd.script.justclang.llvm.Linkage;
import gd.script.justclang.llvm.OptimizationLevel;
import gd.script.justclang.llvm.PassBuilder;
import gd.script.justclang.llvm.Type;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** Compiles and optimizes the real generated GDCC project through the packaged Java API. */
public final class GdccLlvmE2e {
    private static final List<String> SOURCES = List.of("entry.c", "include/godot/godot_binding.c",
            "include/gdcc/minicoro.c", "include/gdcc/gdcc_coroutine.c", "include/gdcc/gdcc_hrx.c");
    private static final String ENTRY = "gdextension_entry";
    private static final String ADJUST = "justclang_llvm_adjust";
    private static final String COROUTINE_CHECK = """
            #include <stdio.h>
            #include "minicoro.h"

            extern int justclang_llvm_adjust(int value);
            static int value;

            static void invoke_java_ir(mco_coro *coroutine) {
                (void)coroutine;
                value = justclang_llvm_adjust(25);
            }

            int main(void) {
                mco_desc description = mco_desc_init(invoke_java_ir, 0);
                mco_coro *coroutine = NULL;
                if (mco_create(&coroutine, &description) != MCO_SUCCESS ||
                    mco_resume(coroutine) != MCO_SUCCESS ||
                    mco_status(coroutine) != MCO_DEAD ||
                    mco_destroy(coroutine) != MCO_SUCCESS || value != 42) {
                    return 1;
                }
                printf("GDCC_IR_EXEC_PASS::value=%d\\n", value);
                return 0;
            }
            """;

    public static void main(String[] args) throws Exception {
        if (args.length != 2 && args.length != 3) {
            throw new IllegalArgumentException("Expected the probe checkout, work directory and optional JNI library");
        }
        var probe = Path.of(args[0]).toAbsolutePath();
        var work = Path.of(args[1]).toAbsolutePath();
        var configuration = Configuration.builder().cacheDirectory(work.resolve("cache"));
        if (args.length == 3) {
            configuration.nativeLibrary(Path.of(args[2]));
        }
        var clang = JustClang.open(configuration.build());
        for (Target target : Target.values()) {
            if (!target.isWasm()) build(clang, target, probe, work);
        }
    }

    private static void build(JustClang clang, Target target, Path probe, Path work) throws IOException {
        var fixture = target == Target.WINDOWS_ARM64 ? work.resolve("windows-arm64-fixture") : probe.resolve("fixture");
        var directory = Files.createDirectories(work.resolve("output").resolve(target.id()));
        var objects = new ArrayList<Path>();
        for (String source : SOURCES) {
            objects.add(compile(clang, target, fixture, fixture.resolve(source), directory));
        }
        if (target == Target.WINDOWS_ARM64) {
            var runtime = probe.resolve("probes/clang_zig_win_arm64_runtime.c");
            objects.add(compile(clang, target, fixture, runtime, directory));
        }
        objects.add(buildFunction(clang, target, directory));
        String suffix = switch (target.family()) {
            case LINUX -> ".so";
            case MACOS -> ".dylib";
            case WINDOWS -> ".dll";
            case WASM -> throw new AssertionError(target);
        };
        var library = directory.resolve("libgdcc_probe" + suffix);
        check(clang.link(new LinkRequest(target, OutputKind.SHARED_LIBRARY, library, objects)),
                directory.resolve("gdextension-link.log"));
        System.out.printf("GDCC LLVM shared %s %d bytes%n", target.id(), Files.size(library));

        if (target == Target.LINUX_X64) {
            var main = Files.writeString(directory.resolve("main.c"), COROUTINE_CHECK);
            objects.add(compile(clang, target, fixture, main, directory));
            check(clang.link(new LinkRequest(target, OutputKind.EXECUTABLE, directory.resolve("gdcc-ir-check"), objects)),
                    directory.resolve("standalone-link.log"));
        }
    }

    private static Path compile(JustClang clang, Target target, Path fixture, Path source, Path directory)
            throws IOException {
        var name = source.getFileName().toString();
        boolean bitcodeInput = name.equals("gdcc_hrx.c");
        var ir = directory.resolve(name + (bitcodeInput ? ".bc" : ".ll"));
        var optimized = directory.resolve(name + ".optimized.bc");
        check(clang.emitLlvmIr(new CompileRequest(target, source, ir, cArguments(fixture, source, target)),
                bitcodeInput ? IrFormat.BITCODE : IrFormat.TEXT), directory.resolve(name + ".emit.log"));
        try (var context = clang.llvmContext(); var module = context.parseModule(ir)) {
            boolean isEntry = name.equals("entry.c");
            if (isEntry) {
                var entry = module.getFunction(ENTRY);
                if (entry == null || !entry.toString().contains("alloca ")) {
                    throw new IOException("Expected unoptimized GDCC entry definition in " + ir);
                }
            }
            module.verify();
            PassBuilder.forModule(module).buildPerModuleDefaultPipeline(OptimizationLevel.O2).run(module);
            module.verify();
            if (isEntry) {
                var entry = module.getFunction(ENTRY);
                if (entry == null || entry.toString().contains("alloca ")) {
                    throw new IOException("LLVM optimization did not promote GDCC entry stack slots in " + ir);
                }
            }
            module.write(optimized, IrFormat.BITCODE);
        }
        return lower(clang, target, optimized, directory.resolve(name + objectSuffix(target)));
    }

    private static Path buildFunction(JustClang clang, Target target, Path directory) throws IOException {
        var bitcode = directory.resolve("java-built.bc");
        try (var context = clang.llvmContext(); var module = context.createModule("gdcc_java_callback", target);
             var ir = context.createBuilder()) {
            var i32 = Type.getInt32Ty(context);
            var signature = FunctionType.get(i32, List.of(i32), false);
            var function = Function.create(signature, Linkage.EXTERNAL, ADJUST, module);
            ir.setInsertPoint(BasicBlock.create(context, "entry", function));
            ir.createRet(ir.createAdd(function.getArg(0), ConstantInt.get(i32, 17)));
            module.verify();
            PassBuilder.forModule(module).buildPerModuleDefaultPipeline(OptimizationLevel.O2).run(module);
            module.verify();
            module.write(bitcode, IrFormat.BITCODE);
        }
        return lower(clang, target, bitcode, directory.resolve("java-built" + objectSuffix(target)));
    }

    private static String objectSuffix(Target target) {
        return target.family() == Target.Family.WINDOWS ? ".obj" : ".o";
    }

    private static Path lower(JustClang clang, Target target, Path bitcode, Path object) throws IOException {
        // IR optimization runs through PassBuilder. This invocation turns the optimized module into code.
        var arguments = target.family() == Target.Family.WINDOWS ? List.of("-O0") : List.of("-O0", "-fPIC");
        check(clang.compileLlvmIr(new CompileRequest(target, bitcode, object, arguments)),
                object.resolveSibling(object.getFileName() + ".log"));
        return object;
    }

    private static List<String> cArguments(Path fixture, Path source, Target target) {
        var args = new ArrayList<>(List.of("-std=c23", "-O0", "-Xclang", "-disable-O0-optnone",
                "-Xclang", "-disable-llvm-passes", "-fno-lto", "-fno-stack-protector",
                "-Wno-macro-redefined", "-Wno-pointer-sign"));
        switch (target.family()) {
            case LINUX -> args.addAll(List.of("-fPIC", "-D_DEFAULT_SOURCE=1"));
            case MACOS -> args.addAll(List.of("-fPIC", "-D_DARWIN_C_SOURCE=1"));
            case WINDOWS -> { }
        }
        for (Path include : new LinkedHashSet<>(List.of(source.getParent(), fixture,
                fixture.resolve("include/gdcc"), fixture.resolve("include/godot")))) {
            args.addAll(List.of("-I", include.toString()));
        }
        return args;
    }

    private static void check(ToolResult result, Path log) throws IOException {
        Files.writeString(log, result.diagnostics());
        if (!result.succeeded()) {
            throw new IOException("JustClang returned " + result.exitCode() + " for " + log
                    + System.lineSeparator() + result.diagnostics());
        }
    }
}

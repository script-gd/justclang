package gd.script.justclang;

import gd.script.justclang.llvm.BasicBlock;
import gd.script.justclang.llvm.ConstantInt;
import gd.script.justclang.llvm.Function;
import gd.script.justclang.llvm.FunctionType;
import gd.script.justclang.llvm.Linkage;
import gd.script.justclang.llvm.PointerType;
import gd.script.justclang.llvm.Type;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Verifies cross-module import, optimization and incremental linking with each LLD driver. */
final class ThinLtoSmoke {
    private static final String HELPER = "thin_helper";
    private static final String ANSWER = "Java_gd_script_justclang_NativeSmoke_invokeFixture";

    private ThinLtoSmoke() {}

    static void test(JustClang clang, Target target, boolean bundled, Path dir)
            throws IOException, InterruptedException {
        Path source = dir.resolve("helper.c");
        Path helper = dir.resolve("helper.bc");
        Path caller = dir.resolve("caller.bc");
        Path plain = dir.resolve("plain.bc");
        Path cache = dir.resolve("thin cache");
        var flags = target.family() == Target.Family.LINUX || target.family() == Target.Family.MACOS
                ? List.of("-ffreestanding", "-O2", "-fPIC") : List.of("-ffreestanding", "-O2");
        var thinFlags = new ArrayList<>(flags);
        thinFlags.add("-flto=thin");
        var compile = new CompileRequest(target, source, helper, thinFlags);
        var request = linkRequest(target, bundled, dir, caller, helper);

        writeHelper(source, 1);
        check(clang.emitLlvmIr(compile, IrFormat.BITCODE), target);
        String helperHash = checkThin(clang, helper);
        writeCaller(clang, target, helper, caller, plain, flags);
        checkThin(clang, caller);
        check(clang.link(request, cache), target);
        checkImage(request, 42);
        checkInlining(clang, caller, 42);
        Set<Path> cold = cacheEntries(cache);
        if (cold.size() < 2) throw new AssertionError("Missing ThinLTO cache entries: " + cold);

        // A cache hit skips the ThinLTO backend, including the save-temps hooks.
        // Remove both snapshots and the final image so the next link must do real work.
        Path callerOpt = snapshot(caller, "4.opt");
        Path helperOpt = snapshot(helper, "4.opt");
        Files.delete(callerOpt);
        Files.delete(helperOpt);
        Files.delete(request.output());
        check(clang.link(request, cache), target);
        checkImage(request, 42);
        if (Files.exists(callerOpt) || Files.exists(helperOpt) || !cold.equals(cacheEntries(cache))) {
            throw new AssertionError("Expected two ThinLTO cache hits for " + target);
        }

        // Change only the imported C body. The unchanged Java module must also be recompiled.
        writeHelper(source, 2);
        check(clang.emitLlvmIr(compile, IrFormat.BITCODE), target);
        if (helperHash.equals(checkThin(clang, helper))) {
            throw new AssertionError("Changed C body retained its module hash for " + target);
        }
        Files.delete(request.output());
        check(clang.link(request, cache), target);
        checkImage(request, 43);
        checkInlining(clang, caller, 43);
        if (cacheEntries(cache).stream().filter(path -> !cold.contains(path)).count() < 2) {
            throw new AssertionError("Expected new cache entries for helper and importer on " + target);
        }

        var missing = new ArrayList<>(request.inputs());
        missing.add(dir.resolve("missing.bc"));
        var failure = clang.link(new LinkRequest(target, request.kind(), request.output(),
                missing, request.arguments()), cache);
        if (failure.succeeded() || !failure.canRunAgain() || failure.diagnostics().isBlank()) {
            throw new AssertionError("Expected recoverable ThinLTO link failure for " + target + ": " + failure);
        }

        // Exercise both file conversions and a successful link after the failed invocation.
        Path text = dir.resolve("helper.ll");
        writeHelper(source, 3);
        check(clang.emitLlvmIr(new CompileRequest(target, source, text, flags)), target);
        check(clang.emitThinLtoBitcode(new CompileRequest(target, text, helper, List.of("-O2"))), target);
        check(clang.emitThinLtoBitcode(new CompileRequest(target, plain, caller, List.of("-O2"))), target);
        checkThin(clang, helper);
        checkThin(clang, caller);
        Files.deleteIfExists(request.output());
        Files.deleteIfExists(callerOpt);
        Path blocked = Files.writeString(dir.resolve("regular file"), "not a directory").resolve("cache");
        var fallback = clang.link(request, blocked);
        check(fallback, target);
        if (!fallback.diagnostics().contains("warning: ThinLTO cache I/O failed")) {
            throw new AssertionError("Missing cache fallback warning for " + target + ": " + fallback);
        }
        checkImage(request, 44);
        checkInlining(clang, caller, 44);
        System.out.println("JustClang ThinLTO import, inlining, cache and recovery OK: " + target.id());
    }

    private static void writeHelper(Path source, int delta) throws IOException {
        Files.writeString(source, """
                __attribute__((visibility("hidden"), always_inline))
                int %s(int n) { return n + %d; }
                """.formatted(HELPER, delta));
    }

    private static void writeCaller(JustClang clang, Target target, Path helper, Path caller,
                                    Path plain, List<String> flags) throws IOException {
        var options = clang.llvmTargetOptions(target, flags);
        if ((flags.contains("-fPIC") || target == Target.WASM32_EMSCRIPTEN) && options.picLevel() != 2) {
            throw new AssertionError("Expected -fPIC for " + target + ": " + options);
        }
        try (var context = clang.llvmContext();
             var reference = context.parseModule(helper);
             var module = context.createModule("thin_caller");
             var builder = context.createBuilder()) {
            var fromC = LlvmTargetOptions.from(reference, HELPER);
            if (!options.equals(fromC)) {
                throw new AssertionError("Mismatched target options for " + target + ": " + options + " vs " + fromC);
            }
            var i32 = Type.getInt32Ty(context);
            var ptr = PointerType.getUnqual(context);
            var callee = Function.create(FunctionType.get(i32, List.of(i32), false),
                    Linkage.EXTERNAL, HELPER, module);
            callee.setVisibility(reference.getFunction(HELPER).getVisibility());
            // Match NativeSmoke.invokeFixture's JNI signature (JNIEnv *, jclass).
            var answer = Function.create(FunctionType.get(i32, List.of(ptr, ptr), false),
                    Linkage.EXTERNAL, ANSWER, module);
            builder.setInsertPoint(BasicBlock.create(context, "entry", answer));
            builder.createRet(builder.createCall(callee, List.of(ConstantInt.get(i32, 41)), "result"));
            options.applyTo(module);
            if (!options.equals(LlvmTargetOptions.from(module, ANSWER))) {
                throw new AssertionError("Target options not applied to Java IR for " + target);
            }
            module.verify();
            module.write(plain, IrFormat.BITCODE);
            module.passManager().addPass("thinlto-pre-link<O2>").run();
            module.verify();
            module.writeThinLtoBitcode(caller);
        }
    }

    private static LinkRequest linkRequest(Target target, boolean bundled, Path dir, Path caller, Path helper)
            throws IOException {
        var inputs = new ArrayList<>(List.of(caller, helper));
        var args = new ArrayList<String>();
        String output = switch (target.family()) {
            case LINUX -> {
                args.addAll(List.of("--save-temps=import", "--save-temps=opt", "-z", "defs"));
                yield "libthin.so";
            }
            case MACOS -> {
                if (!bundled) inputs.add(NativeSmoke.writeMachSystemStub(dir));
                args.add("-save-temps");
                yield "libthin.dylib";
            }
            case WINDOWS -> {
                if (!bundled) args.addAll(List.of("/noentry", "/nodefaultlib"));
                args.addAll(List.of("/lldsavetemps:import", "/lldsavetemps:opt", "/export:" + ANSWER));
                yield "thin.dll";
            }
            case WASM -> {
                args.addAll(List.of("--save-temps", "--export=" + ANSWER));
                yield "thin.wasm";
            }
        };
        var kind = target == Target.WASM32 ? OutputKind.EXECUTABLE : OutputKind.SHARED_LIBRARY;
        return new LinkRequest(target, kind, dir.resolve(output), inputs, args);
    }

    private static String checkThin(JustClang clang, Path path) throws IOException {
        var info = clang.inspectBitcode(path);
        if (!info.thinLto() || !info.hasSummary() || info.unifiedLto()
                || !info.moduleHash().matches("[0-9a-f]{40}") || info.moduleHash().equals("0".repeat(40))) {
            throw new AssertionError("Missing ThinLTO summary or hash in " + path + ": " + info);
        }
        return info.moduleHash();
    }

    private static void checkImage(LinkRequest request, int expected) throws IOException, InterruptedException {
        NativeSmoke.checkMachine(request.output(), request.target());
        if (request.target() == Target.host()) {
            NativeSmoke.invokeShared(request.output(), request.target(), expected);
        }
    }

    private static Set<Path> cacheEntries(Path cache) throws IOException {
        try (var files = Files.list(cache)) {
            return files.filter(path -> path.getFileName().toString().startsWith("llvmcache-"))
                    .filter(Files::isRegularFile).collect(Collectors.toSet());
        }
    }

    private static Path snapshot(Path input, String stage) {
        return input.resolveSibling(input.getFileName() + "." + stage + ".bc");
    }

    private static void checkInlining(JustClang clang, Path caller, int expected) throws IOException {
        // LLVM 22 names ThinLTO snapshots after the input module on all four LLD drivers.
        try (var context = clang.llvmContext();
             var original = context.parseModule(caller);
             var imported = context.parseModule(snapshot(caller, "3.import"));
             var optimized = context.parseModule(snapshot(caller, "4.opt"))) {
            if (original.getFunction(HELPER) == null || !original.getFunction(HELPER).isDeclaration()
                    || imported.getFunction(HELPER) == null
                    || imported.getFunction(HELPER).isDeclaration()) {
                throw new AssertionError("No cross-module function import in " + caller);
            }
            optimized.verify();
            var answer = optimized.getFunction(ANSWER);
            if (answer == null || answer.isDeclaration()) {
                throw new AssertionError("Missing exported function in " + caller);
            }
            var body = answer.getEntryBlock().instructions();
            if (answer.basicBlocks().size() != 1 || body.size() != 1
                    || !body.getFirst().getOpcodeName().equals("ret")
                    || !(body.getFirst().getOperand(0) instanceof ConstantInt result)
                    || result.getSExtValue() != expected) {
                throw new AssertionError("Expected ret i32 " + expected + " in " + caller + ": " + answer);
            }
        }
    }

    private static void check(ToolResult result, Target target) {
        if (!result.succeeded()) throw new AssertionError("ThinLTO failed for " + target + ": " + result);
    }
}

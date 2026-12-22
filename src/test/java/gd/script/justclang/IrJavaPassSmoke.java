package gd.script.justclang;

import gd.script.justclang.llvm.BasicBlock;
import gd.script.justclang.llvm.ConstantInt;
import gd.script.justclang.llvm.Function;
import gd.script.justclang.llvm.FunctionAnalysisManager;
import gd.script.justclang.llvm.FunctionPassManager;
import gd.script.justclang.llvm.LoadInst;
import gd.script.justclang.llvm.ModulePass;
import gd.script.justclang.llvm.ModulePassManager;
import gd.script.justclang.llvm.OptimizationLevel;
import gd.script.justclang.llvm.PassBuilder;
import gd.script.justclang.llvm.PreservedAnalyses;
import gd.script.justclang.llvm.Type;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

final class IrJavaPassSmoke {
    private IrJavaPassSmoke() {}

    static void run(JustClang clang, Path work) throws Exception {
        testMixedPipeline(clang, work);
        testTypedPipelines(clang, work);
        testBitcodeEmbedding(clang);
        testAnalysisInvalidation(clang, work);
        testFailureAndLifetime(clang, work);
        System.out.println("JustClang Java LLVM optimization passes OK");
    }

    private static void testBitcodeEmbedding(JustClang clang) throws Exception {
        String embed = "embed-bitcode<thinlto;emit-summary>";
        try (var context = clang.llvmContext()) {
            for (var target : List.of(Target.MACOS_X64, Target.MACOS_ARM64)) {
                try (var module = context.createModule("mach-o", target)) {
                    for (var text : List.of(embed, "module(verify," + embed + ")",
                            "fatlto-pre-link<O1;thinlto;emit-summary>")) {
                        var pipeline = module.passManager().addPass((current, analyses) -> {
                            throw new AssertionError("Invalid pipeline ran a Java pass");
                        }).addPass(text);
                        var error = expect(IllegalArgumentException.class, pipeline::run);
                        check(error.getMessage().contains("embed-bitcode"), "diagnose unsupported embedding");
                    }
                    module.passManager().addPass("thinlto-pre-link<O1>").run();
                    module.verify();
                }
            }
            for (var target : List.of(Target.LINUX_X64, Target.WINDOWS_ARM64)) {
                try (var module = context.createModule("supported", target)) {
                    module.passManager().addPass(embed).run();
                    check(module.getGlobalVariable("llvm.embedded.object") != null, "embedded bitcode on " + target);
                    module.verify();
                }
            }
        }
    }

    private static void testMixedPipeline(JustClang clang, Path work) throws Exception {
        Path input = work.resolve("java-pass-input.ll");
        Files.writeString(input, """
                declare i32 @external_func(i32)

                define i32 @first(i32 %input) {
                entry:
                  %slot = alloca i32
                  store i32 %input, ptr %slot
                  %value = load i32, ptr %slot
                  %redundant = add i32 %value, 0
                  ret i32 %redundant
                }

                define i32 @second(i32 %input) {
                entry:
                  %redundant = add i32 %input, 0
                  ret i32 %redundant
                }
                """);
        try (var context = clang.llvmContext();
             var module = context.parseModule(input);
             var other = context.createModule("other_module")) {
            Thread caller = Thread.currentThread();
            var events = new ArrayList<String>();
            var moduleAnalysis = new AtomicReference<FunctionAnalysisManager>();
            var functions = PassBuilder.forModule(module).parseFunctionPassPipeline("instcombine");
            functions.addPass((function, analyses) -> {
                events.add(function.getName());
                var entry = function.getEntryBlock();
                var ret = entry.getTerminator();
                check(ret.getOperand(0).equals(function.getArg(0)), "native function pass runs before Java pass");
                check(Thread.currentThread() == caller, "Java pass runs on the caller thread");
                check(analyses.dominates(entry, entry), "Java pass can query LLVM dominance");
                try (var builder = context.createBuilder()) {
                    builder.setInsertPoint(ret);
                    var i32 = Type.getInt32Ty(context);
                    var added = builder.createAdd(function.getArg(0), ConstantInt.get(i32, 42), "added");
                    ret.setOperand(0, builder.createMul(added, ConstantInt.get(i32, 1), "redundant_product"));
                }
                return PreservedAnalyses.preserveCFGAnalyses();
            }).addPass("instcombine");

            var pipeline = PassBuilder.forModule(module).parseModulePassPipeline("function(mem2reg)")
                    .addPass((current, analyses) -> {
                        check(!current.print().contains("alloca"), "native module pass runs before Java pass");
                        var function = current.getFunction("first");
                        var entry = function.getEntryBlock();
                        var functionAnalyses = analyses.getFunctionAnalysisManager(function);
                        check(functionAnalyses.dominates(entry, entry),
                                "module pass can query function analyses through LLVM's proxy");
                        moduleAnalysis.set(functionAnalyses);
                        events.add("module-before");
                        current.setSourceFileName("java-pass.c");
                        return PreservedAnalyses.none();
                    })
                    .addPass(functions)
                    .addPass((current, analyses) -> {
                        events.add("module-after");
                        var ir = current.print();
                        check(ir.contains("add i32 %input, 42"), "Java function pass rewrites the return value");
                        check(!ir.contains("redundant_product"), "native function pass runs after Java pass");
                        check(current.getSourceFileName().equals("java-pass.c"), "Java module pass updates the module");
                        var entry = current.getFunction("first").getEntryBlock();
                        expect(IllegalStateException.class, () -> moduleAnalysis.get().dominates(entry, entry));
                        return PreservedAnalyses.all();
                    });
            functions.addPass((function, analyses) -> {
                throw new AssertionError("a later change to the source manager affects an adaptor snapshot");
            });

            pipeline.run();
            check(events.equals(List.of("module-before", "first", "second", "module-after")),
                    "module/function pass order and declaration skipping");
            expect(IllegalArgumentException.class, () -> new ModulePassManager().addPass(functions).run(other));

            module.setTarget(Target.host());
            Path bitcode = work.resolve("java-pass-output.bc");
            Path object = work.resolve("java-pass-output.o");
            module.write(bitcode, IrFormat.BITCODE);
            var compile = clang.compileLlvmIr(new CompileRequest(Target.host(), bitcode, object, List.of("-O0")));
            check(compile.succeeded() && Files.size(object) > 0,
                    "object generation from Java-optimized IR: " + compile.diagnostics());
        }
    }

    private static void testTypedPipelines(JustClang clang, Path work) throws Exception {
        Path input = work.resolve("java-typed-pipeline.ll");
        Files.writeString(input, """
                define i32 @fold_return() {
                entry:
                  %slot = alloca i32
                  store i32 17, ptr %slot
                  %value = load i32, ptr %slot
                  ret i32 %value
                }
                """);
        try (var context = clang.llvmContext()) {
            for (var level : List.of(OptimizationLevel.O1, OptimizationLevel.O2, OptimizationLevel.Os)) {
                try (var module = context.parseModule(input)) {
                    var order = new ArrayList<String>();
                    module.passManager()
                            .addPass((current, analyses) -> {
                                order.add("module-before");
                                current.setSourceFileName("java-before.c");
                                return PreservedAnalyses.none();
                            })
                            .addFunctionPass((function, analyses) -> {
                                order.add(function.getName());
                                return incrementReturn(function);
                            })
                            .addDefaultPipeline(level)
                            .addPass((current, analyses) -> {
                                order.add("module-after");
                                check(current.getSourceFileName().equals("java-before.c"),
                                        level + " preserves the earlier module pass edit");
                                checkFoldedReturn(current.getFunction("fold_return"), 42, level.toString());
                                current.setSourceFileName("java-after.c");
                                return PreservedAnalyses.none();
                            })
                            .run();
                    check(order.equals(List.of("module-before", "fold_return", "module-after")),
                            level + " runs typed stages in insertion order");
                    check(module.getSourceFileName().equals("java-after.c"), level + " keeps the later Java edit");
                }
            }

            try (var module = context.parseModule(input)) {
                expect(NullPointerException.class, () -> module.optimize(null));
                expect(NullPointerException.class, () -> module.passManager().addDefaultPipeline(null));
                expect(NullPointerException.class, () -> module.passManager().addFunctionPass(null));
                module.optimize(OptimizationLevel.O2);
                checkFoldedReturn(module.getFunction("fold_return"), 17, "module.optimize");
            }

            try (var module = context.parseModule(input)) {
                var functions = new FunctionPassManager();
                expect(IllegalArgumentException.class, () -> functions.addSimplificationPipeline(OptimizationLevel.O0));
                expect(NullPointerException.class, () -> functions.addSimplificationPipeline(null));
                functions.addPass((function, analyses) -> incrementReturn(function))
                        .addSimplificationPipeline(OptimizationLevel.Os);
                var pipeline = module.passManager().addPass(functions);
                functions.addPass((function, analyses) -> {
                    throw new AssertionError("the typed function adaptor must use its pipeline snapshot");
                });
                pipeline.run();
                checkFoldedReturn(module.getFunction("fold_return"), 42, "function simplification");
            }
        }
    }

    private static PreservedAnalyses incrementReturn(Function function) {
        var ret = function.getEntryBlock().getTerminator();
        var loaded = ret.getOperand(0);
        check(loaded instanceof LoadInst, "the Java function pass sees IR before native optimization");
        try (var builder = function.getContext().createBuilder()) {
            builder.setInsertPoint(ret);
            var i32 = Type.getInt32Ty(function.getContext());
            ret.setOperand(0, builder.createAdd(loaded, ConstantInt.get(i32, 25), "incremented"));
        }
        return PreservedAnalyses.preserveCFGAnalyses();
    }

    private static void checkFoldedReturn(Function function, long expected, String pipeline) {
        var entry = function.getEntryBlock();
        check(entry.instructions().size() == 1
                        && entry.getTerminator().getOperand(0) instanceof ConstantInt value
                        && value.getSExtValue() == expected,
                pipeline + " folds the stack access and returns " + expected);
    }

    private static void testAnalysisInvalidation(JustClang clang, Path work) throws Exception {
        Path input = work.resolve("java-pass-analysis.ll");
        Files.writeString(input, """
                define void @update_cfg() {
                entry:
                  br label %middle
                middle:
                  br label %exit
                exit:
                  ret void
                }
                """);
        try (var context = clang.llvmContext(); var module = context.parseModule(input)) {
            var function = module.getFunction("update_cfg");
            var blocks = function.basicBlocks();
            var entry = blocks.get(0);
            var middle = blocks.get(1);
            var exit = blocks.get(2);
            var previous = new AtomicReference<FunctionAnalysisManager>();
            var manager = new FunctionPassManager()
                    .addPass((current, analyses) -> {
                        check(current.equals(function), "function handle identity in callback");
                        check(analyses.dominates(middle, exit), "initial dominance");
                        previous.set(analyses);
                        entry.getTerminator().setSuccessor(0, exit);
                        return PreservedAnalyses.none();
                    })
                    .addPass((current, analyses) -> {
                        expect(IllegalStateException.class, () -> previous.get().dominates(middle, exit));
                        check(!analyses.dominates(middle, exit), "next pass observes invalidated dominance");
                        entry.getTerminator().setSuccessor(0, middle);
                        analyses.invalidate();
                        check(analyses.dominates(middle, exit), "analysis can refresh after an in-pass CFG change");
                        return PreservedAnalyses.none();
                    });
            manager.run(function);
            manager.run(function);
            expect(IllegalStateException.class, () -> previous.get().dominates(middle, exit));
            module.verify();
        }
    }

    private static void testFailureAndLifetime(JustClang clang, Path work) throws Exception {
        Path input = work.resolve("java-pass-failure.ll");
        Files.writeString(input, """
                define void @fixture() {
                entry:
                  ret void
                }
                """);
        try (var context = clang.llvmContext(); var module = context.parseModule(input)) {
            var function = module.getFunction("fixture");
            var pipeline = new ModulePassManager().addPass((current, analyses) -> {
                expect(IllegalStateException.class, current::close);
                expect(IllegalStateException.class, context::close);
                expect(IllegalStateException.class, () -> current.setTargetTriple("x86_64-unknown-linux-gnu"));
                expect(IllegalStateException.class, () -> current.setDataLayout(""));
                check(!current.isClosed() && !context.isClosed(), "rejected disposal leaves LLVM handles usable");
                expect(IllegalStateException.class, () -> new FunctionPassManager().run(function));
                var worker = CompletableFuture.runAsync(
                        () -> expect(IllegalStateException.class, current::verify));
                try {
                    worker.get(10, TimeUnit.SECONDS);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted while checking callback thread restrictions", error);
                } catch (ExecutionException | TimeoutException error) {
                    throw new AssertionError("Concurrent LLVM work must fail promptly during a callback", error);
                }
                current.verify();
                return PreservedAnalyses.all();
            });
            pipeline.run(module);

            ModulePass unexpected = (current, analyses) -> {
                throw new AssertionError("a later pass ran after a failure");
            };
            expect(IllegalArgumentException.class, () -> new ModulePassManager()
                    .addPass(unexpected).addPass("justclang-invalid-pass-for-smoke-test").run(module));

            var failure = new UnsupportedOperationException("Java callback failure");
            var failingFunction = new FunctionPassManager().addPass((current, analyses) -> { throw failure; });
            var actual = expect(UnsupportedOperationException.class, () -> new ModulePassManager()
                    .addPass(failingFunction).addPass(unexpected).run(module));
            check(actual == failure, "Java exceptions propagate without wrapping");
            expect(NullPointerException.class,
                    () -> new ModulePassManager().addPass((current, analyses) -> null).run(module));

            BasicBlock entry = function.getEntryBlock();
            expect(IllegalStateException.class, () -> new FunctionPassManager()
                    .addPass((current, analyses) -> {
                        entry.getTerminator().eraseFromParent();
                        return PreservedAnalyses.none();
                    })
                    .addPass("instcombine")
                    .run(function));
            expect(IllegalStateException.class, module::verify);
            try (var builder = context.createBuilder()) {
                builder.setInsertPoint(entry);
                builder.createRetVoid();
            }
            pipeline.run(module);
            var repeated = new ModulePassManager();
            int[] calls = {0};
            ModulePass readOnly = (current, analyses) -> {
                calls[0]++;
                return PreservedAnalyses.all();
            };
            for (int i = 0; i < 128; i++) {
                repeated.addPass(readOnly);
            }
            repeated.run(module);
            check(calls[0] == 128, "a long Java pipeline runs each stage");
        }
    }

    private static <T extends Throwable> T expect(Class<T> expected, Runnable action) {
        try {
            action.run();
        } catch (Throwable error) {
            if (expected.isInstance(error)) return expected.cast(error);
            throw error;
        }
        throw new AssertionError("Expected " + expected.getName());
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

package gd.script.justclang;

import gd.script.justclang.llvm.CallInst;
import gd.script.justclang.llvm.Module;
import gd.script.justclang.llvm.OptimizationLevel;
import gd.script.justclang.llvm.PreservedAnalyses;
import gd.script.justclang.llvm.passes.StackScopedCallCSEPass;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class IrStackScopedCallCSESmoke {
    private static final String TARGET = "scoped_external";
    private static final List<String> STACK = List.of("enter", "bridge", "worker");
    private static final String SCOPED = """
            declare i32 @scoped_external(i32)

            define i32 @enter(i32 noundef %x, i1 noundef %take) {
              %r = notail call i32 @bridge(i32 %x, i1 %take)
              ret i32 %r
            }

            define internal i32 @bridge(i32 noundef %x, i1 noundef %take) {
              %r = notail call i32 @worker(i32 %x, i1 %take)
              ret i32 %r
            }

            define internal i32 @worker(i32 noundef %x, i1 noundef %take) {
            entry:
              br label %dom
            repeat:
              %b = call i32 @scoped_external(i32 %x)
              %c = call i32 @scoped_external(i32 %x)
              %different = call i32 @scoped_external(i32 123)
              %copy = call i32 @scoped_external(i32 123)
              %sum = add i32 %b, %c
              %pair = add i32 %different, %copy
              %result = add i32 %sum, %pair
              ret i32 %result
            dom:
              %a = call i32 @scoped_external(i32 %x)
              br i1 %take, label %repeat, label %skip
            skip:
              ret i32 %a
            dead:
              %dead1 = call i32 @scoped_external(i32 3)
              %dead2 = call i32 @scoped_external(i32 3)
              unreachable
            }

            define i32 @outside(i32 noundef %x) {
              %a = call i32 @scoped_external(i32 %x)
              %b = call i32 @scoped_external(i32 %x)
              %sum = add i32 %a, %b
              ret i32 %sum
            }
            """;
    private static final String PIPELINE_FIXTURE = """
            declare i32 @scoped_external(i32 noundef)
            declare void @set_scope(i32)

            define i32 @enter(i32 noundef %x) {
              call void @set_scope(i32 1)
              %r = notail call i32 @bridge(i32 %x)
              call void @set_scope(i32 0)
              %plus_zero = add i32 %r, 0
              ret i32 %plus_zero
            }

            define internal i32 @bridge(i32 noundef %x) noinline {
              %r = notail call i32 @worker(i32 %x)
              ret i32 %r
            }

            define internal i32 @worker(i32 noundef %x) noinline {
              %a = notail call i32 @scoped_external(i32 %x)
              %b = notail call i32 @scoped_external(i32 %x)
              %sum = add i32 %a, %b
              ret i32 %sum
            }

            define i32 @outside(i32 noundef %x) {
              %a = notail call i32 @scoped_external(i32 %x)
              %b = notail call i32 @scoped_external(i32 %x)
              %sum = add i32 %a, %b
              ret i32 %sum
            }
            """;

    private IrStackScopedCallCSESmoke() {}

    static void run(JustClang clang, Path work) throws Exception {
        try (var context = clang.llvmContext()) {
            Path input = work.resolve("stack-scoped-call-cse.ll");
            Files.writeString(input, SCOPED);
            try (var module = context.parseModule(input)) {
                check(callNames(module, "worker").equals(
                                List.of("b", "c", "different", "copy", "a", "dead1", "dead2")),
                        "fixture contains redundant calls in and across blocks");
                optimize(module, STACK);
                check(callNames(module, "worker").equals(List.of("different", "a", "dead1", "dead2")),
                        "only reachable dominated duplicate calls with the same arguments were removed");
                check(callNames(module, "outside").equals(List.of("a", "b")),
                        "calls without the required stack remain effectful");
                var sum = module.getFunction("worker").basicBlocks().stream()
                        .flatMap(block -> block.instructions().stream())
                        .filter(instruction -> instruction.getName().equals("sum"))
                        .findFirst().orElseThrow();
                check(sum.getOperand(0).equals(sum.getOperand(1)) && sum.getOperand(0).getName().equals("a"),
                        "both original SSA uses were redirected to the dominating call");
                check(module.getFunction(TARGET).getFnAttr("memory") == null
                                && module.getFunction(TARGET).getFnAttr("willreturn") == null,
                        "the external declaration was not globally marked as pure");
                String optimized = module.print();
                optimize(module, STACK);
                check(module.print().equals(optimized), "running the pass again is idempotent");
            }

            checkUnchanged(clang, input, SCOPED, List.of("bridge", "enter", "worker"), "ordered frames");
            checkUnchanged(clang, input, SCOPED + """
                    define i32 @other_entry(i32 %x, i1 %take) {
                      %r = call i32 @bridge(i32 %x, i1 %take)
                      ret i32 %r
                    }
                    """, STACK, "mixed entry contexts into an intermediate frame");
            checkUnchanged(clang, input, SCOPED + """
                    @escaped = global ptr @worker
                    """, STACK, "a frame address may escape");
            checkUnchanged(clang, input, SCOPED.replace("notail call i32 @worker", "tail call i32 @worker"),
                    STACK, "a tail call can remove the preceding frame");
            checkUnchanged(clang, input, """
                    declare i32 @scoped_external(i32)
                    define i32 @enter() {
                      %r = call i32 @worker(ptr @worker)
                      ret i32 %r
                    }
                    define internal i32 @worker(ptr %callback) {
                      %a = call i32 @scoped_external(i32 1)
                      %b = call i32 @scoped_external(i32 1)
                      %sum = add i32 %a, %b
                      ret i32 %sum
                    }
                    """, List.of("enter", "worker"), "a callee also appears as an argument on the same call site");
            checkUnchanged(clang, input, """
                    declare i32 @scoped_external(i32)
                    define i32 @worker(i32 %unknown, i1 %take) {
                    entry:
                      %attr = call i32 @scoped_external(i32 1) nounwind
                      %noattr = call i32 @scoped_external(i32 1)
                      %tag1 = call i32 @scoped_external(i32 2), !tag !0
                      %tag2 = call i32 @scoped_external(i32 2), !tag !1
                      %bundle1 = call i32 @scoped_external(i32 3) [ "deopt"(i32 0) ]
                      %bundle2 = call i32 @scoped_external(i32 3) [ "deopt"(i32 0) ]
                      %nomerge1 = call i32 @scoped_external(i32 4) nomerge
                      %nomerge2 = call i32 @scoped_external(i32 4) nomerge
                      %undef1 = call i32 @scoped_external(i32 undef)
                      %undef2 = call i32 @scoped_external(i32 undef)
                      %poison1 = call i32 @scoped_external(i32 poison)
                      %poison2 = call i32 @scoped_external(i32 poison)
                      %unknown1 = call i32 @scoped_external(i32 %unknown)
                      %unknown2 = call i32 @scoped_external(i32 %unknown)
                      br i1 %take, label %left, label %right
                    left:
                      %a = call i32 @scoped_external(i32 5)
                      ret i32 %a
                    right:
                      %b = call i32 @scoped_external(i32 5)
                      ret i32 %b
                    }
                    !0 = !{!"first"}
                    !1 = !{!"second"}
                    """, List.of("worker"), "differing call semantics, undefined operands, and sibling blocks");
        }
    }

    static List<Path> compileFixtures(JustClang clang, Target target, Path work, List<String> codeGenArgs)
            throws Exception {
        Path input = work.resolve("stack-scoped-default.ll");
        Files.writeString(input, PIPELINE_FIXTURE);
        var objects = new ArrayList<Path>();
        var custom = new StackScopedCallCSEPass(TARGET, STACK);
        for (var level : List.of(OptimizationLevel.O1, OptimizationLevel.O2, OptimizationLevel.Os)) {
            Path bitcode = work.resolve("scoped-" + level + ".bc");
            Path object = work.resolve("scoped-" + level + ".o");
            try (var context = clang.llvmContext();
                 var before = context.parseModule(input);
                 var after = context.parseModule(input)) {
                before.setTarget(target);
                after.setTarget(target);
                before.passManager().addPass(custom).addDefaultPipeline(level).run();
                checkPipelineCalls(before, 1, "custom pass before " + level);
                check(foldedProbe(before), level + " simplifies the identity add");

                // Keeping the chain visible lets the same pass run after LLVM's inliner too.
                after.passManager().addDefaultPipeline(level).addPass((current, analyses) -> {
                    checkPipelineCalls(current, 2, level + " alone");
                    check(foldedProbe(current), level + " ran before the custom pass");
                    return PreservedAnalyses.all();
                }).addPass(custom).run();
                checkPipelineCalls(after, 1, "custom pass after " + level);

                before.getFunction("enter").setName("enter_" + level);
                before.getFunction("outside").setName("outside_" + level);
                before.write(bitcode, IrFormat.BITCODE);
            }
            var result = clang.compileLlvmIr(new CompileRequest(target, bitcode, object, codeGenArgs));
            check(result.succeeded(), level + " scoped call code generation: " + result.diagnostics());
            objects.add(object);
        }
        return objects;
    }

    private static boolean foldedProbe(Module module) {
        return module.getFunction("enter").getEntryBlock().getTerminator().getOperand(0) instanceof CallInst;
    }

    private static void checkPipelineCalls(Module module, int workerCalls, String stage) {
        check(callNames(module, "worker").size() == workerCalls, stage + " scoped call count");
        check(callNames(module, "outside").size() == 2, stage + " preserves calls outside scope");
    }

    private static void checkUnchanged(JustClang clang, Path input, String ir, List<String> stack,
                                       String description) throws Exception {
        Files.writeString(input, ir);
        try (var context = clang.llvmContext(); var module = context.parseModule(input)) {
            String before = module.print();
            optimize(module, stack);
            check(module.print().equals(before), description);
        }
    }

    private static void optimize(Module module, List<String> stack) {
        module.passManager().addPass("verify").addPass(new StackScopedCallCSEPass(TARGET, stack))
                .addPass("verify").run();
    }

    private static List<String> callNames(Module module, String function) {
        var target = module.getFunction(TARGET);
        return module.getFunction(function).basicBlocks().stream()
                .flatMap(block -> block.instructions().stream())
                .filter(instruction -> instruction instanceof CallInst call && target.equals(call.getCalledFunction()))
                .map(instruction -> instruction.getName()).toList();
    }

    private static void check(boolean passed, String description) {
        if (!passed) {
            throw new AssertionError(description);
        }
    }
}

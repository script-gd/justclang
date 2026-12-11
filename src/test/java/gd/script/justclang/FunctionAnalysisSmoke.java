package gd.script.justclang;

import gd.script.justclang.llvm.AliasResult;
import gd.script.justclang.llvm.BasicBlock;
import gd.script.justclang.llvm.Constant;
import gd.script.justclang.llvm.ConstantInt;
import gd.script.justclang.llvm.DominatorTree;
import gd.script.justclang.llvm.Function;
import gd.script.justclang.llvm.FunctionAnalysisManager;
import gd.script.justclang.llvm.FunctionPassManager;
import gd.script.justclang.llvm.FunctionType;
import gd.script.justclang.llvm.IntPredicate;
import gd.script.justclang.llvm.Linkage;
import gd.script.justclang.llvm.ModRefInfo;
import gd.script.justclang.llvm.LoopInfo;
import gd.script.justclang.llvm.PostDominatorTree;
import gd.script.justclang.llvm.PreservedAnalyses;
import gd.script.justclang.llvm.Type;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class FunctionAnalysisSmoke {
    private FunctionAnalysisSmoke() {}

    static void run(JustClang clang) {
        try (var context = clang.llvmContext();
             var module = context.createModule("java_function_analysis");
             var builder = context.createBuilder()) {
            var i32 = Type.getInt32Ty(context);
            var zero = ConstantInt.get(i32, 0);
            var one = ConstantInt.get(i32, 1);
            var function = Function.create(FunctionType.get(i32, List.of(i32), false),
                    Linkage.EXTERNAL, "count", module);
            var entry = BasicBlock.create(context, "entry", function);
            var header = BasicBlock.create(context, "header", function);
            var exit = BasicBlock.create(context, "exit", function);
            var unrelated = Function.create(FunctionType.get(i32, false), Linkage.INTERNAL, "unrelated", module);
            var other = BasicBlock.create(context, "entry", unrelated);
            builder.setInsertPoint(other);
            builder.createRet(zero);

            builder.setInsertPoint(entry);
            var first = builder.createAlloca(i32, "first");
            var second = builder.createAlloca(i32, "second");
            var storeFirst = builder.createStore(one, first);
            var storeSecond = builder.createStore(zero, second);
            builder.createBr(header);

            builder.setInsertPoint(header);
            var count = builder.createPHI(i32, 2, "count");
            var next = builder.createAdd(count, one, "next");
            count.addIncoming(zero, entry);
            count.addIncoming(next, header);
            builder.createCondBr(builder.createICmp(IntPredicate.SLT, next, function.getArg(0)), header, exit);

            builder.setInsertPoint(exit);
            var load = builder.createLoad(i32, first, "answer");
            var ret = builder.createRet(load);

            require(new DominatorTree(function).dominates(entry, exit), "fresh dominator tree");
            require(new PostDominatorTree(function).dominates(exit, entry), "fresh post-dominator tree");
            require(new LoopInfo(function).getTopLevelLoops().getFirst().getHeader().equals(header),
                    "fresh loop analysis");

            var escaped = new AtomicReference<FunctionAnalysisManager>();
            new FunctionPassManager().addPass((active, analyses) -> {
                require(active.equals(function), "function passed to analysis callback");
                require(analyses.dominates(entry, exit), "entry block dominates exit");
                require(analyses.dominates(first, load), "alloca dominates its use in another block");
                require(!analyses.dominates(load, storeFirst), "load does not dominate the earlier store");
                require(analyses.getImmediateDominator(exit).orElseThrow().equals(header), "exit's dominator");
                require(analyses.getLoopDepth(entry) == 0 && analyses.getLoopDepth(header) == 1, "loop depths");
                require(analyses.getLoopHeader(header).orElseThrow().equals(header), "loop header");
                require(analyses.getLoopPreheader(header).orElseThrow().equals(entry), "loop preheader");
                require(analyses.getLoopLatch(header).orElseThrow().equals(header), "single loop latch");

                var dom = analyses.getDominatorTree();
                require(dom.isReachableFromEntry(exit), "exit is reachable");
                require(dom.getChildren(entry).equals(List.of(header)), "dominator tree children");
                require(dom.findNearestCommonDominator(header, exit).orElseThrow().equals(header),
                        "nearest common dominator");
                var backedge = next.uses().stream().filter(use -> use.getUser().equals(count)).findFirst().orElseThrow();
                require(dom.dominates(next, backedge), "definition dominates the PHI's incoming use");
                var postDom = analyses.getPostDominatorTree();
                require(postDom.dominates(exit, header) && postDom.dominates(ret, storeFirst),
                        "post-dominance of a block and an instruction");
                require(postDom.getImmediatePostDominator(header).orElseThrow().equals(exit),
                        "immediate post-dominator");
                var loop = analyses.getLoopInfo().getLoopFor(header).orElseThrow();
                require(loop.getParentLoop().isEmpty() && loop.getSubLoops().isEmpty(), "single top-level loop");
                require(loop.getBlocks().equals(List.of(header)) && loop.getUniqueExitBlocks().equals(List.of(exit)),
                        "loop body and exit block");

                require(analyses.alias(storeFirst, load) == AliasResult.MUST_ALIAS, "paired memory accesses");
                require(analyses.alias(storeSecond, load) == AliasResult.NO_ALIAS, "disjoint memory accesses");
                require(analyses.alias(first, 4, second, FunctionAnalysisManager.UNKNOWN_SIZE)
                        == AliasResult.NO_ALIAS, "disjoint pointer locations");
                require(analyses.getModRefInfo(storeFirst, first, 4) == ModRefInfo.MOD, "store writes");
                require(analyses.getModRefInfo(load, first, 4) == ModRefInfo.REF, "load reads");
                require(analyses.getModRefInfo(storeSecond, first, 4) == ModRefInfo.NO_MOD_REF,
                        "store does not affect the other allocation");
                require(analyses.isKnownNonZero(one, ret), "LLVM proves constant is nonzero");
                require(!analyses.isKnownNonZero(zero, null), "LLVM cannot prove zero is nonzero");
                require(analyses.isGuaranteedNotToBeUndefOrPoison(one, null), "constant is defined");
                require(!analyses.isGuaranteedNotToBeUndefOrPoison(Constant.getPoison(i32), null), "poison value");

                expect(IllegalArgumentException.class, () -> analyses.getLoopDepth(other));
                expect(IllegalArgumentException.class, () -> analyses.alias(first, -2, second, 4));
                expect(IllegalArgumentException.class, () -> analyses.alias(ret, load));

                CompletableFuture.runAsync(() ->
                        expect(IllegalStateException.class, () -> analyses.getLoopDepth(header)))
                        .orTimeout(10, TimeUnit.SECONDS).join();

                var tail = exit.splitBasicBlock(ret, "tail");
                analyses.invalidate();
                require(analyses.getImmediateDominator(tail).orElseThrow().equals(exit),
                        "dominator recomputed after graph edit");
                escaped.set(analyses);
                return PreservedAnalyses.none();
            }).run(function);
            expect(IllegalStateException.class, () -> escaped.get().getLoopDepth(header));
            module.verify();
        }
        System.out.println("JustClang LLVM function analysis callbacks OK");
    }

    private static void expect(Class<? extends RuntimeException> type, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            if (type.isInstance(failure)) return;
            throw failure;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}

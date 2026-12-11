package gd.script.justclang;

import gd.script.justclang.llvm.BasicBlock;
import gd.script.justclang.llvm.CfgTransform;
import gd.script.justclang.llvm.ConstantInt;
import gd.script.justclang.llvm.Function;
import gd.script.justclang.llvm.FunctionType;
import gd.script.justclang.llvm.Linkage;
import gd.script.justclang.llvm.Type;

import java.util.List;

final class IrCfgTransformSmoke {
    private IrCfgTransformSmoke() {}

    static void run(JustClang clang) {
        testSplitAndMerge(clang);
        testDuplicateSwitchEdges(clang);
        testUnreachableBlocks(clang);
        System.out.println("JustClang LLVM CFG transforms OK");
    }

    private static void testSplitAndMerge(JustClang clang) {
        try (var context = clang.llvmContext();
             var module = context.createModule("cfg-transforms");
             var builder = context.createBuilder()) {
            var i32 = Type.getInt32Ty(context);
            var type = FunctionType.get(i32, List.of(Type.getInt1Ty(context)), false);
            var function = Function.create(type, Linkage.EXTERNAL, "diamond", module);
            var entry = BasicBlock.create(context, "entry", function);
            var other = BasicBlock.create(context, "other", function);
            var join = BasicBlock.create(context, "join", function);
            builder.setInsertPoint(entry);
            var branch = builder.createCondBr(function.getArg(0), join, other);
            builder.setInsertPoint(other);
            var toJoin = builder.createBr(join);
            builder.setInsertPoint(join);
            var phi = builder.createPHI(i32, 2, "choice");
            phi.addIncoming(ConstantInt.get(i32, 7), entry);
            phi.addIncoming(ConstantInt.get(i32, 8), other);
            builder.createRet(phi);
            module.verify();

            require(CfgTransform.splitCriticalEdge(toJoin, 0, "not.critical") == null, "noncritical edge");
            expect(IndexOutOfBoundsException.class, () -> CfgTransform.splitCriticalEdge(branch, 2, ""));
            expect(IllegalArgumentException.class, () -> CfgTransform.splitCriticalEdge(phi, 0, ""));
            expect(IllegalArgumentException.class, () -> CfgTransform.splitEdge(join, entry, ""));
            expect(IllegalArgumentException.class,
                    () -> CfgTransform.splitEdge(entry, BasicBlock.create(context, "detached"), ""));
            require(!CfgTransform.mergeBlockIntoPredecessor(join), "join has two predecessors");

            var split = CfgTransform.splitCriticalEdge(branch, 0, "critical.split");
            require(branch.getSuccessor(0).equals(split) && split.getTerminator().getSuccessor(0).equals(join),
                    "split a critical edge");
            require(phi.getIncomingBlock(0).equals(split), "critical split updates the PHI");
            module.verify();

            var splitAgain = CfgTransform.splitEdge(other, join, "ordinary.split");
            require(other.getTerminator().getSuccessor(0).equals(splitAgain), "split an ordinary edge");
            require(phi.getIncomingBlock(1).equals(splitAgain), "ordinary split updates the PHI");
            module.verify();
            require(CfgTransform.mergeBlockIntoPredecessor(splitAgain), "merge the new edge block");
            require(phi.getIncomingBlock(1).equals(other), "merge restores the PHI predecessor");
            expect(IllegalStateException.class, splitAgain::getName);
            module.verify();
        }
    }

    private static void testDuplicateSwitchEdges(JustClang clang) {
        try (var context = clang.llvmContext();
             var module = context.createModule("cfg-switch");
             var builder = context.createBuilder()) {
            var i32 = Type.getInt32Ty(context);
            var function = Function.create(FunctionType.get(i32, List.of(i32), false),
                    Linkage.EXTERNAL, "duplicates", module);
            var entry = BasicBlock.create(context, "entry", function);
            var join = BasicBlock.create(context, "join", function);
            var other = BasicBlock.create(context, "other", function);
            var common = ConstantInt.get(i32, 1);
            var uncommon = ConstantInt.get(i32, 2);
            builder.setInsertPoint(entry);
            var select = builder.createSwitch(function.getArg(0), join, 2);
            select.addCase(common, join);
            select.addCase(uncommon, other);
            builder.setInsertPoint(other);
            builder.createBr(join);
            builder.setInsertPoint(join);
            var phi = builder.createPHI(i32, 3, "choice");
            phi.addIncoming(common, entry);
            phi.addIncoming(common, entry);
            phi.addIncoming(uncommon, other);
            builder.createRet(phi);
            module.verify();

            expect(IllegalArgumentException.class, () -> CfgTransform.splitEdge(entry, join, ""));
            var split = CfgTransform.splitCriticalEdge(select, 1, "first.case");
            require(select.getSuccessor(0).equals(join) && select.getSuccessor(1).equals(split),
                    "split exactly the selected switch edge");
            var sources = phi.incoming().stream().map(edge -> edge.block()).toList();
            require(sources.containsAll(List.of(entry, split, other)), "retain the other switch PHI edge");
            module.verify();

            select.removeFromParent();
            expect(IllegalArgumentException.class, () -> CfgTransform.splitCriticalEdge(select, 1, ""));
            builder.setInsertPoint(entry);
            builder.insert(select);
            module.verify();
        }
    }

    private static void testUnreachableBlocks(JustClang clang) {
        try (var context = clang.llvmContext();
             var module = context.createModule("cfg-unreachable");
             var builder = context.createBuilder()) {
            var i32 = Type.getInt32Ty(context);
            var type = FunctionType.get(i32, false);
            var declaration = Function.create(type, Linkage.EXTERNAL, "decl", module);
            var function = Function.create(type, Linkage.EXTERNAL, "reachable", module);
            var entry = BasicBlock.create(context, "entry", function);
            var dead = BasicBlock.create(context, "dead", function);
            var exit = BasicBlock.create(context, "exit", function);
            builder.setInsertPoint(entry);
            builder.createBr(exit);
            builder.setInsertPoint(dead);
            builder.createBr(exit);
            builder.setInsertPoint(exit);
            var aliveValue = ConstantInt.get(i32, 42);
            var phi = builder.createPHI(i32, 2, "live.or.dead");
            phi.addIncoming(aliveValue, entry);
            phi.addIncoming(ConstantInt.get(i32, 8), dead);
            var ret = builder.createRet(phi);
            module.verify();

            expect(IllegalArgumentException.class, () -> CfgTransform.removeUnreachableBlocks(declaration));
            require(CfgTransform.removeUnreachableBlocks(function), "remove a dead predecessor");
            require(function.basicBlocks().equals(List.of(entry, exit)), "only reachable blocks remain");
            require(ret.getOperand(0).equals(aliveValue), "LLVM folded the remaining PHI");
            expect(IllegalStateException.class, dead::getName);
            expect(IllegalStateException.class, phi::getName);
            require(!CfgTransform.removeUnreachableBlocks(function), "no further unreachable blocks");
            module.verify();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void expect(Class<? extends RuntimeException> type, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            if (type.isInstance(failure)) {
                return;
            }
            throw failure;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }
}

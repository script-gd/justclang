package gd.script.justclang;

import gd.script.justclang.llvm.ConstantInt;
import gd.script.justclang.llvm.LocalTransform;

import java.nio.file.Files;
import java.nio.file.Path;

final class IrLocalTransformSmoke {
    private IrLocalTransformSmoke() {}

    static void run(JustClang clang, Path work) throws Exception {
        Path input = work.resolve("local-transforms.ll");
        Files.writeString(input, """
                define i32 @local(i32 %x, ptr %ptr) {
                entry:
                  %plus = add i32 %x, 0
                  %sum = add i32 11, 31
                  %sum.copy = add i32 11, 31
                  %dead.a = add i32 %plus, 2
                  %dead.b = mul i32 %dead.a, 3
                  %read = load i32, ptr %ptr
                  store volatile i32 %read, ptr %ptr
                  br i1 false, label %exit, label %right
                right:
                  br label %exit
                exit:
                  %joined = phi i32 [ %plus, %entry ], [ %sum, %right ]
                  ret i32 %joined
                }

                declare i32 @callee(i32)
                define i32 @tail(i32 %x) {
                entry:
                  %arg = add i32 %x, 1
                  %result = musttail call i32 @callee(i32 %arg)
                  ret i32 %result
                }

                declare i32 @personality(...)
                declare void @maythrow()
                define void @eh() personality ptr @personality {
                entry:
                  %sum = add i32 11, 31
                  invoke void @maythrow() to label %done unwind label %handler
                handler:
                  %caught = landingpad { ptr, i32 } cleanup
                  br label %done
                done:
                  ret void
                }
                """);
        try (var context = clang.llvmContext(); var module = context.parseModule(input)) {
            module.verify();
            var function = module.getFunction("local");
            var entry = function.getEntryBlock();
            var instructions = entry.instructions();
            var plus = instructions.get(0);
            var sum = instructions.get(1);
            var sumCopy = instructions.get(2);
            var deadA = instructions.get(3);
            var deadB = instructions.get(4);
            var load = instructions.get(5);
            var store = instructions.get(6);

            sumCopy.moveBefore(sum);
            check(entry.instructions().get(1).equals(sumCopy), "move an instruction before another within a block");
            sumCopy.moveAfter(sum);
            check(entry.instructions().get(2).equals(sumCopy), "move an instruction after another within a block");
            var right = function.basicBlocks().get(1);
            sumCopy.moveBefore(right.getTerminator());
            check(sumCopy.getParent().equals(right), "move an instruction across blocks");
            sumCopy.moveAfter(sum);
            check(sumCopy.getParent().equals(entry), "move an instruction back into the entry block");

            var exit = function.basicBlocks().getLast();
            expectInvalidMove(() -> sumCopy.moveAfter(entry.getTerminator()));
            expectInvalidMove(() -> sumCopy.moveBefore(exit.instructions().getFirst()));
            expectInvalidMove(() -> exit.instructions().getFirst().moveBefore(sumCopy));
            var tail = module.getFunction("tail").getEntryBlock().instructions();
            expectInvalidMove(() -> sumCopy.moveBefore(tail.getFirst()));
            expectInvalidMove(() -> tail.getFirst().moveAfter(tail.get(1)));
            expectInvalidMove(() -> tail.getFirst().moveBefore(tail.getLast()));
            expectInvalidMove(() -> tail.get(1).moveBefore(tail.getFirst()));
            var eh = module.getFunction("eh");
            var ehPad = eh.basicBlocks().get(1).instructions().getFirst();
            var ehSum = eh.getEntryBlock().instructions().getFirst();
            expectInvalidMove(() -> ehSum.moveBefore(ehPad));
            expectInvalidMove(() -> ehPad.moveBefore(ehSum));
            module.verify();

            var argument = function.getArg(0);
            check(LocalTransform.simplifyInstruction(plus).equals(argument), "LLVM simplifies add x, 0");
            check(LocalTransform.constantFoldInstruction(plus) == null, "constant folding needs constant operands");
            var folded = (ConstantInt) LocalTransform.constantFoldInstruction(sum);
            check(folded.getSExtValue() == 42, "LLVM folds add 11, 31");
            check(sum.isIdenticalTo(sumCopy) && !sum.isIdenticalTo(plus), "LLVM compares operation and operands");
            check(!LocalTransform.isInstructionTriviallyDead(deadA)
                    && LocalTransform.wouldInstructionBeTriviallyDead(deadA), "deadness accounts for result uses");
            check(LocalTransform.isInstructionTriviallyDead(deadB), "unused multiplication is trivially dead");
            check(load.mayReadFromMemory() && !load.mayWriteToMemory(), "LLVM classifies the load");
            check(store.mayWriteToMemory() && store.mayHaveSideEffects(), "LLVM classifies the store");
            check(LocalTransform.isSafeToSpeculativelyExecute(plus), "pure addition may be speculated");
            check(!LocalTransform.isSafeToSpeculativelyExecute(load), "unknown pointer load may trap");
            check(!LocalTransform.recursivelyDeleteTriviallyDeadInstructions(store), "volatile store is retained");
            check(LocalTransform.recursivelyDeleteTriviallyDeadInstructions(deadB), "delete an unused value chain");
            expectErased(deadA::getName);
            expectErased(deadB::getName);

            plus.replaceAllUsesWith(argument);
            check(LocalTransform.recursivelyDeleteTriviallyDeadInstructions(plus), "erase simplified instruction");
            check(LocalTransform.constantFoldTerminator(entry, true), "fold the constant branch");
            check(entry.successors().size() == 1, "entry now branches to one destination");
            check(exit.predecessors().size() == 1 && !exit.predecessors().contains(entry),
                    "constant folding removes a predecessor and repairs its PHI inputs");
            module.verify();
        }
    }

    private static void expectErased(Runnable action) {
        try {
            action.run();
        } catch (IllegalStateException expected) {
            return;
        }
        throw new AssertionError("An erased IR value was still accessible");
    }

    private static void expectInvalidMove(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("An invalid instruction move was accepted");
    }

    private static void check(boolean condition, String description) {
        if (!condition) {
            throw new AssertionError(description);
        }
    }
}

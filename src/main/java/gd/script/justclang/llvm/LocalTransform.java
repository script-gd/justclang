package gd.script.justclang.llvm;

/**
 * LLVM instruction simplification, value tracking, and local transformations on
 * valid IR attached to a module. Passes must account for invalidated analyses
 * when these transformations change IR.
 */
public final class LocalTransform {
    private LocalTransform() {}

    /** Returns an existing value or constant that can replace the result, or null. Leaves the IR intact. */
    public static Value simplifyInstruction(Instruction instruction) {
        return Value.wrap(instruction.context(), TransformNative.simplifyInstruction(instruction.handle()));
    }

    /** Returns the constant result if LLVM can fold the instruction, or null. Leaves the IR intact. */
    public static Constant constantFoldInstruction(Instruction instruction) {
        return (Constant) Value.wrap(instruction.context(),
                TransformNative.constantFoldInstruction(instruction.handle()));
    }

    public static boolean isInstructionTriviallyDead(Instruction instruction) {
        return TransformNative.isInstructionTriviallyDead(instruction.handle());
    }

    /** Tests whether the instruction could be deleted if its result had no uses. */
    public static boolean wouldInstructionBeTriviallyDead(Instruction instruction) {
        return TransformNative.wouldInstructionBeTriviallyDead(instruction.handle());
    }

    /**
     * Removes a trivially dead instruction and any of its operands made trivially dead.
     * Returns whether it erased any instructions. Handles to erased instructions become invalid.
     */
    public static boolean recursivelyDeleteTriviallyDeadInstructions(Instruction instruction) {
        return TransformNative.recursivelyDeleteTriviallyDeadInstructions(instruction.handle());
    }

    /**
     * Folds the terminator of a block in a valid function, updating PHI nodes and optionally
     * deleting the computations made dead by folding. Returns whether the IR changed.
     */
    public static boolean constantFoldTerminator(BasicBlock block, boolean deleteDeadConditions) {
        return TransformNative.constantFoldTerminator(block.handle(), deleteDeadConditions);
    }

    /**
     * Tests whether speculative evaluation is free of side effects and undefined behavior.
     * A move still needs to respect memory dependencies and dominance of operands and users.
     */
    public static boolean isSafeToSpeculativelyExecute(Instruction instruction) {
        return TransformNative.isSafeToSpeculativelyExecute(instruction.handle());
    }
}

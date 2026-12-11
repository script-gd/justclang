package gd.script.justclang.llvm;

final class TransformNative {
    private TransformNative() {}

    static native long simplifyInstruction(long instruction);
    static native long constantFoldInstruction(long instruction);
    static native boolean isInstructionTriviallyDead(long instruction);
    static native boolean wouldInstructionBeTriviallyDead(long instruction);
    static native boolean recursivelyDeleteTriviallyDeadInstructions(long instruction);
    static native boolean constantFoldTerminator(long block, boolean deleteDeadConditions);
    static native boolean isSafeToSpeculativelyExecute(long instruction);
    static native boolean mayReadFromMemory(long instruction);
    static native boolean mayWriteToMemory(long instruction);
    static native boolean mayHaveSideEffects(long instruction);
    static native boolean isIdenticalTo(long instruction, long other);
    static native boolean hasSameMetadata(long instruction, long other);
    static native void moveInstruction(long instruction, long anchor, boolean after);
}

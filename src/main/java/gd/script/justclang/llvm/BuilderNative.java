package gd.script.justclang.llvm;

final class BuilderNative {
    private BuilderNative() {}

    static native long create(long context);
    static native void dispose(long builder);
    static native void setInsertPoint(long builder, long where, boolean beforeInstruction);
    static native void clearInsertionPoint(long builder);
    static native long getInsertBlock(long builder);
    static native long[] saveInsertionPoint(long builder);
    static native void position(long builder, long value, int mode);
    static native void setFastMathFlags(long builder, int flags);
    static native int getFastMathFlags(long builder);
    static native int getInstructionFastMathFlags(long instruction);
    static native void setInstructionFastMathFlags(long instruction, int flags);
    static native int getGEPFlags(long instruction);
    static native void setGEPFlags(long instruction, int flags);
    static native void setSameSign(long instruction, boolean enabled);
    static native void setDisjoint(long instruction, boolean enabled);
    static native void setConstrainedFP(long builder, boolean enabled, int rounding, int exceptions);
    static native void setConstrainedFPFunctionAttr(long builder);
    static native void insert(long builder, long instruction);

    static native long binary(long builder, int op, long left, long right, String name, int flags);
    static native long unary(long builder, int op, long value, String name, int flags);
    static native long compare(long builder, boolean floating, int predicate, long left, long right, String name,
                               boolean signaling);
    static native long cast(long builder, int op, long value, long type, String name, int flags);
    static native long select(long builder, long condition, long ifTrue, long ifFalse, String name);

    static native long alloca(long builder, long type, long count, int addressSpace, String name);
    static native long load(long builder, long type, long pointer, boolean isVolatile, int alignment, String name,
                            int ordering, String scope);
    static native long store(long builder, long value, long pointer, boolean isVolatile, int alignment,
                             int ordering, String scope);
    static native long gep(long builder, long type, long pointer, long[] indices, int flags, String name);
    static native void setMemoryOrdering(long instruction, int ordering, String scope);
    static native void setAtomicVolatile(long instruction, boolean enabled);

    static native long phi(long builder, long type, int reserved, String name);
    static native void addIncoming(long phi, long[] values, long[] blocks);
    static native long switchInst(long builder, long condition, long defaultBlock, int reserved);
    static native void addCase(long switchInst, long constant, long destination);
    static native long branch(long builder, long condition, long ifTrue, long ifFalse);
    static native long ret(long builder, long value);
    static native long aggregateRet(long builder, long[] values);
    static native long globalString(long builder, long module, byte[] text, String name, int addressSpace,
                                    boolean addNull);
    static native long intCast(long builder, long value, long type, boolean signed, String name);
    static native long unreachable(long builder);
    static native long call(long builder, long type, long callee, long[] arguments, String name);
    static native long invoke(long builder, long type, long callee, long[] arguments,
                              long normalBlock, long unwindBlock, String name);
    static native long landingPad(long builder, long type, int reserved, String name);
    static native void setLandingPadCleanup(long landingPad, boolean enabled);
    static native void addLandingPadClause(long landingPad, long clause);
    static native void setPersonalityFunction(long function, long personality);
    static native long resume(long builder, long value);

    static native long element(long builder, long vector, long element, long index, String name);
    static native long shuffle(long builder, long first, long second, int[] mask, String name);
    static native long aggregate(long builder, long aggregate, long element, int[] indices, String name);
    static native long fence(long builder, int ordering, String scope);
    static native long atomicRmw(long builder, int operation, long pointer, long value,
                                 int ordering, int alignment, String scope);
    static native long atomicCmpXchg(long builder, long pointer, long expected, long replacement,
                                     int success, int failure, int alignment, String scope, boolean weak);
}

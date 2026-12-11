package gd.script.justclang.llvm;

/** Native operations registered by the JustClang library. */
final class AnalysisNative {
    private AnalysisNative() {}

    static native boolean dominatesBlock(long token, long function, boolean post, long first, long second);
    static native boolean dominatesValue(long token, long function, long definition, long user);
    static native boolean dominatesUse(long token, long function, long definition, long expected, long user,
                                       int operand);
    static native boolean postDominatesInstruction(long token, long function, long first, long second);
    static native boolean reachableFromEntry(long token, long function, long block);
    static native long immediateDominator(long token, long function, boolean post, long block);
    static native long[] domTreeChildren(long token, long function, boolean post, long block);
    static native long commonDominator(long token, long function, boolean post, long first, long second);
    static native int loopDepth(long token, long function, long block);
    static native long loopHeader(long token, long function, long block);
    static native long loopBlock(long token, long function, long header, int kind);
    static native long[] loopBlocks(long token, long function, long header, int kind);
    static native long[] topLevelLoopHeaders(long token, long function);
    static native int aliasAccesses(long token, long function, long first, long second);
    static native int aliasPointers(long token, long function, long first, long firstSize, long second, long secondSize);
    static native int modRef(long token, long function, long instruction, long pointer, long size);
    static native boolean knownNonZero(long token, long function, long value, long at);
    static native boolean guaranteedDefined(long token, long function, long value, long at);
    static native void requireFunction(long token, long function);
    static native void invalidate(long token, long function);
}

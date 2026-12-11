package gd.script.justclang.llvm;

final class CfgTransformNative {
    private CfgTransformNative() {}

    static native long splitEdge(long from, long to, String name);
    static native long splitCriticalEdge(long terminator, int successorIndex, String name);
    static native boolean mergeBlockIntoPredecessor(long block);
    static native boolean removeUnreachableBlocks(long function);
}

package gd.script.justclang.llvm;

final class CfgNative {
    private CfgNative() {}

    static native long blockAddress(long block, long function, boolean lookupOnly);
    static native long blockAddressBlock(long address);
    static native long blockAddressFunction(long address);
    static native long[] predecessors(long block);
    static native long[] successors(long block);
    static native long splitBasicBlock(long block, long splitPoint, String name);
    static native long cloneFunction(long function, String name);
    static native long cloneModule(long module);
    static native boolean isTerminator(long instruction);
    static native int numSuccessors(long instruction);
    static native long successor(long instruction, int index);
    static native void setSuccessor(long instruction, int index, long target);

    static native long[] uses(long value);
    static native long useValue(long expected, long user, int index);
    static native boolean isCallee(long call, long expected, long user, int index);
    static native void replaceUses(long expected, long replacement, long[] slots);
    static native int numIncoming(long phi);
    static native long incomingValue(long phi, int index);
    static native long incomingBlock(long phi, int index);
    static native int incomingBlockIndex(long phi, long block);
    static native void setIncomingValue(long phi, int index, long value);
    static native void setIncomingBlock(long phi, int index, long block);
    static native long removeIncomingValue(long phi, int index);
    static native boolean conditionalBranch(long branch);
    static native long condition(long instruction);
    static native void setCondition(long instruction, long condition);
    static native long[] switchCases(long instruction);
    static native void removeSwitchCase(long instruction, int index);
    static native void setSwitchCaseValue(long instruction, int index, long value);

    static native long indirectBr(long builder, long address, int reservedDestinations);
    static native void addIndirectDestination(long instruction, long destination);
    static native void removeIndirectDestination(long instruction, int index);
    static native long callBr(long builder, long signature, long calledOperand, long normal,
                              long[] targets, long[] arguments, String[] bundleTags, long[][] bundleOperands,
                              String name);
    static native long vaArg(long builder, long listPointer, long resultType, String name);
    static native long catchSwitch(long builder, long parent, long unwind, int reservedHandlers, String name);
    static native long getCatchSwitchParent(long instruction);
    static native long getCatchSwitchUnwind(long instruction);
    static native long[] catchSwitchHandlers(long instruction);
    static native void addCatchSwitchHandler(long instruction, long target);
    static native void removeCatchSwitchHandler(long instruction, int index);
    static native long funcletPad(long builder, boolean isCatch, long parent, long[] args, String name);
    static native long getFuncletPadParent(long instruction);
    static native long[] funcletPadArgs(long instruction);
    static native long funcletReturn(long builder, boolean isCatch, long pad, long target);
    static native long returnPad(long instruction);
}

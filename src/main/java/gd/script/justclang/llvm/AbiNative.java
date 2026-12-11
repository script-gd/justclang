package gd.script.justclang.llvm;

final class AbiNative {
    private AbiNative() {}

    static native int getCallingConv(long functionOrCall);
    static native void setCallingConv(long functionOrCall, int convention);
    static native int getTailCallKind(long call);
    static native void setTailCallKind(long call, int kind);
    static native long getCalledOperand(long call);
    static native long getCalledFunction(long call);
    static native long getCallFunctionType(long call);
    static native long getArgOperand(long call, int index);
    static native long[] getCallArguments(long call);
    static native String[] getBundleTags(long call);
    static native long[][] getBundleOperands(long call);

    static native long inlineAsm(long type, String assembly, String constraints, boolean hasSideEffects,
                                 boolean alignStack, int dialect, boolean canThrow);
    static native long inlineAsmType(long assembly);
    static native String inlineAsmString(long assembly);
    static native String inlineAsmConstraints(long assembly);
    static native int inlineAsmFlags(long assembly);

    static native long createCall(long builder, long type, long callee, long[] arguments,
                                   String[] tags, long[][] operands, String name);
    static native long createInvoke(long builder, long type, long callee, long normal, long unwind,
                                     long[] arguments, String[] tags, long[][] operands, String name);
}

package gd.script.justclang.llvm;

final class IntrinsicNative {
    private IntrinsicNative() {}

    static native boolean isIntrinsic(String name);
    static native boolean isOverloaded(String name);
    static native long declare(long module, String name, long[] overloadTypes);
    static native long call(long builder, String intrinsic, long[] overloadTypes, long[] arguments, String name);
    static native long memoryTransfer(long builder, int operation, long destination, int destinationAlignment,
                                      long source, int sourceAlignment, long size, boolean isVolatile,
                                      int atomicElementSize);
    static native long memorySet(long builder, int operation, long destination, int alignment, long value,
                                 long size, boolean isVolatile, int atomicElementSize);
    static native long lifetime(long builder, int operation, long pointer, long size);
    static native long stackSave(long builder, String name);
    static native long stackRestore(long builder, long pointer);
    static native long maskedMemory(long builder, int operation, long type, long data, long pointer,
                                    int alignment, long mask, long passThrough, String name);
    static native long vectorSplat(long builder, int elements, boolean scalable, long value, String name);
    static native long vectorSplice(long builder, long left, long right, long offset, String name);
    static native long noAliasScopeDeclaration(long builder, long metadata);
    static native long gcStatepoint(long builder, long id, int patchBytes, long functionType, long callee,
                                    long[] arguments, long[] deopt, long[] live, long normal, long unwind, String name);
    static native long gcResult(long builder, long statepoint, long resultType, String name);
    static native long gcRelocate(long builder, long statepoint, int base, int derived, long resultType, String name);
    static native void setGC(long function, String name);
    static native String getGC(long function);
}

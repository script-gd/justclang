package gd.script.justclang.llvm;

final class ConstantNative {
    private ConstantNative() {}

    static native long array(long type, long[] values);
    static native long structure(long type, long[] values);
    static native long vector(long[] values);
    static native long splat(int count, boolean scalable, long value);
    static native long string(long context, byte[] values, boolean addTerminator);
    static native long aggregateElement(long constant, int index);
    static native byte[] stringBytes(long constant);
}

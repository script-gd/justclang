package gd.script.justclang.llvm;

public final class IntegerType extends Type {
    /** Maximum integer bit width in llvm::IntegerType. */
    public static final int MAX_INT_BITS = 1 << 23;

    IntegerType(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static IntegerType get(LLVMContext context, int bitWidth) {
        if (bitWidth < 1 || bitWidth > MAX_INT_BITS) {
            throw new IllegalArgumentException("Invalid LLVM integer bit width: " + bitWidth);
        }
        return new IntegerType(context, CoreNative.intType(context.handle(), bitWidth));
    }

    public int getBitWidth() {
        return Math.toIntExact(CoreNative.typeSize(handle()));
    }
}

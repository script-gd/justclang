package gd.script.justclang.llvm;

/** An opaque pointer type with an LLVM address space. */
public final class PointerType extends Type {
    PointerType(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static PointerType get(LLVMContext context, int addressSpace) {
        if (addressSpace < 0 || addressSpace >= (1 << 24)) {
            throw new IllegalArgumentException("Invalid LLVM pointer address space: " + addressSpace);
        }
        return new PointerType(context, CoreNative.pointerType(context.handle(), addressSpace));
    }

    public static PointerType getUnqual(LLVMContext context) {
        return get(context, 0);
    }

    public int getAddressSpace() {
        return Math.toIntExact(CoreNative.typeSize(handle()));
    }
}

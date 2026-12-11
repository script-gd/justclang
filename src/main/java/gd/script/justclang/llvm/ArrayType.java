package gd.script.justclang.llvm;

public final class ArrayType extends Type {
    ArrayType(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static ArrayType get(Type element, long count) {
        if (count < 0) {
            throw new IllegalArgumentException("Array element count cannot be negative");
        }
        return new ArrayType(element.context(), CoreNative.arrayType(element.handle(), count));
    }

    public Type getElementType() {
        return Type.wrap(context(), CoreNative.typeElement(handle()));
    }

    public long getNumElements() {
        return CoreNative.typeSize(handle());
    }
}

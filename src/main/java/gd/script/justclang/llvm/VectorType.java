package gd.script.justclang.llvm;

public final class VectorType extends Type {
    VectorType(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static VectorType get(Type element, int count, boolean scalable) {
        if (count <= 0) {
            throw new IllegalArgumentException("Vector element count must be positive");
        }
        return new VectorType(element.context(), CoreNative.vectorType(element.handle(), count, scalable));
    }

    public Type getElementType() {
        return Type.wrap(context(), CoreNative.typeElement(handle()));
    }

    public int getKnownMinNumElements() {
        return Math.toIntExact(CoreNative.typeSize(handle()));
    }

    public boolean isScalable() {
        return CoreNative.typeFlag(handle());
    }
}

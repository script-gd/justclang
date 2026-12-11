package gd.script.justclang.llvm;

import java.util.List;

public final class StructType extends Type {
    StructType(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static StructType get(LLVMContext context, List<? extends Type> elements, boolean packed) {
        return new StructType(context,
                CoreNative.structType(context.handle(), context.typeHandles(elements), packed));
    }

    public static StructType create(LLVMContext context, String name) {
        return new StructType(context, CoreNative.namedStruct(context.handle(), LLVMContext.name(name)));
    }

    /** Returns the context's identified structure with the given name, or null. */
    public static StructType getTypeByName(LLVMContext context, String name) {
        return (StructType) Type.wrap(context, SymbolsNative.structByName(context.handle(), LLVMContext.name(name)));
    }

    public String getName() {
        return CoreNative.structName(handle());
    }

    public boolean isOpaque() {
        return CoreNative.structOpaque(handle());
    }

    public boolean isPacked() {
        return CoreNative.typeFlag(handle());
    }

    public List<Type> elements() {
        return context().types(CoreNative.typeParts(handle()));
    }

    /** Defines the body of an identified opaque structure. */
    public void setBody(List<? extends Type> elements, boolean packed) {
        CoreNative.setStructBody(handle(), context().typeHandles(elements), packed);
    }
}

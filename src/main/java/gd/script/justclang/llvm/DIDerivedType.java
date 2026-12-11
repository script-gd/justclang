package gd.script.justclang.llvm;

/** Debug information for a type derived from another type. */
public final class DIDerivedType extends DIType {
    DIDerivedType(LLVMContext context, long handle) {
        super(context, handle);
    }
}

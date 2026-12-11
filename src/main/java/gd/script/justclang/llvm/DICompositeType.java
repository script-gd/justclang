package gd.script.justclang.llvm;

/** Debug information for an aggregate type. */
public final class DICompositeType extends DIType {
    DICompositeType(LLVMContext context, long handle) {
        super(context, handle);
    }
}

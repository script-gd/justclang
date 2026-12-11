package gd.script.justclang.llvm;

/** Debug information for an LLVM type. */
public class DIType extends DIScope {
    DIType(LLVMContext context, long handle) {
        super(context, handle);
    }
}

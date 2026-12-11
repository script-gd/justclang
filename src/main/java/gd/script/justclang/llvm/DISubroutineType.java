package gd.script.justclang.llvm;

/** Debug information for the signature of a subroutine. */
public final class DISubroutineType extends DIType {
    DISubroutineType(LLVMContext context, long handle) {
        super(context, handle);
    }
}

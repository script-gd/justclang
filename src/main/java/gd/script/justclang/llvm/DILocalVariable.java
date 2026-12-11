package gd.script.justclang.llvm;

/** Debug information for a local variable or formal parameter. */
public final class DILocalVariable extends DINode {
    DILocalVariable(LLVMContext context, long handle) {
        super(context, handle);
    }
}

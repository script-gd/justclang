package gd.script.justclang.llvm;

/** An LLVM debug scope. */
public class DIScope extends DINode {
    DIScope(LLVMContext context, long handle) {
        super(context, handle);
    }
}

package gd.script.justclang.llvm;

/** A debug scope within a subprogram. */
public class DILocalScope extends DIScope {
    DILocalScope(LLVMContext context, long handle) {
        super(context, handle);
    }
}

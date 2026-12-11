package gd.script.justclang.llvm;

/** Debug information and a location expression for a global variable. */
public final class DIGlobalVariableExpression extends MDNode {
    DIGlobalVariableExpression(LLVMContext context, long handle) {
        super(context, handle);
    }
}

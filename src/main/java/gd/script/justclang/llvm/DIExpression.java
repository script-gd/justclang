package gd.script.justclang.llvm;

/** A DWARF expression that describes a variable location or value. */
public final class DIExpression extends MDNode {
    DIExpression(LLVMContext context, long handle) {
        super(context, handle);
    }
}

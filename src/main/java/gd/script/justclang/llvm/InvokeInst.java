package gd.script.justclang.llvm;

/** A call with normal and exceptional successors. */
public final class InvokeInst extends CallBase {
    InvokeInst(LLVMContext context, long handle) {
        super(context, handle);
    }
}

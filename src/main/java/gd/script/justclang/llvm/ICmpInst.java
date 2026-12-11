package gd.script.justclang.llvm;

/** An integer or pointer comparison. */
public final class ICmpInst extends Instruction {
    ICmpInst(LLVMContext context, long handle) {
        super(context, handle);
    }
}

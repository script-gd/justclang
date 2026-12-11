package gd.script.justclang.llvm;

/** A conditional or unconditional branch. */
public final class BranchInst extends Instruction {
    BranchInst(LLVMContext context, long handle) {
        super(context, handle);
    }
}

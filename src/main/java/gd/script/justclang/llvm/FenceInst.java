package gd.script.justclang.llvm;

/** An atomic fence instruction. */
public final class FenceInst extends Instruction {
    FenceInst(LLVMContext context, long handle) {
        super(context, handle);
    }
}

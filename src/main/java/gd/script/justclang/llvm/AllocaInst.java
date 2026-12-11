package gd.script.justclang.llvm;

/** A stack allocation instruction. */
public final class AllocaInst extends Instruction {
    AllocaInst(LLVMContext context, long handle) {
        super(context, handle);
    }
}

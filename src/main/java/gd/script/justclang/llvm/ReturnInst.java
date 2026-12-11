package gd.script.justclang.llvm;

/** A return terminator. */
public final class ReturnInst extends Instruction {
    ReturnInst(LLVMContext context, long handle) {
        super(context, handle);
    }
}

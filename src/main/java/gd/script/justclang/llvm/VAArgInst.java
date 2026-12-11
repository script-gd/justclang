package gd.script.justclang.llvm;

/** Reads the next value from an LLVM variable argument list. */
public final class VAArgInst extends Instruction {
    VAArgInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public Value getPointerOperand() {
        return getOperand(0);
    }
}

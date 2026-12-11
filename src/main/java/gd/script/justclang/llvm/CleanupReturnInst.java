package gd.script.justclang.llvm;

/** Exits a cleanup funclet and resumes unwinding. */
public final class CleanupReturnInst extends Instruction {
    CleanupReturnInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public CleanupPadInst getCleanupPad() {
        return (CleanupPadInst) Value.wrap(context(), CfgNative.returnPad(handle()));
    }

    /** Returns null when unwinding continues in the caller. */
    public BasicBlock getUnwindDest() {
        return getNumSuccessors() == 0 ? null : getSuccessor(0);
    }
}

package gd.script.justclang.llvm;

/** Exits a catch funclet and transfers control to its continuation. */
public final class CatchReturnInst extends Instruction {
    CatchReturnInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public CatchPadInst getCatchPad() {
        return (CatchPadInst) Value.wrap(context(), CfgNative.returnPad(handle()));
    }
}

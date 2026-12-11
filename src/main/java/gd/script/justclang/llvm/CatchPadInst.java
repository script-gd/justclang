package gd.script.justclang.llvm;

/** The entry of an exception handler selected by a catchswitch. */
public final class CatchPadInst extends FuncletPadInst {
    CatchPadInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public CatchSwitchInst getCatchSwitch() {
        return (CatchSwitchInst) getParentPad();
    }
}

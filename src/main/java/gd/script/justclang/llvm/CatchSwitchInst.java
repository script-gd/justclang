package gd.script.justclang.llvm;

import java.util.List;

/** Dispatches Windows-style exception handling to catchpad handlers. */
public final class CatchSwitchInst extends Instruction {
    CatchSwitchInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public Value getParentPad() {
        return Value.wrap(context(), CfgNative.getCatchSwitchParent(handle()));
    }

    /** Returns null when the catchswitch unwinds to its caller. */
    public BasicBlock getUnwindDest() {
        return (BasicBlock) Value.wrap(context(), CfgNative.getCatchSwitchUnwind(handle()));
    }

    public List<BasicBlock> handlers() {
        return context().values(CfgNative.catchSwitchHandlers(handle()), BasicBlock.class);
    }

    public void addHandler(BasicBlock block) {
        CfgNative.addCatchSwitchHandler(handle(), context().check(block));
    }

    public void removeHandler(int index) {
        CfgNative.removeCatchSwitchHandler(handle(), index);
    }
}

package gd.script.justclang.llvm;

/** A conditional or unconditional branch. */
public final class BranchInst extends Instruction {
    BranchInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public boolean isConditional() {
        return CfgNative.conditionalBranch(handle());
    }

    public boolean isUnconditional() {
        return !isConditional();
    }

    public Value getCondition() {
        return Value.wrap(context(), CfgNative.condition(handle()));
    }

    public void setCondition(Value condition) {
        CfgNative.setCondition(handle(), context().check(condition));
    }
}

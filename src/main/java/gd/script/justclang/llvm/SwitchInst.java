package gd.script.justclang.llvm;

import java.util.ArrayList;
import java.util.List;

/** An integer switch terminator. */
public final class SwitchInst extends Instruction {
    public record Case(ConstantInt value, BasicBlock destination) {}

    SwitchInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public void addCase(ConstantInt constant, BasicBlock destination) {
        BuilderNative.addCase(handle(), context().check(constant), context().check(destination));
    }

    public Value getCondition() {
        return Value.wrap(context(), CfgNative.condition(handle()));
    }

    public void setCondition(Value condition) {
        CfgNative.setCondition(handle(), context().check(condition));
    }

    public BasicBlock getDefaultDest() {
        return getSuccessor(0);
    }

    public void setDefaultDest(BasicBlock block) {
        setSuccessor(0, block);
    }

    public int getNumCases() {
        return getNumSuccessors() - 1;
    }

    public List<Case> cases() {
        var pairs = CfgNative.switchCases(handle());
        var cases = new ArrayList<Case>(pairs.length / 2);
        for (int i = 0; i < pairs.length; i += 2) {
            cases.add(new Case((ConstantInt) Value.wrap(context(), pairs[i]),
                    (BasicBlock) Value.wrap(context(), pairs[i + 1])));
        }
        return List.copyOf(cases);
    }

    /** Removes the indexed case. LLVM can move the final case into its place. */
    public void removeCase(int index) {
        CfgNative.removeSwitchCase(handle(), index);
    }

    public void setCaseValue(int index, ConstantInt value) {
        CfgNative.setSwitchCaseValue(handle(), index, context().check(value));
    }
}

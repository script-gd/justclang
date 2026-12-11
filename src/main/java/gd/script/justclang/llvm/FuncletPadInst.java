package gd.script.justclang.llvm;

import java.util.List;

/** A pad defining the scope of a Windows exception-handling funclet. */
public abstract class FuncletPadInst extends Instruction {
    FuncletPadInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public Value getParentPad() {
        return Value.wrap(context(), CfgNative.getFuncletPadParent(handle()));
    }

    public List<Value> arguments() {
        return context().values(CfgNative.funcletPadArgs(handle()), Value.class);
    }
}

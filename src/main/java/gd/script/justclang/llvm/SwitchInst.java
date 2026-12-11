package gd.script.justclang.llvm;

/** An integer switch terminator. */
public final class SwitchInst extends Instruction {
    SwitchInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public void addCase(ConstantInt constant, BasicBlock destination) {
        BuilderNative.addCase(handle(), context().check(constant), context().check(destination));
    }
}

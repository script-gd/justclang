package gd.script.justclang.llvm;

/** An atomic read-modify-write instruction. */
public final class AtomicRMWInst extends Instruction {
    AtomicRMWInst(LLVMContext context, long handle) {
        super(context, handle);
    }

    public void setVolatile(boolean enabled) {
        BuilderNative.setAtomicVolatile(handle(), enabled);
    }
}
